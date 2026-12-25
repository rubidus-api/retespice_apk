/* SPDX-License-Identifier: MIT */
package org.retespice.core;

import java.util.Arrays;
import java.util.Random;

import org.retespice.core.display.DisplayBudget;
import org.retespice.core.display.DisplayState;
import org.retespice.core.display.DisplayState.Rect;
import org.retespice.core.display.OverlayRegion;
import org.retespice.core.input.ScrollSteps;
import org.retespice.core.proto.SpiceProto;

/** A video frame above the surface must look as if every frame had been drawn into the surface in turn. */
final class OverlayRegionTests {

    private static final int W = 96, H = 72;

    private OverlayRegionTests() {}

    static void run(DisplayCodecTests.Checker c) throws Exception {
        rects(c);
        messages(c);
        int bad = 0, cut = 0, copied = 0;
        for (int seed = 0; seed < 100; seed++) {
            int[] r = replay(seed);
            bad += r[0];
            cut += r[1];
            copied += r[2];
        }
        c.checkEq("overlay and direct drawing show the same pixels", Integer.valueOf(0), Integer.valueOf(bad));
        c.check("both ways were used, cut=" + cut + " copied=" + copied, cut > 500 && copied > 500);
        scroll(c);
    }

    private static void rects(DisplayCodecTests.Checker c) {
        Rect whole = new Rect(0, 0, 10, 10);
        Rect[] ring = OverlayRegion.subtract(new Rect[] { whole }, new Rect[] { new Rect(3, 3, 7, 7) });
        c.check("a hole leaves four parts", ring.length == 4 && OverlayRegion.area(ring) == 84);
        c.checkEq("nothing left", Integer.valueOf(0),
                Integer.valueOf(OverlayRegion.subtract(ring, new Rect[] { whole }).length));
        c.checkEq("empty clip shows nothing", Integer.valueOf(0),
                Integer.valueOf(OverlayRegion.visible(whole, new Rect[0]).length));
        c.checkEq("no clip shows all", Long.valueOf(100), Long.valueOf(OverlayRegion.area(OverlayRegion.visible(whole, null))));
    }

    private static void messages(DisplayCodecTests.Checker c) {
        byte[] copy = copy(new Rect(10, 10, 20, 30), null, 1);
        Rect[] r = OverlayRegion.replaced(SpiceProto.MSG_DISPLAY_DRAW_COPY, copy, 0);
        c.check("a plain copy replaces its box", r != null && r.length == 1 && OverlayRegion.area(r) == 200);
        c.check("on another surface it replaces nothing",
                OverlayRegion.replaced(SpiceProto.MSG_DISPLAY_DRAW_COPY, copy, 5).length == 0);
        int img = SpiceProto.getI32LE(copy, 21);
        copy[img + 8] = (byte) SpiceProto.IMAGE_TYPE_SURFACE;
        c.check("a copy from a surface needs the frame", OverlayRegion.replaced(SpiceProto.MSG_DISPLAY_DRAW_COPY, copy, 0) == null);
        copy = copy(new Rect(10, 10, 20, 30), null, 1);
        SpiceProto.putU16LE(copy, 41, SpiceProto.ROPD_OP_XOR);
        c.check("XOR needs the frame", OverlayRegion.replaced(SpiceProto.MSG_DISPLAY_DRAW_COPY, copy, 0) == null);
        copy = copy(new Rect(10, 10, 20, 30), null, 1);
        SpiceProto.putU32LE(copy, img + 10, 19);
        c.check("an image smaller than its area leaves pixels", OverlayRegion.replaced(SpiceProto.MSG_DISPLAY_DRAW_COPY, copy, 0) == null);
        c.check("a cut off message", OverlayRegion.replaced(SpiceProto.MSG_DISPLAY_DRAW_COPY, Arrays.copyOf(copy, 30), 0) == null);
        c.check("COPY_BITS reads the surface", OverlayRegion.replaced(SpiceProto.MSG_DISPLAY_COPY_BITS, new byte[64], 0) == null);
    }

    private static void putRect(byte[] b, int off, Rect r) {
        SpiceProto.putI32LE(b, off, r.top);
        SpiceProto.putI32LE(b, off + 4, r.left);
        SpiceProto.putI32LE(b, off + 8, r.bottom);
        SpiceProto.putI32LE(b, off + 12, r.right);
    }

    private static int base(byte[] b, Rect box, Rect[] clips) {
        putRect(b, 4, box);
        if (clips == null) return 21;
        b[20] = SpiceProto.CLIP_RECTS;
        SpiceProto.putU32LE(b, 21, clips.length);
        for (int i = 0; i < clips.length; i++) putRect(b, 25 + 16 * i, clips[i]);
        return 25 + 16 * clips.length;
    }

    private static byte[] copy(Rect box, Rect[] clips, int color) {
        int w = box.right - box.left, h = box.bottom - box.top;
        int at = 21 + (clips == null ? 0 : 4 + 16 * clips.length);
        int img = at + 36, data = img + 18 + 18;
        byte[] b = new byte[data + 4 * w * h];
        base(b, box, clips);
        SpiceProto.putU32LE(b, at, img);
        putRect(b, at + 4, new Rect(0, 0, h, w));
        SpiceProto.putU16LE(b, at + 20, SpiceProto.ROPD_OP_PUT);
        b[img + 8] = (byte) SpiceProto.IMAGE_TYPE_BITMAP;
        SpiceProto.putU32LE(b, img + 10, w);
        SpiceProto.putU32LE(b, img + 14, h);
        b[img + 18] = 8; /* 32 bit */
        b[img + 19] = 4; /* top down */
        SpiceProto.putU32LE(b, img + 20, w);
        SpiceProto.putU32LE(b, img + 24, h);
        SpiceProto.putU32LE(b, img + 28, 4 * w);
        for (int i = 0; i < w * h; i++) SpiceProto.putI32LE(b, data + 4 * i, color * 7919 + i);
        return b;
    }

    private static byte[] fill(Rect box, Rect[] clips, int color, int rop) {
        byte[] b = new byte[21 + (clips == null ? 0 : 4 + 16 * clips.length) + 20];
        int at = base(b, box, clips);
        b[at] = SpiceProto.BRUSH_SOLID;
        SpiceProto.putI32LE(b, at + 1, color);
        SpiceProto.putU16LE(b, at + 5, rop);
        return b;
    }

    private static Rect rect(Random r) {
        int top = r.nextInt(H - 8), left = r.nextInt(W - 8);
        return new Rect(top, left, top + 1 + r.nextInt(H - top), left + 1 + r.nextInt(W - left));
    }

    private static DisplayState screen() throws Exception {
        DisplayState d = new DisplayState(DisplayBudget.forHeapMb(64));
        byte[] s = new byte[20];
        SpiceProto.putU32LE(s, 4, W);
        SpiceProto.putU32LE(s, 8, H);
        SpiceProto.putU32LE(s, 12, SpiceProto.SURFACE_FMT_32_xRGB);
        SpiceProto.putU32LE(s, 16, SpiceProto.SURFACE_FLAG_PRIMARY);
        d.handleMsg(SpiceProto.MSG_DISPLAY_SURFACE_CREATE, s);
        return d;
    }

    /** The overlay as VideoPipeline keeps it. */
    private static final class Frame {
        Rect dest;
        int[] pixels;
        Rect[] shown;
    }

    private static void store(DisplayState d, Frame f, Rect[] parts) {
        if (parts.length == 0) return;
        int w = f.dest.right - f.dest.left, h = f.dest.bottom - f.dest.top;
        synchronized (d.lock) {
            d.blitRawStreamOverlay(0, SpiceProto.STREAM_FLAG_TOP_DOWN, w, h, w, h, f.dest, parts, f.pixels.clone());
        }
    }

    private static int[] replay(int seed) throws Exception {
        Random r = new Random(seed);
        DisplayState direct = screen(), layered = screen();
        Frame front = null;
        int bad = 0, cuts = 0, copies = 0;
        for (int step = 0; step < 80; step++) {
            Rect box = rect(r);
            Rect[] clips = r.nextInt(3) == 0 ? new Rect[] { rect(r) } : null;
            int kind = r.nextInt(10);
            if (kind < 4) {
                Frame f = new Frame();
                f.dest = box;
                f.pixels = new int[(box.right - box.left) * (box.bottom - box.top)];
                Arrays.fill(f.pixels, 0xFF000000 | r.nextInt());
                f.shown = OverlayRegion.visible(box, clips);
                store(direct, f, f.shown);
                if (front != null) store(layered, front, OverlayRegion.subtract(front.shown, f.shown));
                front = f;
            } else {
                int type = kind < 7 ? SpiceProto.MSG_DISPLAY_DRAW_COPY : SpiceProto.MSG_DISPLAY_DRAW_FILL;
                byte[] msg = kind < 7 ? copy(box, clips, step)
                        : fill(box, clips, r.nextInt(), kind == 9 ? SpiceProto.ROPD_OP_XOR : SpiceProto.ROPD_OP_PUT);
                direct.handleMsg(type, msg);
                Rect[] cut = OverlayRegion.replaced(type, msg, 0);
                if (cut == null && front != null) {
                    store(layered, front, front.shown);
                    front = null;
                    copies++;
                }
                layered.handleMsg(type, msg);
                if (cut != null && front != null && OverlayRegion.touches(front.shown, cut)) {
                    front.shown = OverlayRegion.subtract(front.shown, cut);
                    cuts++;
                }
            }
            int[] seen = layered.primarySurface().pixels.clone();
            if (front != null) {
                int w = front.dest.right - front.dest.left;
                for (Rect p : front.shown) {
                    for (int y = p.top; y < p.bottom; y++) {
                        System.arraycopy(front.pixels, (y - front.dest.top) * w + p.left - front.dest.left,
                                seen, y * W + p.left, p.right - p.left);
                    }
                }
            }
            if (!Arrays.equals(seen, direct.primarySurface().pixels)) bad++;
        }
        return new int[] { bad, cuts, copies };
    }

    private static void scroll(DisplayCodecTests.Checker c) {
        ScrollSteps s = new ScrollSteps();
        c.checkEq("one notch", Integer.valueOf(1), Integer.valueOf(s.add(1f, 1000)));
        c.checkEq("a fast wheel keeps its distance", Integer.valueOf(4), Integer.valueOf(s.add(4f, 1010)));
        c.checkEq("the other way at once", Integer.valueOf(-1), Integer.valueOf(s.add(-1f, 1020)));
        int sum = 0, sent = 0, first = s.add(0.1f, 5000);
        for (int i = 1; i < 100; i++) {
            int n = s.add(0.1f, 5000 + 8 * i);
            sum += n;
            if (n != 0) sent++;
        }
        c.check("a touchpad moves at once", first == 1);
        c.check("small movements add up, total " + (sum + first), sum + first >= 9 && sum + first <= 11 && sent <= 10);
        c.checkEq("nothing for nothing", Integer.valueOf(0), Integer.valueOf(s.add(0f, 9000)));
    }
}
