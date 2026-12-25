/* SPDX-License-Identifier: MIT */
package org.retespice.core.display;

import org.retespice.core.codec.CodecException;
import org.retespice.core.display.DisplayState.Rect;
import org.retespice.core.proto.SpiceProto;

/** Reads the bodies of draw messages. It touches no surface and keeps no state. */
final class DrawParser {

    static final class ClipList {
        boolean hasClip;
        Rect[] rects;
    }

    static final class DisplayBase {
        int surfaceId;
        Rect box;
        ClipList clip;
    }

    static final class Brush {
        int type;
        int color;
        long patOff;
        int patX;
        int patY;
    }

    static final class QMask {
        int flags;
        int posX;
        int posY;
        long bitmapOff;
    }

    /** One draw message. Fields that its type does not have keep their defaults. */
    static final class Draw {
        final int type;
        final DisplayBase base;
        /** Offset of the source image in the message, 0 without one. */
        long srcOff;
        Rect srcArea;
        int rop;
        Brush brush;
        QMask mask;
        int alphaFlags;
        int alpha;
        int trueColor;
        int srcX;
        int srcY;

        Draw(int type, DisplayBase base) {
            this.type = type;
            this.base = base;
        }

        boolean copies() {
            return type == SpiceProto.MSG_DISPLAY_DRAW_COPY || type == SpiceProto.MSG_DISPLAY_DRAW_BLEND;
        }

        /** Offset of the brush pattern in the message, 0 without one. */
        long patternOff() {
            return brush != null && brush.type == SpiceProto.BRUSH_PATTERN ? brush.patOff : 0L;
        }
    }

    private DrawParser() {}

    static boolean isDraw(int type) {
        switch (type) {
            case SpiceProto.MSG_DISPLAY_COPY_BITS:
            case SpiceProto.MSG_DISPLAY_DRAW_FILL:
            case SpiceProto.MSG_DISPLAY_DRAW_OPAQUE:
            case SpiceProto.MSG_DISPLAY_DRAW_COPY:
            case SpiceProto.MSG_DISPLAY_DRAW_BLEND:
            case SpiceProto.MSG_DISPLAY_DRAW_BLACKNESS:
            case SpiceProto.MSG_DISPLAY_DRAW_WHITENESS:
            case SpiceProto.MSG_DISPLAY_DRAW_INVERS:
            case SpiceProto.MSG_DISPLAY_DRAW_TRANSPARENT:
            case SpiceProto.MSG_DISPLAY_DRAW_ALPHA_BLEND:
                return true;
            default:
                return false;
        }
    }

    /** Reads what follows the base that parseDisplayBase() has read. */
    static Draw parseDraw(int type, DisplayBase base, byte[] msg, int[] pos) throws CodecException {
        Draw d = new Draw(type, base);
        switch (type) {
            case SpiceProto.MSG_DISPLAY_DRAW_COPY:
            case SpiceProto.MSG_DISPLAY_DRAW_BLEND:
                need(msg, pos, 23, "DRAW_COPY truncated");
                source(d, msg, pos);
                d.rop = SpiceProto.getU16LE(msg, pos[0]);
                pos[0] += 3; /* rop(2) + scale_mode(1) */
                d.mask = parseQMask(msg, pos);
                hasSource(d, "DRAW_COPY null src_bitmap");
                break;
            case SpiceProto.MSG_DISPLAY_DRAW_ALPHA_BLEND:
                need(msg, pos, 22, "DRAW_ALPHA_BLEND truncated");
                d.alphaFlags = msg[pos[0]++] & 0xFF;
                d.alpha = msg[pos[0]++] & 0xFF;
                source(d, msg, pos);
                if (d.srcOff == 0L || d.srcOff + 18L > msg.length) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "DRAW_ALPHA_BLEND bad src_bitmap");
                }
                break;
            case SpiceProto.MSG_DISPLAY_DRAW_TRANSPARENT:
                need(msg, pos, 28, "DRAW_TRANSPARENT truncated");
                source(d, msg, pos);
                d.trueColor = SpiceProto.getI32LE(msg, pos[0] + 4);
                hasSource(d, "DRAW_TRANSPARENT null src_bitmap");
                break;
            case SpiceProto.MSG_DISPLAY_DRAW_OPAQUE:
                need(msg, pos, 20, "DRAW_OPAQUE truncated");
                source(d, msg, pos);
                d.brush = parseBrush(msg, pos);
                need(msg, pos, 3, "DRAW_OPAQUE rop truncated");
                d.rop = SpiceProto.getU16LE(msg, pos[0]);
                pos[0] += 3; /* rop(2) + scale_mode(1) */
                d.mask = parseQMask(msg, pos);
                hasSource(d, "DRAW_OPAQUE null src_bitmap");
                break;
            case SpiceProto.MSG_DISPLAY_DRAW_FILL:
                d.brush = parseBrush(msg, pos);
                need(msg, pos, 2, "DRAW_FILL rop truncated");
                d.rop = SpiceProto.getU16LE(msg, pos[0]);
                pos[0] += 2;
                d.mask = parseQMask(msg, pos);
                break;
            case SpiceProto.MSG_DISPLAY_COPY_BITS:
                need(msg, pos, 8, "COPY_BITS truncated");
                d.srcX = SpiceProto.getI32LE(msg, pos[0]);
                d.srcY = SpiceProto.getI32LE(msg, pos[0] + 4);
                break;
            default: /* BLACKNESS, WHITENESS, INVERS */
                d.mask = parseQMask(msg, pos);
                break;
        }
        return d;
    }

    private static void need(byte[] msg, int[] pos, int bytes, String error) throws CodecException {
        if (msg.length - pos[0] < bytes) throw new CodecException(CodecException.INVALID_FORMAT, error);
    }

    private static void source(Draw d, byte[] msg, int[] pos) {
        d.srcOff = SpiceProto.getU32LE(msg, pos[0]);
        d.srcArea = readRect(msg, pos[0] + 4);
        pos[0] += 20;
    }

    private static void hasSource(Draw d, String error) throws CodecException {
        if (d.srcOff == 0L) throw new CodecException(CodecException.INVALID_FORMAT, error);
    }

    static Rect readRect(byte[] b, int off) {
        return new Rect(
                SpiceProto.getI32LE(b, off),
                SpiceProto.getI32LE(b, off + 4),
                SpiceProto.getI32LE(b, off + 8),
                SpiceProto.getI32LE(b, off + 12));
    }

    static ClipList parseClip(byte[] msg, int[] ioPos) throws CodecException {
        ClipList out = new ClipList();
        if (ioPos[0] >= msg.length) {
            throw new CodecException(CodecException.INVALID_FORMAT, "truncated clip type");
        }
        int ctype = msg[ioPos[0]++] & 0xFF;
        if (ctype == SpiceProto.CLIP_NONE) {
            return out;
        }
        if (ctype != SpiceProto.CLIP_RECTS) {
            throw new CodecException(CodecException.INVALID_FORMAT, "invalid clip type: " + ctype);
        }
        if (msg.length - ioPos[0] < 4) {
            throw new CodecException(CodecException.INVALID_FORMAT, "truncated clip count");
        }
        long numU = SpiceProto.getU32LE(msg, ioPos[0]);
        int rectsPos = ioPos[0] + 4;
        if (numU > DisplayState.MAX_CLIP_RECTS) {
            throw new CodecException(CodecException.OVERFLOW, "too many clip rects: " + numU);
        }
        long need = numU * 16L;
        if (msg.length - rectsPos < need) {
            throw new CodecException(CodecException.INVALID_FORMAT, "truncated clip rects");
        }
        int num = (int) numU;
        out.hasClip = true;
        out.rects = new Rect[num];
        for (int i = 0; i < num; i++) {
            out.rects[i] = readRect(msg, rectsPos + i * 16);
        }
        ioPos[0] = rectsPos + (int) need;
        return out;
    }

    static DisplayBase parseDisplayBase(byte[] msg, int[] ioPos) throws CodecException {
        if (msg.length - ioPos[0] < 20) {
            throw new CodecException(CodecException.INVALID_FORMAT, "display base too short");
        }
        DisplayBase base = new DisplayBase();
        base.surfaceId = SpiceProto.getI32LE(msg, ioPos[0]);
        base.box = readRect(msg, ioPos[0] + 4);
        ioPos[0] += 20;
        base.clip = parseClip(msg, ioPos);
        return base;
    }

    private static Brush parseBrush(byte[] msg, int[] ioPos) throws CodecException {
        if (ioPos[0] >= msg.length) {
            throw new CodecException(CodecException.INVALID_FORMAT, "truncated brush type");
        }
        Brush br = new Brush();
        br.type = msg[ioPos[0]++] & 0xFF;
        if (br.type == SpiceProto.BRUSH_NONE) return br;
        if (br.type == SpiceProto.BRUSH_SOLID) {
            if (msg.length - ioPos[0] < 4) {
                throw new CodecException(CodecException.INVALID_FORMAT, "truncated solid brush");
            }
            br.color = SpiceProto.getI32LE(msg, ioPos[0]);
            ioPos[0] += 4;
            return br;
        }
        if (br.type == SpiceProto.BRUSH_PATTERN) {
            if (msg.length - ioPos[0] < 12) {
                throw new CodecException(CodecException.INVALID_FORMAT, "truncated pattern brush");
            }
            br.patOff = SpiceProto.getU32LE(msg, ioPos[0]);
            br.patX = SpiceProto.getI32LE(msg, ioPos[0] + 4);
            br.patY = SpiceProto.getI32LE(msg, ioPos[0] + 8);
            ioPos[0] += 12;
            return br;
        }
        throw new CodecException(CodecException.INVALID_FORMAT, "invalid brush type: " + br.type);
    }

    private static QMask parseQMask(byte[] msg, int[] ioPos) throws CodecException {
        if (msg.length - ioPos[0] < 13) {
            throw new CodecException(CodecException.INVALID_FORMAT, "truncated qmask");
        }
        QMask qm = new QMask();
        qm.flags = msg[ioPos[0]] & 0xFF;
        qm.posX = SpiceProto.getI32LE(msg, ioPos[0] + 1);
        qm.posY = SpiceProto.getI32LE(msg, ioPos[0] + 5);
        qm.bitmapOff = SpiceProto.getU32LE(msg, ioPos[0] + 9);
        ioPos[0] += 13;
        return qm;
    }
}
