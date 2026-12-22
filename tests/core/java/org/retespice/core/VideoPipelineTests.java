/* SPDX-License-Identifier: MIT */
package org.retespice.core;

import org.retespice.core.display.DisplayState;
import org.retespice.core.proto.SpiceProto;
import org.retespice.core.display.DisplayState.Rect;
import org.retespice.core.display.DisplayState.StreamJob;
import org.retespice.core.video.VideoQueue;
import org.retespice.core.video.VideoTimings;
import org.retespice.core.video.VideoMemory;
import org.retespice.core.video.VideoNegotiator;

final class VideoPipelineTests {
    static void run(DisplayCodecTests.Checker c) throws Exception {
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
