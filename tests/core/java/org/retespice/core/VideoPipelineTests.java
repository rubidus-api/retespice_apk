/* SPDX-License-Identifier: MIT */
package org.retespice.core;

import org.retespice.core.display.DisplayState;
import org.retespice.core.proto.SpiceProto;
import org.retespice.core.display.DisplayState.Rect;
import org.retespice.core.display.DisplayState.StreamJob;
import org.retespice.core.video.StreamReport;
import org.retespice.core.video.VideoQueue;
import org.retespice.core.video.VideoTimings;
import org.retespice.core.video.VideoMemory;
import org.retespice.core.video.VideoNegotiator;

final class VideoPipelineTests {
    private static byte[] streamCreate(int id) {
        byte[] m = new byte[51];
        SpiceProto.putU32LE(m, 4, id);
        m[9] = (byte) SpiceProto.VIDEO_CODEC_MJPEG;
        SpiceProto.putU32LE(m, 18, 2);
        SpiceProto.putU32LE(m, 22, 2);
        SpiceProto.putU32LE(m, 26, 2);
        SpiceProto.putU32LE(m, 30, 2);
        SpiceProto.putU32LE(m, 42, 2);
        SpiceProto.putU32LE(m, 46, 2);
        return m;
    }

    private static byte[] fill(int color) {
        byte[] m = new byte[41];
        SpiceProto.putU32LE(m, 12, 4);
        SpiceProto.putU32LE(m, 16, 4);
        m[21] = SpiceProto.BRUSH_SOLID;
        SpiceProto.putU32LE(m, 22, color);
        SpiceProto.putU16LE(m, 26, SpiceProto.ROPD_OP_PUT);
        return m;
    }

    private static String report(byte[] b) {
        if (b == null) return "none";
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < b.length; i += 4) s.append(i == 0 ? "" : ",").append(SpiceProto.getI32LE(b, i));
        return b.length + ":" + s;
    }

    private static byte[] streamData(int id, int mmTime) {
        byte[] m = new byte[13];
        SpiceProto.putI32LE(m, 0, id);
        SpiceProto.putI32LE(m, 4, mmTime);
        SpiceProto.putU32LE(m, 8, 1);
        return m;
    }

    private static void streamReport(DisplayCodecTests.Checker c) throws Exception {
        StreamReport.Clock clock = new StreamReport.Clock();
        StreamReport r = new StreamReport(3, 9, 2, 1000);
        c.checkEq("no report before the clock is known", "none", report(r.frame(1, 0, clock)));
        clock.set(5000, 100);
        c.checkEq("window not full", "none", report(r.frame(5100, 150, clock)));
        c.checkEq("full window: ids, times, frames, drops, delay, no audio", "32:3,9,5100,5150,2,0,50,-1",
                report(r.frame(5150, 200, clock)));
        c.checkEq("window restarts", "none", report(r.frame(5160, 210, clock)));

        r = new StreamReport(1, 1, 100, 50);
        r.frame(5100, 100, clock);
        c.checkEq("timeout", "32:1,1,5100,5200,2,0,50,-1", report(r.frame(5200, 250, clock)));

        r = new StreamReport(1, 1, 100, 10000);
        r.frame(4990, 100, clock);
        r.frame(4990, 100, clock);
        r.frame(5001, 100, clock);
        r.frame(4990, 100, clock);
        c.checkEq("on-time frame breaks the late run", "none", report(r.frame(4990, 100, clock)));
        c.checkEq("three late in a row", "32:1,1,4990,4990,6,5,-10,-1", report(r.frame(4990, 100, clock)));

        r = new StreamReport(1, 1, 1, 10000);
        c.checkEq("mm_time 0 is not late", "32:1,1,0,0,1,0,0,-1", report(r.frame(0, 100, clock)));
        clock.set(0xFFFFFFF0L, 0);
        c.checkEq("u32 wrap keeps a small delay", "32:1,1,8,8,1,0,8,-1", report(r.frame(8, 16, clock)));

        DisplayState st = new DisplayState();
        byte[] sc = new byte[20];
        SpiceProto.putU32LE(sc, 4, 4);
        SpiceProto.putU32LE(sc, 8, 4);
        SpiceProto.putU32LE(sc, 12, SpiceProto.SURFACE_FMT_32_xRGB);
        SpiceProto.putU32LE(sc, 16, SpiceProto.SURFACE_FLAG_PRIMARY);
        st.handleMsg(SpiceProto.MSG_DISPLAY_SURFACE_CREATE, sc);
        st.handleMsg(SpiceProto.MSG_DISPLAY_STREAM_CREATE, streamCreate(7));
        byte[] on = new byte[16];
        SpiceProto.putU32LE(on, 0, 7);
        SpiceProto.putU32LE(on, 4, 42);
        SpiceProto.putU32LE(on, 8, 1);
        SpiceProto.putU32LE(on, 12, 1000);
        st.handleMsg(SpiceProto.MSG_DISPLAY_STREAM_ACTIVATE_REPORT, on);
        st.prepareStreamJob(streamData(7, 0), false, new StreamJob());
        c.check("ignored while the feature is off", st.takeStreamReport() == null);
        st.mmClock = clock;
        st.handleMsg(SpiceProto.MSG_DISPLAY_STREAM_ACTIVATE_REPORT, on);
        st.prepareStreamJob(streamData(7, 0), false, new StreamJob());
        c.checkEq("activated stream reports on arrival", "32:7,42,0,0,1,0,0,-1", report(st.takeStreamReport()));
        c.check("report taken once", st.takeStreamReport() == null);
        st.handleMsg(SpiceProto.MSG_DISPLAY_STREAM_CREATE, streamCreate(7));
        st.prepareStreamJob(streamData(7, 0), false, new StreamJob());
        c.check("re-created stream needs a new activation", st.takeStreamReport() == null);
        SpiceProto.putU32LE(on, 0, 99);
        st.handleMsg(SpiceProto.MSG_DISPLAY_STREAM_ACTIVATE_REPORT, on);
        boolean refused = false;
        try { st.handleMsg(SpiceProto.MSG_DISPLAY_STREAM_ACTIVATE_REPORT, new byte[15]); }
        catch (org.retespice.core.codec.CodecException shortMsg) { refused = true; }
        c.check("unknown stream ignored, short message refused", refused);
        int cap = 1 << SpiceProto.DISPLAY_CAP_STREAM_REPORT;
        c.check("capability only on request", (VideoNegotiator.displayCaps(0) & cap) == 0
                && (VideoNegotiator.displayCaps(0, false) & cap) == 0 && (VideoNegotiator.displayCaps(0, true) & cap) != 0);
    }

    /** A sleeping guest has no surface, a head that is off, or a black screen that is marked and drawn. */
    private static void darkGuest(DisplayCodecTests.Checker c) throws Exception {
        DisplayState st = new DisplayState();
        c.check("no surface is dark", st.isGuestDark());
        byte[] sc = new byte[20];
        SpiceProto.putU32LE(sc, 4, 4);
        SpiceProto.putU32LE(sc, 8, 4);
        SpiceProto.putU32LE(sc, 12, SpiceProto.SURFACE_FMT_32_xRGB);
        SpiceProto.putU32LE(sc, 16, SpiceProto.SURFACE_FLAG_PRIMARY);
        st.handleMsg(SpiceProto.MSG_DISPLAY_SURFACE_CREATE, sc);
        c.check("undrawn surface is dark", st.isGuestDark());
        st.handleMsg(SpiceProto.MSG_DISPLAY_DRAW_FILL, fill(0));
        st.handleMsg(SpiceProto.MSG_DISPLAY_MARK, new byte[0]);
        c.check("black, drawn and marked is dark", st.isGuestDark());
        st.handleMsg(SpiceProto.MSG_DISPLAY_DRAW_FILL, fill(0x00010000));
        c.check("any visible pixel is not dark", !st.isGuestDark());
        byte[] off = new byte[4 + 28];
        SpiceProto.putU16LE(off, 0, 1);
        SpiceProto.putU16LE(off, 2, 1);
        st.handleMsg(SpiceProto.MSG_DISPLAY_MONITORS_CONFIG, off);
        c.check("head turned off is dark", st.isGuestDark());
        DisplayState video = new DisplayState();
        video.handleMsg(SpiceProto.MSG_DISPLAY_SURFACE_CREATE, sc);
        video.recordStreamFrameDrawn(SpiceProto.VIDEO_CODEC_MJPEG);
        c.check("video over a black surface is not dark", !video.isGuestDark());
    }

    /** spice-server opens up to 50 streams at once; 64 is the protocol maximum. */
    private static void streamLimit(DisplayCodecTests.Checker c) throws Exception {
        DisplayState st = new DisplayState();
        int accepted = 0;
        try {
            for (int id = 0; id < 65; id++) {
                st.handleMsg(SpiceProto.MSG_DISPLAY_STREAM_CREATE, streamCreate(id));
                accepted++;
            }
        } catch (org.retespice.core.codec.CodecException full) {
            // expected for the 65th
        }
        c.checkEq("64 live streams accepted, 65th refused", 64, accepted);
        byte[] destroy = new byte[4];
        SpiceProto.putU32LE(destroy, 0, 63);
        st.handleMsg(SpiceProto.MSG_DISPLAY_STREAM_DESTROY, destroy);
        boolean reused = true;
        try { st.handleMsg(SpiceProto.MSG_DISPLAY_STREAM_CREATE, streamCreate(64)); }
        catch (org.retespice.core.codec.CodecException full) { reused = false; }
        c.check("destroyed stream frees its slot", reused);
    }

    static void run(DisplayCodecTests.Checker c) throws Exception {
        streamLimit(c);
        darkGuest(c);
        streamReport(c);
        c.check("null clip draws", DisplayState.visibleClip(null));
        c.check("empty clip hidden", !DisplayState.visibleClip(new Rect[0]));
        c.check("one clip draws", DisplayState.visibleClip(new Rect[] { new Rect(0,0,1,1) }));
        byte[] fill = new byte[41];
        fill[21] = SpiceProto.BRUSH_SOLID;
        c.check("simple fill has no source", !DisplayState.mayReadSurface(SpiceProto.MSG_DISPLAY_DRAW_FILL, fill));
        fill[37] = 1;
        c.check("mask can read an overlay", DisplayState.mayReadSurface(SpiceProto.MSG_DISPLAY_DRAW_FILL, fill));
        c.check("copy can read another surface", DisplayState.mayReadSurface(SpiceProto.MSG_DISPLAY_DRAW_COPY, fill));
        VideoTimings stats = new VideoTimings();
        for (int i = 1; i <= 100; i++) {
            stats.posted(i, i * 1000000L);
            stats.posted(i, i * 2000000L);
        }
        c.check("count unique posts and latency", stats.summary().contains("posted=100")
                && stats.summary().contains("50/95/99 ms"));
        VideoMemory memory = new VideoMemory(100);
        c.check("reserve back bitmap", memory.reserve(60));
        c.check("reject peak before replacement", !memory.reserve(50));
        c.check("failed reservation leaves capacity", memory.reserve(40));
        memory.release(60);
        memory.release(40);
        c.check("all owners released", memory.used() == 0);
        c.check("oversized request", !memory.reserve(Long.MAX_VALUE));
        final VideoQueue q = new VideoQueue(8);
        StreamJob a = new StreamJob();
        a.id = 1;
        a.dest = new Rect(0,0,2,2);
        StreamJob b = new StreamJob();
        b.id = 2;
        b.dest = new Rect(0,2,2,4);
        q.put(a, new byte[2]);
        q.put(b, new byte[3]);
        q.put(a, new byte[4]);
        c.checkEq("replace same stream only", 1L, q.dropped());
        c.checkEq("pending byte budget", 7L, q.bytes());
        c.checkEq("earlier other stream survives", 2, q.take().job.id);
        q.done();
        c.checkEq("newest frame retained", 4, q.take().body.length);
        c.check("active counted until done", q.bytes() == 4);
        q.done();
        q.awaitIdle();
        c.checkEq("no retained bytes", 0L, q.bytes());
        Rect[] beside = { new Rect(4,0,8,4) }, over = { new Rect(4,0,8,4), new Rect(1,1,3,3) };
        c.check("T089 empty queue touches nothing", !q.touches(0, over));
        q.put(a, new byte[2]);
        q.put(b, new byte[2]);
        c.check("T089 waiting frame", q.touches(0, over) && !q.touches(0, beside));
        c.check("T089 other surface", !q.touches(1, over));
        c.check("T089 edges do not touch", !q.touches(0, new Rect[] { new Rect(2,0,4,4), new Rect(0,4,2,6) }));
        q.take();
        c.check("T089 frame being decoded", q.touches(0, new Rect[] { new Rect(0,0,1,1) }));
        q.done();
        c.check("T089 finished frame", !q.touches(0, new Rect[] { new Rect(0,0,1,1) })
                && q.touches(0, new Rect[] { new Rect(0,3,1,4) }));
        q.take();
        q.done();
        boolean refused = false;
        try { q.put(a, new byte[9]); } catch (java.io.IOException expected) { refused = true; }
        c.check("oversized body rejected", refused && q.bytes() == 0);
        q.put(a, new byte[8]);
        q.take();
        Thread waiter = new Thread(new Runnable() {
            public void run() {
                try { q.awaitIdle(); } catch (java.io.IOException expected) {}
            }
        });
        waiter.setDaemon(true);
        waiter.start();
        q.close();
        waiter.join(1000);
        c.check("close wakes barrier", !waiter.isAlive());
        c.check("shutdown retains active", q.bytes() == 8);
        q.done();
        c.check("closed worker exits", q.take() == null && q.bytes() == 0);
        VideoNegotiator.Health health = new VideoNegotiator.Health();
        health.record(DisplayState.VIDEO_OK);
        health.record(DisplayState.VIDEO_ERR);
        health.record(DisplayState.VIDEO_AGAIN);
        health.record(DisplayState.VIDEO_ERR);
        c.check("transient wait is not a failure", health.errors() == 2);
        health.record(DisplayState.VIDEO_ERR);
        c.check("post-success failure detected", health.errors() == 3);
        health.record(DisplayState.VIDEO_OK);
        c.check("recovery clears streak", health.errors() == 0);
    }
}
