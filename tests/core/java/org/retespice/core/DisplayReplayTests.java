/* SPDX-License-Identifier: MIT */
package org.retespice.core;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Random;

import org.retespice.core.codec.CodecException;
import org.retespice.core.display.DisplayBudget;
import org.retespice.core.display.DisplayState;
import org.retespice.core.proto.SpiceProto;

/**
 * T069: a fixed run of display messages must give the same pixels, damage, counters and errors as v0.1.16.
 * The expected hashes were made with the drawing code of v0.1.16, before it was split up.
 */
final class DisplayReplayTests {

    private static final String[] EXPECTED = {
        "ea365939b34f1b05fdb62cfc0f8ffa11", "b826e24342672b8bd52604b586d1ad4d", "35998e201e41341c39e9ab98bb5b5259"
    };

    private static final int W = 320;
    private static final int H = 240;
    private static final int[] ROPS = {
        SpiceProto.ROPD_OP_PUT, SpiceProto.ROPD_OP_PUT, SpiceProto.ROPD_OP_PUT, SpiceProto.ROPD_OP_OR,
        SpiceProto.ROPD_OP_AND, SpiceProto.ROPD_OP_XOR, SpiceProto.ROPD_OP_BLACKNESS,
        SpiceProto.ROPD_OP_WHITENESS, SpiceProto.ROPD_OP_INVERS
    };

    static final class Msg {
        final int type;
        final byte[] body;
        Msg(int type, byte[] body) { this.type = type; this.body = body; }
    }

    private final Random rnd;
    private final List<Msg> out = new ArrayList<Msg>();
    private int nextId = 1;

    private DisplayReplayTests(long seed) { rnd = new Random(seed); }

    static void runAll(DisplayCodecTests.Checker c) throws Exception {
        for (int seed = 0; seed < EXPECTED.length; seed++) {
            c.checkEq("Replay " + seed + " draws the same as v0.1.16", EXPECTED[seed], replay(messages(seed, 3000)));
        }
    }

    static List<Msg> messages(long seed, int count) {
        DisplayReplayTests g = new DisplayReplayTests(seed);
        g.surface(0, W, H, SpiceProto.SURFACE_FMT_32_xRGB, true);
        g.surface(1, 100, 80, SpiceProto.SURFACE_FMT_32_ARGB, false);
        g.surface(2, 64, 64, SpiceProto.SURFACE_FMT_16_555, false);
        g.streamCreate(1);
        while (g.out.size() < count) g.next();
        return g.out;
    }

    static String replay(List<Msg> msgs) throws Exception {
        DisplayState st = new DisplayState(DisplayBudget.forHeapMb(64));
        st.videoDecoder = new DisplayState.VideoDecoder() {
            @Override public int decode(int id, int codec, byte[] d, int off, int len, int w, int h, int[] argb) {
                if (d[off] == 0) return DisplayState.VIDEO_ERR;
                for (int i = 0; i < w * h; i++) argb[i] = 0xFF000000 | d[off + i % len] * 0x010305 + i;
                return DisplayState.VIDEO_OK;
            }
            @Override public void destroyStream(int id) {}
            @Override public void destroyAllStreams() {}
        };
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        DisplayState.Rect[] rects = new DisplayState.Rect[DisplayState.MAX_DIRTY_RECTS];
        for (int i = 0; i < msgs.size(); i++) {
            Msg m = msgs.get(i);
            String result = "ok";
            try {
                apply(st, m);
            } catch (CodecException ex) {
                result = ex.code + " " + ex.getMessage();
            }
            StringBuilder sb = new StringBuilder(result);
            int n = st.drainDirtyRects(rects);
            for (int k = 0; k < n; k++) {
                sb.append(' ').append(rects[k].top).append(',').append(rects[k].left)
                        .append(',').append(rects[k].bottom).append(',').append(rects[k].right);
            }
            sha.update(sb.toString().getBytes("UTF-8"));
            if (i % 25 == 24 || i == msgs.size() - 1) hashSurfaces(st, sha);
        }
        sha.update(counters(st).getBytes("UTF-8"));
        StringBuilder hex = new StringBuilder();
        for (byte b : sha.digest()) hex.append(String.format("%02x", b));
        return hex.substring(0, 32);
    }

    /** As the app does it: stream data is prepared, decoded and committed, all else goes to handleMsg. */
    static void apply(DisplayState st, Msg m) throws CodecException {
        apply(st, m.type, m.body);
    }

    static void apply(DisplayState st, int type, byte[] body) throws CodecException {
        boolean sized = type == SpiceProto.MSG_DISPLAY_STREAM_DATA_SIZED;
        if (!sized && type != SpiceProto.MSG_DISPLAY_STREAM_DATA) {
            st.handleMsg(type, body);
            return;
        }
        DisplayState.StreamJob job = new DisplayState.StreamJob();
        if (!st.prepareStreamJob(body, sized, job)) return;
        int[] frame = new int[job.w * job.h];
        st.commitStreamFrame(job, frame, st.decodeStreamJob(job, body, frame));
    }

    private static void hashSurfaces(DisplayState st, MessageDigest sha) {
        for (int id = 0; id < 4; id++) {
            DisplayState.Surface s = st.findSurface(id);
            if (s == null) continue;
            ByteBuffer b = ByteBuffer.allocate(s.pixels.length * 4);
            b.asIntBuffer().put(s.pixels);
            sha.update(b.array());
        }
    }

    private static String counters(DisplayState st) throws Exception {
        Field[] all = DisplayState.DisplayStats.class.getFields();
        Arrays.sort(all, new Comparator<Field>() {
            @Override public int compare(Field a, Field b) { return a.getName().compareTo(b.getName()); }
        });
        StringBuilder sb = new StringBuilder();
        for (Field f : all) {
            Object v = f.get(st.stats);
            sb.append(f.getName()).append('=').append(v instanceof long[] ? Arrays.toString((long[]) v) : v).append(' ');
        }
        return sb.append(st.cacheBytes()).append(' ').append(st.cacheCount()).append(' ').append(st.primaryDraws())
                .append(' ').append(st.primaryGeneration()).append(' ').append(st.primaryKeeps())
                .append(' ').append(st.headCount()).append(' ').append(st.isPrimaryBlank()).toString();
    }

    // ------------------------------------------------------------------ messages

    private int pick(int n) { return rnd.nextInt(n); }

    private void add(int type, Bytes b) {
        byte[] body = b.done();
        if (pick(60) == 0) body = Arrays.copyOf(body, pick(body.length + 1)); // cut short
        out.add(new Msg(type, body));
    }

    private void surface(int id, int w, int h, int fmt, boolean primary) {
        out.add(new Msg(SpiceProto.MSG_DISPLAY_SURFACE_CREATE, new Bytes().i32(id).i32(w).i32(h).i32(fmt)
                .i32(primary ? SpiceProto.SURFACE_FLAG_PRIMARY : 0).done()));
    }

    private void streamCreate(int id) {
        add(SpiceProto.MSG_DISPLAY_STREAM_CREATE, clip(new Bytes().i32(0).i32(id)
                .u8(pick(2)).u8(SpiceProto.VIDEO_CODEC_VP8).i32(0).i32(0)
                .i32(40).i32(30).i32(40).i32(30).i32(20).i32(20).i32(20 + 30 * (1 + pick(3))).i32(20 + 40 * (1 + pick(3)))));
    }

    private void next() {
        switch (pick(100)) {
            case 0:
                if (pick(2) == 0) surface(0, W, H, SpiceProto.SURFACE_FMT_32_xRGB, true);
                else surface(0, W + pick(20), H, SpiceProto.SURFACE_FMT_32_xRGB, true);
                return;
            case 1:
                add(SpiceProto.MSG_DISPLAY_MARK, new Bytes());
                return;
            case 2:
                add(SpiceProto.MSG_DISPLAY_INVAL_LIST, new Bytes().u16(1).u8(1).i32(1 + pick(nextId)).i32(0));
                return;
            case 3:
                add(SpiceProto.MSG_DISPLAY_MONITORS_CONFIG, new Bytes().u16(2).u16(4)
                        .i32(0).i32(0).i32(W).i32(H).i32(0).i32(0).i32(0)
                        .i32(1).i32(1).i32(100).i32(80).i32(0).i32(0).i32(0));
                return;
            case 4:
                streamCreate(1 + pick(2));
                return;
            case 5:
                add(SpiceProto.MSG_DISPLAY_STREAM_CLIP, clip(new Bytes().i32(1)));
                return;
            case 6: case 7: case 8:
                byte[] data = new byte[9];
                rnd.nextBytes(data);
                Bytes f = new Bytes().i32(1).i32(0).i32(data.length);
                for (byte b : data) f.u8(b);
                add(SpiceProto.MSG_DISPLAY_STREAM_DATA, f);
                return;
            case 9:
                if (pick(10) == 0) {
                    out.add(new Msg(SpiceProto.MSG_DISPLAY_RESET, new byte[0]));
                    surface(0, W, H, SpiceProto.SURFACE_FMT_32_xRGB, true);
                    surface(1, 100, 80, SpiceProto.SURFACE_FMT_32_ARGB, false);
                    surface(2, 64, 64, SpiceProto.SURFACE_FMT_16_555, false);
                }
                return;
            default:
                draw();
        }
    }

    private void draw() {
        int w = 1 + pick(70);
        int h = 1 + pick(60);
        boolean scaled = pick(4) == 0;
        Bytes b = base(scaled ? 1 + pick(120) : w, scaled ? 1 + pick(90) : h);
        switch (pick(11)) {
            case 0: case 1: case 2: case 3:
                b.offset(1).rect(pick(6) == 0 ? pick(9) - 4 : 0, 0, w, h).u16(rop()).u8(0).mask();
                add(pick(5) == 0 ? SpiceProto.MSG_DISPLAY_DRAW_BLEND : SpiceProto.MSG_DISPLAY_DRAW_COPY,
                        b.images(w, h));
                return;
            case 4:
                b.brush().u16(rop()).mask();
                add(SpiceProto.MSG_DISPLAY_DRAW_FILL, b.images(w, h));
                return;
            case 5:
                b.offset(1).rect(0, 0, w, h).brush().u16(rop()).u8(0).mask();
                add(SpiceProto.MSG_DISPLAY_DRAW_OPAQUE, b.images(w, h));
                return;
            case 6:
                b.u8(pick(4)).u8(pick(4) == 0 ? 0 : pick(256)).offset(1).rect(0, 0, w, h);
                add(SpiceProto.MSG_DISPLAY_DRAW_ALPHA_BLEND, b.images(w, h));
                return;
            case 7:
                b.offset(1).rect(0, 0, w, h).i32(0).i32(pick(4) * 0x101010);
                add(SpiceProto.MSG_DISPLAY_DRAW_TRANSPARENT, b.images(w, h));
                return;
            case 8:
                b.mask();
                add(SpiceProto.MSG_DISPLAY_DRAW_BLACKNESS + pick(3), b.images(w, h));
                return;
            case 9:
                add(SpiceProto.MSG_DISPLAY_COPY_BITS, b.i32(pick(W + 40) - 20).i32(pick(H + 40) - 20));
                return;
            default:
                add(SpiceProto.MSG_DISPLAY_DRAW_TEXT, b);
        }
    }

    private int rop() { return ROPS[pick(ROPS.length)] | (pick(5) == 0 ? 1 << pick(3) : 0) | (pick(9) == 0 ? 1 << 10 : 0); }

    private Bytes base(int w, int h) {
        int sid = pick(20) == 0 ? 9 : pick(6) == 0 ? 1 + pick(2) : 0;
        int left = pick(sid == 0 ? W : 90) - 10;
        int top = pick(sid == 0 ? H : 70) - 10;
        return clip(new Bytes().i32(sid).i32(top).i32(left).i32(top + h).i32(left + w));
    }

    private Bytes clip(Bytes b) {
        if (pick(3) > 0) return b.u8(SpiceProto.CLIP_NONE);
        int n = pick(5);
        b.u8(SpiceProto.CLIP_RECTS).i32(n);
        for (int i = 0; i < n; i++) {
            int t = pick(H), l = pick(W);
            b.i32(t).i32(l).i32(t + pick(100)).i32(l + pick(150));
        }
        return b;
    }

    /** Little-endian writer; offsets to images are filled in when the images are appended. */
    private final class Bytes {
        private byte[] buf = new byte[256];
        private int len;
        private final List<Integer> slots = new ArrayList<Integer>();

        Bytes u8(int v) {
            if (len == buf.length) buf = Arrays.copyOf(buf, len * 2);
            buf[len++] = (byte) v;
            return this;
        }
        Bytes u16(int v) { return u8(v).u8(v >> 8); }
        Bytes i32(int v) { return u16(v).u16(v >> 16); }
        Bytes offset(int unused) {
            slots.add(Integer.valueOf(len));
            return i32(0);
        }
        Bytes rect(int x, int y, int w, int h) { return i32(y).i32(x).i32(y + h).i32(x + w); }

        Bytes brush() {
            int t = pick(4);
            if (t == 0) return u8(SpiceProto.BRUSH_NONE);
            if (t < 3) return u8(SpiceProto.BRUSH_SOLID).i32(rnd.nextInt() & 0xFFFFFF);
            return u8(SpiceProto.BRUSH_PATTERN).offset(2).i32(pick(40) - 20).i32(pick(40) - 20);
        }

        Bytes mask() {
            u8(pick(2)).i32(pick(5)).i32(pick(5));
            return pick(5) == 0 ? offset(3) : i32(0);
        }

        Bytes images(int w, int h) {
            for (int i = 0; i < slots.size(); i++) {
                int at = slots.get(i).intValue();
                SpiceProto.putI32LE(buf, at, len);
                if (i == 0) image(w, h);
                else image(1 + pick(30), 1 + pick(30));
            }
            return this;
        }

        private void image(int w, int h) {
            int kind = pick(12);
            int id = nextId;
            int flags = 0;
            if (kind < 9 && pick(3) == 0) {
                flags = SpiceProto.IMAGE_FLAG_CACHE_ME;
                nextId++;
            }
            if (kind == 9 || kind == 10) {
                boolean cached = kind == 9;
                i32(cached ? Math.max(1, nextId - 1 - pick(12)) : 0).i32(0)
                        .u8(cached ? SpiceProto.IMAGE_TYPE_FROM_CACHE : SpiceProto.IMAGE_TYPE_SURFACE)
                        .u8(0).i32(w).i32(h).i32(pick(3));
                return;
            }
            int fmt = kind < 3 ? SpiceProto.BITMAP_FMT_32BIT : kind < 5 ? SpiceProto.BITMAP_FMT_RGBA
                    : kind == 5 ? SpiceProto.BITMAP_FMT_24BIT : SpiceProto.BITMAP_FMT_16BIT;
            int type = kind == 11 ? SpiceProto.IMAGE_TYPE_JPEG : kind < 7 ? SpiceProto.IMAGE_TYPE_BITMAP
                    : SpiceProto.IMAGE_TYPE_QUIC;
            i32(id).i32(0).u8(type).u8(flags).i32(w).i32(h);
            if (type == SpiceProto.IMAGE_TYPE_JPEG) {
                i32(3).u8(1).u8(2).u8(3);
                return;
            }
            int seed = rnd.nextInt();
            if (type == SpiceProto.IMAGE_TYPE_QUIC) {
                int[] px = new int[w * h];
                for (int i = 0; i < px.length; i++) px[i] = 0xFF000000 | (seed + i / 7 * 0x030201 & 0xFFFFFF);
                byte[] q = QuicTestEncoder.encode(4 /* RGB32 */, w, h, px);
                i32(q.length);
                for (byte b : q) u8(b);
                return;
            }
            int bytes = fmt == SpiceProto.BITMAP_FMT_16BIT ? 2 : fmt == SpiceProto.BITMAP_FMT_24BIT ? 3 : 4;
            int stride = (w * bytes + 3) / 4 * 4;
            u8(fmt).u8(pick(2) == 0 ? SpiceProto.BITMAP_FLAG_TOP_DOWN : 0).i32(w).i32(h).i32(stride).i32(0);
            for (int i = 0; i < stride * h; i++) u8((i / 5 % 3 == 0 ? 0 : seed >> i % 4 * 8) + i / stride);
        }

        byte[] done() { return Arrays.copyOf(buf, len); }
    }
}
