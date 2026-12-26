/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.Looper;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.IOException;
import org.retespice.core.proto.SpiceChannel;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import org.retespice.core.ViewportMath;
import org.retespice.core.config.Profile;
import org.retespice.core.config.GlobalSettings;
import org.retespice.core.diag.LogRing;
import org.retespice.core.display.DisplayBudget;
import org.retespice.core.display.DisplayState;
import org.retespice.core.proto.SpiceProto;
import org.retespice.core.video.VideoMemory;
import org.retespice.core.video.VideoQueue;

/** Run in an isolated emulator process without installing an app or opening a network session. */
public final class AndroidVideoTest {
    private static void check(boolean pass, String label) {
        if (!pass) throw new AssertionError(label);
    }

    public static void main(String[] args) throws Exception {
        try { run(args.length > 0 && "--benchmark".equals(args[0])); } catch (Throwable e) { e.printStackTrace(); System.exit(1); }
    }

    private static void run(boolean benchmark) throws Exception {
        Looper.prepareMainLooper();
        Bitmap input = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888);
        input.eraseColor(0xffff0000);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        input.compress(Bitmap.CompressFormat.JPEG, 95, bytes);
        byte[] jpeg = bytes.toByteArray();
        Bitmap decoded = JpegModern.decodeToBitmap(jpeg, 0, jpeg.length, 32, 32, null, false);
        check(decoded != null, "valid JPEG");
        check(decoded == JpegModern.decodeToBitmap(jpeg, 0, jpeg.length, 32, 32, decoded, false),
                "reuse");
        SpiceSession unused = session(8, null);
        ViewerRenderer viewer = new ViewerRenderer(null, unused, null, null, null, null);
        Method draw = ViewerRenderer.class.getDeclaredMethod("drawStreamOverlay", ScreenPainter.class,
                ViewportMath.ViewerLayout.class, VideoPipeline.Overlay.class, int.class, int.class);
        draw.setAccessible(true);
        ViewportMath.RectI r = new ViewportMath.RectI(0, 0, 32, 32);
        ViewportMath.ViewerLayout layout = new ViewportMath.ViewerLayout(r, r, 0, 0, false);
        DisplayState.StreamJob job = new DisplayState.StreamJob();
        job.dest = new DisplayState.Rect(0,0,32,32);
        job.codecType = SpiceProto.VIDEO_CODEC_MJPEG;
        job.useJpeg = true;
        job.w = job.h = job.areaW = job.areaH = 32;
        job.dataLen = jpeg.length;
        VideoPipeline.Overlay plain = new VideoPipeline.Overlay(decoded, 1, job);
        VideoPipeline.Overlay snap = new VideoPipeline.Overlay(plain, new DisplayState.Rect[0]);
        input.eraseColor(0xff000000);
        Canvas canvas = new Canvas(input);
        CanvasPainter painter = new CanvasPainter(null, false);
        Field target = CanvasPainter.class.getDeclaredField("canvas");
        target.setAccessible(true);
        target.set(painter, canvas);
        draw.invoke(viewer, painter, layout, snap, 0, 0);
        check(input.getPixel(0,0) == 0xff000000, "empty clip hidden");
        snap = new VideoPipeline.Overlay(plain, new DisplayState.Rect[] { new DisplayState.Rect(0,0,8,8) });
        draw.invoke(viewer, painter, layout, snap, 0, 0);
        check(input.getPixel(0,0) != 0xff000000 && input.getPixel(20,20) == 0xff000000, "partial clip");
        draw.invoke(viewer, painter, layout, plain, 0, 0);
        check(input.getPixel(20,20) != 0xff000000, "unclipped");
        check(JpegModern.decodeToBitmap(jpeg, 0, jpeg.length, 1, 1, null, false) == null,
                "reject oversized JPEG before scaling");
        check(!JpegModern.decode(JpegModern.createContext(), jpeg, 0, jpeg.length, 1, 1, new int[1]),
                "CPU JPEG bounds");
        Method start = VideoPipeline.class.getDeclaredMethod("startThread", boolean.class);
        start.setAccessible(true);
        unused.close();
        checkPostFailure(canvas);
        checkDisplayOrder(start, jpeg);
        Field queue = VideoPipeline.class.getDeclaredField("queue");
        queue.setAccessible(true);
        for (int i = 0; i < 100; i++) {
            SpiceSession session = session(8, null);
            VideoQueue q = (VideoQueue) queue.get(session.video);
            Thread worker = (Thread) start.invoke(session.video, true);
            for (int j = 0; j < 30; j++) q.put(job, jpeg);
            q.awaitIdle();
            VideoPipeline.Overlay shown = session.video.acquireOverlay();
            check(shown != null, "published frame");
            Bitmap held = shown.bitmap;
            q.put(job, jpeg);
            session.close();
            session.close();
            worker.join(3000);
            check(!worker.isAlive() && q.bytes() == 0 && !held.isRecycled(), "shutdown with active reader");
            session.video.releaseOverlay();
            check(held.isRecycled(), "last reader releases");
            check(session.video.memory.used() == 0, "no retained overlay reservations");
        }
        checkLittleMemory(start, queue, job, jpeg);
        if (benchmark) {
            benchmark(1280, 720);
            benchmark(1920, 1080);
        }
        System.out.println("AndroidVideoTest PASS (100 sessions)");
    }

    /** Frames that do not fit are dropped, the session goes on: T088. Room for 0 to 3 frames. */
    private static void checkLittleMemory(Method start, Field queue, DisplayState.StreamJob job, byte[] jpeg)
            throws Exception {
        Field memory = VideoPipeline.class.getDeclaredField("memory");
        memory.setAccessible(true);
        for (int frames = 0; frames <= 3; frames++) {
            SpiceSession session = session(8, null);
            VideoMemory little = new VideoMemory(4096L * frames);
            memory.set(session.video, little);
            VideoQueue q = (VideoQueue) queue.get(session.video);
            Thread worker = (Thread) start.invoke(session.video, true);
            long last = -1L;
            int shown = 0;
            for (int j = 0; j < 30; j++) {
                q.put(job, jpeg);
                q.awaitIdle();
                VideoPipeline.Overlay o = session.video.acquireOverlay();
                if (o != null) {
                    if (o.sequence != last) shown++;
                    last = o.sequence;
                }
                session.video.releaseOverlay();
            }
            check(worker.isAlive() && session.disconnectReason() == null, "session goes on with room for " + frames);
            check(shown == (frames < 2 ? frames : 30), "room for " + frames + " frames shows " + shown + " of 30");
            session.close();
            worker.join(3000);
            check(!worker.isAlive() && little.used() == 0, "all room is given back, " + little.used());
        }
    }

    // A microbenchmark of two decode/upload paths, excluding network and display refresh.
    private static void benchmark(int w, int h) throws Exception {
        Bitmap back = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(back);
        android.graphics.Paint paint = new android.graphics.Paint();
        for (int row = 0; row < h; row += 16) {
            paint.setColor(0xff000000 | ((row * 7319) & 0xffffff));
            canvas.drawRect(0, row, w, row + 16, paint);
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        back.compress(Bitmap.CompressFormat.JPEG, 85, bytes);
        byte[] jpeg = bytes.toByteArray();
        Object ctx = JpegModern.createContext();
        Bitmap overlay = null;
        int[] pixels = new int[w * h];
        long[][] samples = new long[2][30];
        for (int i = -3; i < 30; i++) {
            for (int n = 0; n < 2; n++) {
                int path = (i + n) & 1;
                long begin = System.nanoTime();
                if (path == 0) {
                    check(JpegModern.decode(ctx, jpeg, 0, jpeg.length, w, h, pixels), "CPU benchmark");
                    back.setPixels(pixels, 0, w, 0, 0, w, h);
                } else {
                    overlay = JpegModern.decodeToBitmap(jpeg, 0, jpeg.length, w, h, overlay, false);
                    check(overlay != null, "overlay benchmark");
                }
                if (i >= 0) samples[path][i] = (System.nanoTime() - begin) / 1000L;
            }
        }
        // Compare the displayed ARGB values, independent of the bitmaps' alpha metadata.
        int[] other = new int[w * h];
        back.getPixels(pixels, 0, w, 0, 0, w, h);
        overlay.getPixels(other, 0, w, 0, 0, w, h);
        check(java.util.Arrays.equals(pixels, other), "benchmark ARGB pixel parity");
        System.out.println("ARGB matches, hasAlpha CPU=" + back.hasAlpha() + " overlay=" + overlay.hasAlpha());
        for (int path = 0; path < 2; path++) {
            java.util.Arrays.sort(samples[path]);
            System.out.println(w + "x" + h + (path == 0 ? " CPU" : " overlay")
                    + " p50/p95 us " + samples[path][14] + "/" + samples[path][28]);
        }
        overlay.recycle();
        back.recycle();
        JpegModern.destroy(ctx);
    }

    private static SpiceSession session(int log, SpiceChannel display) {
        return new SpiceSession(new Profile(), new GlobalSettings(), new LogRing(log), DisplayBudget.forHeapMb(128),
                null, display, null, null, null, null, null, null, null, null, null, 0, null);
    }

    private static Field field(String name) throws Exception {
        Field field = ViewerRenderer.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static void checkPostFailure(final Canvas canvas) throws Exception {
        final boolean[] fail = { true };
        Object holder = java.lang.reflect.Proxy.newProxyInstance(AndroidVideoTest.class.getClassLoader(),
                new Class<?>[] { android.view.SurfaceHolder.class }, new java.lang.reflect.InvocationHandler() {
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if (method.getName().equals("lockCanvas")) return canvas;
                        if (method.getName().equals("unlockCanvasAndPost") && fail[0])
                            throw new IllegalStateException("surface lost");
                        return null;
                    }
                });
        SpiceSession session = session(16, null);
        ViewerRenderer viewer = new ViewerRenderer(null, session, (android.view.SurfaceHolder) holder, null,
                new android.os.Handler(), null);
        viewer.surfaceCreated();
        field("allowGl").setBoolean(viewer, false);
        Method render = ViewerRenderer.class.getDeclaredMethod("renderFrame", boolean.class);
        render.setAccessible(true);
        render.invoke(viewer, true);
        check(field("fpsFrameCount").getInt(viewer) == 0
                && field("retries").getInt(viewer) == 1, "failed post excluded");
        fail[0] = false;
        render.invoke(viewer, true);
        check(field("fpsFrameCount").getInt(viewer) == 1
                && field("retries").getInt(viewer) == 0, "post recovery");
        session.close();
    }

    private static void send(OutputStream out, int type, byte[] body) throws IOException {
        byte[] header = new byte[SpiceProto.FULL_HEADER_SIZE];
        SpiceProto.putU16LE(header, 8, type);
        SpiceProto.putU32LE(header, 10, body.length);
        out.write(header);
        out.write(body);
        out.flush();
    }

    private static void checkDisplayOrder(Method start, byte[] jpeg) throws Exception {
        final PipedInputStream pipe = new PipedInputStream(65536);
        PipedOutputStream sender = new PipedOutputStream(pipe);
        SpiceChannel channel = new SpiceChannel(new SpiceChannel.SpiceTransport() {
            public InputStream in() { return pipe; }
            public OutputStream out() { return new ByteArrayOutputStream(); }
            public String tlsSummary() { return ""; }
            public void setReadTimeout(int ms) {}
            public void close() throws IOException { pipe.close(); }
        }, 0);
        SpiceSession session = session(16, channel);
        Thread worker = (Thread) start.invoke(session.video, true);
        Thread display = (Thread) start.invoke(session.video, false);
        try {
            byte[] surface = new byte[20];
            SpiceProto.putU32LE(surface, 4, 32);
            SpiceProto.putU32LE(surface, 8, 32);
            SpiceProto.putU32LE(surface, 12, SpiceProto.SURFACE_FMT_32_xRGB);
            SpiceProto.putU32LE(surface, 16, SpiceProto.SURFACE_FLAG_PRIMARY);
            send(sender, SpiceProto.MSG_DISPLAY_SURFACE_CREATE, surface);
            byte[] create = new byte[51];
            create[8] = SpiceProto.STREAM_FLAG_TOP_DOWN;
            create[9] = SpiceProto.VIDEO_CODEC_MJPEG;
            for (int off : new int[] {18,22,26,30,42,46}) SpiceProto.putU32LE(create, off, 32);
            byte[] data = new byte[12 + jpeg.length];
            SpiceProto.putU32LE(data, 8, jpeg.length);
            System.arraycopy(jpeg, 0, data, 12, jpeg.length);
            send(sender, SpiceProto.MSG_DISPLAY_STREAM_CREATE, create);
            send(sender, SpiceProto.MSG_DISPLAY_STREAM_DATA, data);
            byte[] fill = new byte[41];
            SpiceProto.putU32LE(fill, 12, 8);
            SpiceProto.putU32LE(fill, 16, 8);
            fill[21] = SpiceProto.BRUSH_SOLID;
            SpiceProto.putI32LE(fill, 22, 0xff00ff00);
            SpiceProto.putU16LE(fill, 26, SpiceProto.ROPD_OP_PUT);
            send(sender, SpiceProto.MSG_DISPLAY_DRAW_FILL, fill);
            byte[] clip = new byte[9];
            clip[4] = SpiceProto.CLIP_RECTS;
            send(sender, SpiceProto.MSG_DISPLAY_STREAM_CREATE, create);
            send(sender, SpiceProto.MSG_DISPLAY_STREAM_CLIP, clip);
            send(sender, SpiceProto.MSG_DISPLAY_STREAM_DATA, data);
            send(sender, SpiceProto.MSG_DISPLAY_STREAM_DESTROY, new byte[4]);
            send(sender, SpiceProto.MSG_DISPLAY_MARK, new byte[0]);
            long deadline = android.os.SystemClock.uptimeMillis() + 5000;
            while (true) {
                synchronized (session.display.lock) {
                    if (session.display.isMarked()) {
                        int[] pixels = session.display.primarySurface().pixels;
                        check(pixels[0] == 0xff00ff00, "DRAW survives stream reuse and empty clip");
                        check((pixels[31] & 0xff0000) > 0xf00000, "uncovered JPEG preserved");
                        check(session.display.stats.streamFrames == 2, "two generations committed");
                        break;
                    }
                }
                check(android.os.SystemClock.uptimeMillis() < deadline, "display barrier timeout");
                Thread.sleep(10);
            }
        } finally {
            session.close();
            sender.close();
            worker.join(3000);
            display.join(3000);
        }
        check(!display.isAlive() && !worker.isAlive() && session.video.memory.used() == 0, "display cleanup");
    }
}
