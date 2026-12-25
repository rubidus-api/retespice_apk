/* SPDX-License-Identifier: MIT */
package org.retespice.core.cursor;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

import org.retespice.core.codec.CodecException;
import org.retespice.core.proto.SpiceProto;

/**
 * Pure-Java SPICE Cursor channel state machine and decoder for all 7 cursor types
 * (ALPHA, MONO, COLOR4, COLOR8, COLOR16, COLOR24, COLOR32) outputting ARGB int[].
 * Matches rubraspice/src/core/rs_cursor.c.
 */
public final class CursorState {

    public static final int MAX_DIM = 256;
    public static final int MAX_CACHE_SLOTS = 2048;
    public static final long MAX_CACHE_BYTES = 16L * 1024L * 1024L;

    /* MonPeek-style high-visibility local crosshair cursor colors (ARGB) */
    public static final int CROSSHAIR_COLOR_OUTLINE = 0xFF000000;
    public static final int CROSSHAIR_COLOR_IDLE = 0xFFFF0000;
    public static final int CROSSHAIR_COLOR_LEFT = 0xFF00FF00;
    public static final int CROSSHAIR_COLOR_RIGHT = 0xFF0000FF;
    public static final int CROSSHAIR_COLOR_MIDDLE = 0xFFFFFF00;

    /**
     * Returns the crosshair inner color for the given SPICE mouse button mask.
     * Matches MonPeek precedence: middle (yellow) &gt; right (blue) &gt; left (green) &gt; idle (red).
     */
    public static int crosshairColorForButtons(int buttonsMask) {
        if ((buttonsMask & SpiceProto.MOUSE_BUTTON_MASK_MIDDLE) != 0) {
            return CROSSHAIR_COLOR_MIDDLE;
        }
        if ((buttonsMask & SpiceProto.MOUSE_BUTTON_MASK_RIGHT) != 0) {
            return CROSSHAIR_COLOR_RIGHT;
        }
        if ((buttonsMask & SpiceProto.MOUSE_BUTTON_MASK_LEFT) != 0) {
            return CROSSHAIR_COLOR_LEFT;
        }
        return CROSSHAIR_COLOR_IDLE;
    }

    public static final class CursorImage {
        public final long unique;
        public final int width;
        public final int height;
        public final int hotX;
        public final int hotY;
        public final int[] pixels;
        final int bytes;

        CursorImage(long unique, int width, int height, int hotX, int hotY, int[] pixels) {
            this.unique = unique;
            this.width = width;
            this.height = height;
            this.hotX = hotX;
            this.hotY = hotY;
            this.pixels = pixels;
            this.bytes = pixels.length * 4;
        }
    }

    public final Object lock = new Object();

    private final LinkedHashMap<Long, CursorImage> cache =
            new LinkedHashMap<Long, CursorImage>(32, 0.75f, true);
    private long cacheBytes;

    public boolean visible;
    public int x;
    public int y;
    public int trailLength;
    public int trailFrequency;
    public long generation;
    public boolean hasImage;
    public CursorImage current;

    public int cacheSize() {
        return cache.size();
    }

    public void reset() {
        cache.clear();
        cacheBytes = 0L;
        visible = false;
        x = 0;
        y = 0;
        trailLength = 0;
        trailFrequency = 0;
        hasImage = false;
        current = null;
        generation++;
    }

    public void handleMsg(int msgType, byte[] body) throws CodecException {
        try {
            apply(msgType, body != null ? body : new byte[0]);
        } catch (OutOfMemoryError oom) {
            throw new CodecException(CodecException.NOMEM, "not enough memory for the cursor");
        }
    }

    private void apply(int msgType, byte[] p) throws CodecException {
        switch (msgType) {
            case SpiceProto.MSG_CURSOR_INIT: {
                if (p.length < 11) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "CURSOR_INIT too short");
                }
                int nx = (short) SpiceProto.getU16LE(p, 0);
                int ny = (short) SpiceProto.getU16LE(p, 2);
                int ntl = SpiceProto.getU16LE(p, 4);
                int ntf = SpiceProto.getU16LE(p, 6);
                boolean nvis = p[8] != 0;
                applySpiceCursor(p, 9);
                x = nx;
                y = ny;
                trailLength = ntl;
                trailFrequency = ntf;
                visible = nvis;
                break;
            }
            case SpiceProto.MSG_CURSOR_RESET:
                reset();
                break;
            case SpiceProto.MSG_CURSOR_SET: {
                if (p.length < 7) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "CURSOR_SET too short");
                }
                int nx = (short) SpiceProto.getU16LE(p, 0);
                int ny = (short) SpiceProto.getU16LE(p, 2);
                boolean nvis = p[4] != 0;
                applySpiceCursor(p, 5);
                x = nx;
                y = ny;
                visible = nvis;
                break;
            }
            case SpiceProto.MSG_CURSOR_MOVE: {
                if (p.length < 4) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "CURSOR_MOVE too short");
                }
                boolean wasVis = visible;
                x = (short) SpiceProto.getU16LE(p, 0);
                y = (short) SpiceProto.getU16LE(p, 2);
                visible = true;
                if (!wasVis) generation++;
                break;
            }
            case SpiceProto.MSG_CURSOR_HIDE:
                visible = false;
                generation++;
                break;
            case SpiceProto.MSG_CURSOR_TRAIL:
                if (p.length < 4) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "CURSOR_TRAIL too short");
                }
                trailLength = SpiceProto.getU16LE(p, 0);
                trailFrequency = SpiceProto.getU16LE(p, 2);
                break;
            case SpiceProto.MSG_CURSOR_INVAL_ONE:
                if (p.length < 8) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "CURSOR_INVAL_ONE too short");
                }
                cacheRemove(SpiceProto.getU64LE(p, 0));
                break;
            case SpiceProto.MSG_CURSOR_INVAL_ALL:
                cache.clear();
                cacheBytes = 0L;
                break;
            default:
                break;
        }
    }

    private void cacheRemove(long unique) {
        CursorImage prev = cache.remove(Long.valueOf(unique));
        if (prev != null) {
            cacheBytes -= prev.bytes;
        }
    }

    private void cacheInsert(CursorImage img) {
        if (img == null || img.bytes == 0 || img.bytes > MAX_CACHE_BYTES) return;
        cacheRemove(img.unique);
        while (!cache.isEmpty() && (cacheBytes + img.bytes > MAX_CACHE_BYTES || cache.size() >= MAX_CACHE_SLOTS)) {
            Iterator<Map.Entry<Long, CursorImage>> it = cache.entrySet().iterator();
            if (!it.hasNext()) break;
            CursorImage oldest = it.next().getValue();
            cacheBytes -= oldest.bytes;
            it.remove();
        }
        cache.put(Long.valueOf(img.unique), img);
        cacheBytes += img.bytes;
    }

    private void applySpiceCursor(byte[] p, int off) throws CodecException {
        int rem = p.length - off;
        if (rem < 2) {
            throw new CodecException(CodecException.INVALID_FORMAT, "cursor header truncated");
        }
        int flags = SpiceProto.getU16LE(p, off);
        if ((flags & SpiceProto.CURSOR_FLAG_NONE) != 0) {
            current = null;
            hasImage = false;
            generation++;
            return;
        }
        if (rem < 19) {
            throw new CodecException(CodecException.INVALID_FORMAT, "cursor descriptor truncated");
        }
        long unique = SpiceProto.getU64LE(p, off + 2);
        int ctype = p[off + 10] & 0xFF;
        int w = SpiceProto.getU16LE(p, off + 11);
        int h = SpiceProto.getU16LE(p, off + 13);
        int hotX = SpiceProto.getU16LE(p, off + 15);
        int hotY = SpiceProto.getU16LE(p, off + 17);

        if ((flags & SpiceProto.CURSOR_FLAG_FROM_CACHE) != 0) {
            CursorImage cached = cache.get(Long.valueOf(unique));
            if (cached == null) {
                throw new CodecException(CodecException.NOT_FOUND, "cursor cache miss id=" + unique);
            }
            current = cached;
            hasImage = true;
            generation++;
            return;
        }

        if (w <= 0 || h <= 0 || w > MAX_DIM || h > MAX_DIM) {
            throw new CodecException(CodecException.INVALID_FORMAT, "cursor dimensions invalid: " + w + "x" + h);
        }
        if (hotX >= w) hotX = w - 1;
        if (hotY >= h) hotY = h - 1;

        int dataOff = off + 19;
        int dataLen = p.length - dataOff;
        int[] out = new int[w * h];

        switch (ctype) {
            case SpiceProto.CURSOR_TYPE_ALPHA:
                if (dataLen < out.length * 4) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "ALPHA cursor truncated");
                }
                for (int i = 0; i < out.length; i++) {
                    out[i] = SpiceProto.getI32LE(p, dataOff + i * 4);
                }
                break;
            case SpiceProto.CURSOR_TYPE_MONO:
                decodeMono(w, h, p, dataOff, dataLen, out);
                break;
            case SpiceProto.CURSOR_TYPE_COLOR4:
                decodeColor4(w, h, p, dataOff, dataLen, out);
                break;
            case SpiceProto.CURSOR_TYPE_COLOR8:
                decodeColor8(w, h, p, dataOff, dataLen, out);
                break;
            case SpiceProto.CURSOR_TYPE_COLOR16:
                decodeColor16(w, h, p, dataOff, dataLen, out);
                break;
            case SpiceProto.CURSOR_TYPE_COLOR24:
                decodeColor24(w, h, p, dataOff, dataLen, out);
                break;
            case SpiceProto.CURSOR_TYPE_COLOR32:
                decodeColor32(w, h, p, dataOff, dataLen, out);
                break;
            default:
                throw new CodecException(CodecException.UNSUPPORTED, "unsupported cursor type: " + ctype);
        }

        CursorImage img = new CursorImage(unique, w, h, hotX, hotY, out);
        current = img;
        hasImage = true;
        generation++;
        if ((flags & SpiceProto.CURSOR_FLAG_CACHE_ME) != 0) {
            cacheInsert(img);
        }
    }

    private static int expand5to8(int v) {
        int s = v & 0x1F;
        return (s << 3) | (s >>> 2);
    }

    private static void decodeMono(int w, int h, byte[] data, int off, int len, int[] out)
            throws CodecException {
        int bpl = (w + 7) / 8;
        int plane = bpl * h;
        if (len < 2 * plane) {
            throw new CodecException(CodecException.INVALID_FORMAT, "MONO cursor truncated");
        }
        int andBase = off;
        int xorBase = off + plane;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int mask = 0x80 >>> (x & 7);
                boolean andBit = (data[andBase + y * bpl + (x >>> 3)] & mask) != 0;
                boolean xorBit = (data[xorBase + y * bpl + (x >>> 3)] & mask) != 0;
                int px;
                if (!andBit && !xorBit) px = 0xFF000000;
                else if (!andBit && xorBit) px = 0xFFFFFFFF;
                else if (andBit && !xorBit) px = 0x00000000;
                else px = 0xFF000000;
                out[y * w + x] = px;
            }
        }
    }

    private static void decodeColor4(int w, int h, byte[] data, int off, int len, int[] out)
            throws CodecException {
        int pxBpl = (w + 1) / 2;
        int pxBytes = pxBpl * h;
        int palBytes = 16 * 4;
        int maskBpl = (w + 7) / 8;
        int maskBytes = maskBpl * h;
        if (len < pxBytes + palBytes + maskBytes) {
            throw new CodecException(CodecException.INVALID_FORMAT, "COLOR4 cursor truncated");
        }
        int palBase = off + pxBytes;
        int maskBase = palBase + palBytes;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int mask = 0x80 >>> (x & 7);
                boolean transp = (data[maskBase + y * maskBpl + (x >>> 3)] & mask) != 0;
                if (transp) {
                    out[y * w + x] = 0;
                } else {
                    int by = data[off + y * pxBpl + (x >>> 1)] & 0xFF;
                    int idx = ((x & 1) == 0) ? (by >>> 4) : (by & 0x0F);
                    out[y * w + x] = SpiceProto.getI32LE(data, palBase + idx * 4) | 0xFF000000;
                }
            }
        }
    }

    private static void decodeColor8(int w, int h, byte[] data, int off, int len, int[] out)
            throws CodecException {
        int pxBytes = w * h;
        int palBytes = 256 * 4;
        int maskBpl = (w + 7) / 8;
        int maskBytes = maskBpl * h;
        if (len < pxBytes + palBytes + maskBytes) {
            throw new CodecException(CodecException.INVALID_FORMAT, "COLOR8 cursor truncated");
        }
        int palBase = off + pxBytes;
        int maskBase = palBase + palBytes;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int mask = 0x80 >>> (x & 7);
                boolean transp = (data[maskBase + y * maskBpl + (x >>> 3)] & mask) != 0;
                if (transp) {
                    out[y * w + x] = 0;
                } else {
                    int idx = data[off + y * w + x] & 0xFF;
                    out[y * w + x] = SpiceProto.getI32LE(data, palBase + idx * 4) | 0xFF000000;
                }
            }
        }
    }

    private static void decodeColor16(int w, int h, byte[] data, int off, int len, int[] out)
            throws CodecException {
        int pxBytes = w * h * 2;
        int maskBpl = (w + 7) / 8;
        int maskBytes = maskBpl * h;
        if (len < pxBytes + maskBytes) {
            throw new CodecException(CodecException.INVALID_FORMAT, "COLOR16 cursor truncated");
        }
        int maskBase = off + pxBytes;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int mask = 0x80 >>> (x & 7);
                boolean transp = (data[maskBase + y * maskBpl + (x >>> 3)] & mask) != 0;
                if (transp) {
                    out[y * w + x] = 0;
                } else {
                    int v = SpiceProto.getU16LE(data, off + (y * w + x) * 2);
                    int b = expand5to8(v);
                    int g = expand5to8(v >>> 5);
                    int r = expand5to8(v >>> 10);
                    out[y * w + x] = 0xFF000000 | (r << 16) | (g << 8) | b;
                }
            }
        }
    }

    private static void decodeColor24(int w, int h, byte[] data, int off, int len, int[] out)
            throws CodecException {
        int pxBytes = w * h * 3;
        int maskBpl = (w + 7) / 8;
        int maskBytes = maskBpl * h;
        if (len < pxBytes + maskBytes) {
            throw new CodecException(CodecException.INVALID_FORMAT, "COLOR24 cursor truncated");
        }
        int maskBase = off + pxBytes;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int mask = 0x80 >>> (x & 7);
                boolean transp = (data[maskBase + y * maskBpl + (x >>> 3)] & mask) != 0;
                if (transp) {
                    out[y * w + x] = 0;
                } else {
                    int sp = off + (y * w + x) * 3;
                    int b = data[sp] & 0xFF;
                    int g = data[sp + 1] & 0xFF;
                    int r = data[sp + 2] & 0xFF;
                    out[y * w + x] = 0xFF000000 | (r << 16) | (g << 8) | b;
                }
            }
        }
    }

    private static void decodeColor32(int w, int h, byte[] data, int off, int len, int[] out)
            throws CodecException {
        int pxBytes = w * h * 4;
        int maskBpl = (w + 7) / 8;
        int maskBytes = maskBpl * h;
        if (len < pxBytes + maskBytes) {
            throw new CodecException(CodecException.INVALID_FORMAT, "COLOR32 cursor truncated");
        }
        int maskBase = off + pxBytes;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int mask = 0x80 >>> (x & 7);
                boolean transp = (data[maskBase + y * maskBpl + (x >>> 3)] & mask) != 0;
                if (transp) {
                    out[y * w + x] = 0;
                } else {
                    out[y * w + x] = SpiceProto.getI32LE(data, off + (y * w + x) * 4) | 0xFF000000;
                }
            }
        }
    }
}
