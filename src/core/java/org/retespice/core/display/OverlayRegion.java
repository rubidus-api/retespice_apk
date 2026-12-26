/* SPDX-License-Identifier: MIT */
package org.retespice.core.display;

import java.util.ArrayList;

import org.retespice.core.codec.CodecException;
import org.retespice.core.display.DisplayState.Rect;
import org.retespice.core.proto.SpiceProto;

/**
 * Which part of a video frame on top of the surfaces is still valid. A draw that only replaces pixels
 * cuts its area out of the frame, so the frame need not be copied into the surface first. The result
 * is the same picture as drawing every frame into the surface in the order of the messages.
 */
public final class OverlayRegion {

    /** Above this, copying the frame is cheaper than drawing it in pieces. */
    public static final int MAX_RECTS = 32;

    private OverlayRegion() {}

    /** The visible part of a frame: dest, or the parts of it inside the clip rectangles. */
    public static Rect[] visible(Rect dest, Rect[] clips) {
        ArrayList<Rect> out = new ArrayList<Rect>();
        int n = clips == null ? 1 : clips.length;
        for (int i = 0; i < n; i++) {
            Rect r = clips == null ? dest : dest.intersect(clips[i]);
            if (!r.isEmpty()) out.add(r);
        }
        return out.toArray(new Rect[out.size()]);
    }

    /** What is left of a without b. The parts do not overlap if those of a do not. */
    public static Rect[] subtract(Rect[] a, Rect[] b) { return subtract(a, b, Integer.MAX_VALUE); }

    /** The same, or null as soon as there are more parts than that: the work grows with their square. */
    public static Rect[] subtract(Rect[] a, Rect[] b, int maxParts) {
        ArrayList<Rect> left = new ArrayList<Rect>();
        for (Rect r : a) left.add(r);
        for (Rect cut : b) {
            if (left.size() > maxParts) return null;
            ArrayList<Rect> next = new ArrayList<Rect>(left.size() + 4);
            for (Rect r : left) {
                Rect in = r.intersect(cut);
                if (in.isEmpty()) {
                    next.add(r);
                    continue;
                }
                add(next, r.top, r.left, in.top, r.right);
                add(next, in.top, r.left, in.bottom, in.left);
                add(next, in.top, in.right, in.bottom, r.right);
                add(next, in.bottom, r.left, r.bottom, r.right);
            }
            left = next;
        }
        return left.size() > maxParts ? null : left.toArray(new Rect[left.size()]);
    }

    private static void add(ArrayList<Rect> out, int top, int left, int bottom, int right) {
        if (bottom > top && right > left) out.add(new Rect(top, left, bottom, right));
    }

    public static boolean touches(Rect[] a, Rect[] b) {
        for (Rect x : a) {
            for (Rect y : b) {
                if (Math.max(x.left, y.left) < Math.min(x.right, y.right)
                        && Math.max(x.top, y.top) < Math.min(x.bottom, y.bottom)) return true;
            }
        }
        return false;
    }

    /** Pixels in all parts together. */
    public static long area(Rect[] a) {
        long sum = 0L;
        for (Rect r : a) sum += ((long) r.right - r.left) * ((long) r.bottom - r.top);
        return sum;
    }

    /**
     * The area on surfaceId that a draw message replaces without looking at what was there and without
     * reading any surface. Null when the message is anything else; then the frame has to be copied into
     * the surface first if it matters to the message.
     */
    public static Rect[] replaced(int type, byte[] msg, int surfaceId) {
        if (type != SpiceProto.MSG_DISPLAY_DRAW_COPY && type != SpiceProto.MSG_DISPLAY_DRAW_FILL) return null;
        try {
            int[] pos = new int[1];
            DrawParser.DisplayBase base = DrawParser.parseDisplayBase(msg, pos);
            DrawParser.Draw d = DrawParser.parseDraw(type, base, msg, pos);
            if (d.rop != SpiceProto.ROPD_OP_PUT || (d.mask != null && d.mask.bitmapOff != 0L)) return null;
            if (type == SpiceProto.MSG_DISPLAY_DRAW_FILL) {
                if (d.brush.type != SpiceProto.BRUSH_SOLID) return null;
            } else if (!coversBox(msg, d)) {
                return null;
            }
            if (base.surfaceId != surfaceId) return new Rect[0];
            return visible(base.box, base.clip.hasClip ? base.clip.rects : null);
        } catch (CodecException malformed) {
            return null;
        }
    }

    /** The image is in the message or the cache, and has a pixel for every pixel of the box. */
    private static boolean coversBox(byte[] msg, DrawParser.Draw d) {
        if (d.srcOff > msg.length - 18L) return false;
        int off = (int) d.srcOff;
        if ((msg[off + 8] & 0xFF) == SpiceProto.IMAGE_TYPE_SURFACE) return false;
        Rect a = d.srcArea;
        return a.left >= 0 && a.top >= 0 && a.right > a.left && a.bottom > a.top
                && a.right <= SpiceProto.getU32LE(msg, off + 10)
                && a.bottom <= SpiceProto.getU32LE(msg, off + 14);
    }
}
