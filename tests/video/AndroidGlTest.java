/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.PixelFormat;
import android.graphics.SurfaceTexture;
import android.media.Image;
import android.media.ImageReader;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Surface;
import android.view.SurfaceHolder;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;

import org.retespice.core.ViewportMath;
import org.retespice.core.config.GlobalSettings;
import org.retespice.core.config.Profile;
import org.retespice.core.cursor.CursorState;
import org.retespice.core.diag.LogRing;
import org.retespice.core.display.DisplayBudget;
import org.retespice.core.display.DisplayState;
import org.retespice.core.proto.SpiceProto;
import org.retespice.core.video.VideoQueue;

/** The same frames drawn by OpenGL and by the Canvas, compared pixel by pixel: T090. No app, no server. */
public final class AndroidGlTest {

    private static final int GUEST_W = 301, GUEST_H = 203;
    private static final int[][] SCREENS = { { 640, 480 }, { 360, 500 } };

    private static Context context;
    private static int compared;

    private static void check(boolean pass, String label) {
        if (!pass) throw new AssertionError(label);
    }

    public static void main(String[] args) {
        try {
            Looper.prepareMainLooper();
            Object thread = Class.forName("android.app.ActivityThread").getMethod("systemMain").invoke(null);
            context = (Context) thread.getClass().getMethod("getSystemContext").invoke(thread);
            if (args.length > 0 && "--benchmark".equals(args[0])) {
                benchmark(true);
                benchmark(false);
            } else {
                surfaceTurns();
                sizesChange();
                samePicture();
                surfaceComesAndGoes();
                fallsBackToCanvas();
            }
            System.out.println("AndroidGlTest PASS (" + compared + " pictures compared)");
            System.exit(0);
        } catch (Throwable e) {
            e.printStackTrace();
            System.exit(1);
        }
    }

    /** A surface whose frames can be read, behind a SurfaceHolder. */
    private static class Screen implements InvocationHandler {
        int w, h;
        final ImageReader reader;
        final SurfaceHolder holder;
        volatile boolean broken;
        private Bitmap soft;

        Screen(int w, int h) {
            this.w = w;
            this.h = h;
            reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3);
            holder = (SurfaceHolder) Proxy.newProxyInstance(AndroidGlTest.class.getClassLoader(),
                    new Class<?>[] { SurfaceHolder.class }, this);
        }

        @Override public Object invoke(Object proxy, Method m, Object[] args) throws Throwable {
            String n = m.getName();
            if (n.equals("getSurface")) {
                if (broken) throw new IllegalStateException("no OpenGL here");
                return reader.getSurface();
            }
            if (n.equals("lockHardwareCanvas")) {
                return Surface.class.getMethod("lockHardwareCanvas").invoke(reader.getSurface());
            }
            if (n.equals("lockCanvas")) { // a surface of ImageReader does not take the software canvas everywhere
                soft = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                return new Canvas(soft);
            }
            if (n.equals("unlockCanvasAndPost") && soft == null) reader.getSurface().unlockCanvasAndPost((Canvas) args[0]);
            return null;
        }

        private Image next() throws Exception {
            for (long end = SystemClock.uptimeMillis() + 15000L; ; Thread.sleep(2)) {
                Image image = reader.acquireLatestImage();
                if (image != null) return image;
                check(SystemClock.uptimeMillis() < end, "a frame arrives");
            }
        }

        /** Waits until the frame is complete, without reading it. */
        void skip() throws Exception {
            if (soft == null) next().close();
            soft = null;
        }

        int[] pixels() throws Exception {
            int[] out = new int[w * h];
            if (soft != null) {
                soft.getPixels(out, 0, w, 0, 0, w, h);
                soft = null;
                return out;
            }
            Image image = next();
            Image.Plane plane = image.getPlanes()[0];
            ByteBuffer b = plane.getBuffer();
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int at = y * plane.getRowStride() + 4 * x;
                    out[y * w + x] = 0xff000000 | (b.get(at) & 0xff) << 16 | (b.get(at + 1) & 0xff) << 8 | (b.get(at + 2) & 0xff);
                }
            }
            image.close();
            return out;
        }
    }

    /**
     * Changes its size and stays the same surface, as that of a SurfaceView does when the display turns.
     * Its frames are read with an OpenGL context of the calling thread, so only the Canvas can draw on it.
     */
    private static final class TurningScreen extends Screen {
        private static final int ROOM = 640;
        private final EGLDisplay display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        private final EGLContext context;
        private final EGLSurface target;
        private final SurfaceTexture texture;
        private final Surface surface;
        private final int program;
        private final float[] matrix = new float[16];
        private long last;

        TurningScreen(int w, int h) {
            super(w, h);
            EGL14.eglInitialize(display, new int[1], 0, new int[1], 0);
            EGLConfig[] found = new EGLConfig[1];
            EGL14.eglChooseConfig(display, new int[] { EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_NONE }, 0, found, 0, 1, new int[1], 0);
            context = EGL14.eglCreateContext(display, found[0], EGL14.EGL_NO_CONTEXT,
                    new int[] { EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE }, 0);
            target = EGL14.eglCreatePbufferSurface(display, found[0],
                    new int[] { EGL14.EGL_WIDTH, ROOM, EGL14.EGL_HEIGHT, ROOM, EGL14.EGL_NONE }, 0);
            check(EGL14.eglMakeCurrent(display, target, target, context), "a context to read with");
            int[] name = new int[1];
            GLES20.glGenTextures(1, name, 0);
            texture = new SurfaceTexture(name[0]);
            texture.setDefaultBufferSize(w, h);
            surface = new Surface(texture);
            program = GLES20.glCreateProgram();
            shader(GLES20.GL_VERTEX_SHADER, "attribute vec4 p; uniform mat4 m; varying vec2 t;"
                    + "void main() { gl_Position = vec4(p.xy * 2.0 - 1.0, 0.0, 1.0); t = (m * vec4(p.xy, 0.0, 1.0)).xy; }");
            shader(GLES20.GL_FRAGMENT_SHADER, "#extension GL_OES_EGL_image_external : require\n"
                    + "precision highp float; varying vec2 t; uniform samplerExternalOES s;"
                    + "void main() { gl_FragColor = texture2D(s, t); }");
            GLES20.glLinkProgram(program);
            GLES20.glUseProgram(program);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST);
            java.nio.FloatBuffer corners = ByteBuffer.allocateDirect(32).order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer();
            corners.put(new float[] { 0, 0, 1, 0, 0, 1, 1, 1 }).position(0);
            int at = GLES20.glGetAttribLocation(program, "p");
            GLES20.glEnableVertexAttribArray(at);
            GLES20.glVertexAttribPointer(at, 2, GLES20.GL_FLOAT, false, 0, corners);
        }

        private void shader(int type, String source) {
            int shader = GLES20.glCreateShader(type);
            GLES20.glShaderSource(shader, source);
            GLES20.glCompileShader(shader);
            GLES20.glAttachShader(program, shader);
        }

        void turn() {
            int old = w;
            w = h;
            h = old;
            texture.setDefaultBufferSize(w, h);
        }

        @Override public Object invoke(Object proxy, Method m, Object[] args) throws Throwable {
            String n = m.getName();
            if (n.equals("getSurface")) return surface;
            if (n.equals("lockHardwareCanvas")) return Surface.class.getMethod("lockHardwareCanvas").invoke(surface);
            if (n.equals("lockCanvas")) return surface.lockCanvas(null);
            if (n.equals("unlockCanvasAndPost")) surface.unlockCanvasAndPost((Canvas) args[0]);
            return null;
        }

        /** What stays on the display when nothing is drawn any more. */
        @Override int[] pixels() throws Exception {
            boolean any = false;
            for (long quiet = SystemClock.uptimeMillis() + 300L, end = quiet + 15000L; ; Thread.sleep(5)) {
                texture.updateTexImage();
                long now = SystemClock.uptimeMillis();
                if (texture.getTimestamp() != last) {
                    last = texture.getTimestamp();
                    any = true;
                    quiet = now + 300L;
                }
                if (any && now > quiet) break;
                check(now < end, "a frame arrives");
            }
            texture.getTransformMatrix(matrix);
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "m"), 1, false, matrix, 0);
            GLES20.glViewport(0, 0, w, h);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            ByteBuffer b = ByteBuffer.allocateDirect(4 * w * h);
            GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, b);
            check(GLES20.glGetError() == GLES20.GL_NO_ERROR, "the frame is read");
            int[] out = new int[w * h];
            for (int i = 0; i < out.length; i++) {
                int at = 4 * ((h - 1 - i / w) * w + i % w);
                out[i] = 0xff000000 | (b.get(at) & 0xff) << 16 | (b.get(at + 1) & 0xff) << 8 | (b.get(at + 2) & 0xff);
            }
            return out;
        }

        void close() {
            surface.release();
            texture.release();
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            EGL14.eglDestroySurface(display, target);
            EGL14.eglDestroyContext(display, context);
        }
    }

    private static final class Viewer {
        final SpiceSession session;
        final ViewerRenderer renderer;
        final Method render;
        Screen screen;

        Viewer(Screen screen, boolean gl) throws Exception {
            this.screen = screen;
            GlobalSettings st = new GlobalSettings();
            st.renderer = gl ? "auto" : "canvas";
            session = new SpiceSession(new Profile(), st, new LogRing(64), DisplayBudget.forHeapMb(256),
                    null, null, null, null, null, null, null, null, null, null, null, 0, null);
            surface(GUEST_W, GUEST_H);
            ViewerTouchController touch = new ViewerTouchController((ViewerTouchController.Host) Proxy.newProxyInstance(
                    AndroidGlTest.class.getClassLoader(), new Class<?>[] { ViewerTouchController.Host.class },
                    new InvocationHandler() {
                        @Override public Object invoke(Object proxy, Method m, Object[] args) { return null; }
                    }));
            SurfaceHolder holder = (SurfaceHolder) Proxy.newProxyInstance(AndroidGlTest.class.getClassLoader(),
                    new Class<?>[] { SurfaceHolder.class }, new InvocationHandler() {
                        @Override public Object invoke(Object proxy, Method m, Object[] args) throws Throwable {
                            return Viewer.this.screen.invoke(proxy, m, args);
                        }
                    });
            renderer = new ViewerRenderer(context, session, holder, touch, new Handler(), new ViewerRenderer.Host() {
                @Override public void onPicture(DisplayState.HeadState head, boolean blank, boolean placeHud) {}
                @Override public void onRetry() {}
            });
            render = ViewerRenderer.class.getDeclaredMethod("renderFrame", boolean.class);
            render.setAccessible(true);
            renderer.surfaceCreated();
        }

        void surface(int w, int h) throws Exception {
            byte[] create = new byte[20];
            SpiceProto.putU32LE(create, 4, w);
            SpiceProto.putU32LE(create, 8, h);
            SpiceProto.putU32LE(create, 12, SpiceProto.SURFACE_FMT_32_xRGB);
            SpiceProto.putU32LE(create, 16, SpiceProto.SURFACE_FLAG_PRIMARY);
            session.display.handleMsg(SpiceProto.MSG_DISPLAY_SURFACE_CREATE, create);
            synchronized (session.display.lock) {
                int[] p = session.display.primarySurface().pixels;
                java.util.Random random = new java.util.Random(7);
                for (int i = 0; i < p.length; i++) {
                    int x = i % w, y = i / w;
                    // Left half smooth, right half single coloured pixels.
                    p[i] = 0xff000000 | (x < w / 2 ? (x * 255 / w) << 16 | (y * 255 / h) << 8 | 0x40 : random.nextInt());
                }
            }
        }

        void fill(int x, int y, int w, int h, int color) throws Exception {
            byte[] m = new byte[41];
            SpiceProto.putU32LE(m, 4, y);
            SpiceProto.putU32LE(m, 8, x);
            SpiceProto.putU32LE(m, 12, y + h);
            SpiceProto.putU32LE(m, 16, x + w);
            m[21] = SpiceProto.BRUSH_SOLID;
            SpiceProto.putI32LE(m, 22, color);
            SpiceProto.putU16LE(m, 26, SpiceProto.ROPD_OP_PUT);
            session.display.handleMsg(SpiceProto.MSG_DISPLAY_DRAW_FILL, m);
        }

        void pointer(int x, int y) throws Exception {
            Constructor<?> c = CursorState.CursorImage.class.getDeclaredConstructor(
                    long.class, int.class, int.class, int.class, int.class, int[].class);
            c.setAccessible(true);
            int[] p = new int[16 * 16];
            for (int i = 0; i < p.length; i++) p[i] = (i % 16) * 17 << 24 | (i * 0x030507 & 0xffffff);
            synchronized (session.cursor.lock) {
                session.cursor.current = (CursorState.CursorImage) c.newInstance(1L, 16, 16, 3, 2, p);
                session.cursor.hasImage = session.cursor.visible = true;
                session.cursor.generation++;
                session.cursor.x = x;
                session.cursor.y = y;
            }
        }

        void view(String mode, float zoom, float panX, float panY, boolean preview, boolean touchpad, boolean cross) {
            renderer.setView(new ViewerRenderer.View(0, new ViewportMath.Insets(preview ? 20 : 0, preview ? 10 : 0,
                    preview ? 30 : 0, 0), zoom, panX, panY, 0, preview, mode, touchpad, cross, true), false);
        }

        int[] draw(boolean full, String path) throws Exception {
            render.invoke(renderer, full);
            check(path.equals(session.renderPath), "drawn by " + path + ", not " + session.renderPath + ": " + log());
            return screen.pixels();
        }

        String log() { return session.logRing.snapshotText(); }

        void close() throws Exception {
            Method drop = ViewerRenderer.class.getDeclaredMethod("dropPainter");
            drop.setAccessible(true);
            drop.invoke(renderer);
            session.close();
            for (int i = 0; i < 300 && session.video.memory.used() != 0; i++) Thread.sleep(10);
            check(session.video.memory.used() == 0, "all room is given back");
            screen.reader.close();
        }
    }

    private static String canvasPath() { return android.os.Build.VERSION.SDK_INT >= 26 ? "HW" : "SW"; }

    /** Filters may round differently: a few steps of 255 where pixels are mixed (the software
     * Canvas only knows 16 steps between two pixels), nothing where they are not. A part of the picture
     * may differ along one edge: what lies beside it is mixed in or not. */
    private static void same(String label, int[] gl, int[] canvas, boolean exact) {
        int worst = 0, at = 0, limit = exact ? 1 : canvasPath().equals("SW") ? 32 : 6;
        long off = 0, sum = 0; // transparency may round by one step
        for (int i = 0; i < gl.length; i++) {
            int d = 0;
            for (int s = 0; s < 24; s += 8) {
                int one = Math.abs((gl[i] >> s & 0xff) - (canvas[i] >> s & 0xff));
                sum += one;
                d = Math.max(d, one);
            }
            if (d > worst) { worst = d; at = i; }
            if (d > limit) off++;
        }
        compared++;
        String text = label + ": worst " + worst + " at " + at + ", " + off + " of " + gl.length + " differ, mean "
                + sum / (3.0 * gl.length);
        System.out.println(text);
        if (off > (exact ? 0 : gl.length / 500)) {
            save("gl", gl);
            save("canvas", canvas);
            throw new AssertionError(text);
        }
    }

    /** For a look at a failure: adb pull /data/local/tmp/retespice-gl.png */
    private static void save(String name, int[] pixels) {
        for (int[] s : SCREENS) {
            if (s[0] * s[1] != pixels.length) continue;
            try {
                java.io.OutputStream out = new java.io.FileOutputStream("/data/local/tmp/retespice-" + name + ".png");
                Bitmap.createBitmap(pixels, s[0], s[1], Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, out);
                out.close();
            } catch (java.io.IOException ex) {
                System.out.println("not saved: " + ex);
            }
        }
    }

    private static void samePicture() throws Exception {
        String[] modes = { "fit", "1:1", "stretch", "integer" };
        for (int[] size : SCREENS) {
            Viewer gl = new Viewer(new Screen(size[0], size[1]), true);
            Viewer canvas = new Viewer(new Screen(size[0], size[1]), false);
            Viewer[] both = { gl, canvas };
            for (String mode : modes) {
                boolean exact = mode.equals("1:1") || mode.equals("integer");
                String at = size[0] + "x" + size[1] + " " + mode;
                for (Viewer v : both) {
                    v.session.cursor.visible = false;
                    v.view(mode, 1f, 0f, 0f, false, false, false);
                }
                same(at, gl.draw(true, "GL"), canvas.draw(true, canvasPath()), exact);
                for (Viewer v : both) {
                    v.fill(10, 20, 30, 7, 0x00ff8000);
                    v.fill(200, 150, 101, 53, 0x000080ff);
                    v.pointer(120, 90);
                }
                same(at + ", parts and pointer", gl.draw(false, "GL"), canvas.draw(false, canvasPath()), exact);
                for (Viewer v : both) v.view(mode, 2.5f, -40f, 25f, true, false, true);
                same(at + ", zoom, margins, cross", gl.draw(false, "GL"), canvas.draw(false, canvasPath()), false);
            }
            for (Viewer v : both) v.view("fit", 1f, 0f, 0f, false, true, false);
            videos(size[0] + "x" + size[1], gl, canvas);
            for (Viewer v : both) {
                v.surface(120, 90);
                v.view("integer", 1f, 0f, 0f, false, false, false);
                v.session.cursor.visible = false;
            }
            same("a smaller guest screen", gl.draw(false, "GL"), canvas.draw(false, canvasPath()), false); // the video is still there
            gl.close();
            canvas.close();
        }
    }

    /** The display turns and nothing else happens: the one picture drawn after that has to be complete. */
    private static void surfaceTurns() throws Exception {
        if (android.os.Build.VERSION.SDK_INT < 26) return; // no hardware Canvas
        int[][] right = new int[2][];
        for (int i = 0; i < 2; i++) {
            Viewer v = new Viewer(new Screen(i == 0 ? 360 : 500, i == 0 ? 500 : 360), false);
            v.view("stretch", 1f, 0f, 0f, false, false, false);
            right[i] = v.draw(true, "HW");
            v.close();
        }
        TurningScreen screen = new TurningScreen(360, 500);
        Viewer v = new Viewer(screen, false);
        v.view("stretch", 1f, 0f, 0f, false, false, false);
        int wrong = 0;
        for (int i = 0; i < 8; i++) {
            if (i > 0) {
                screen.turn();
                v.renderer.surfaceChanged();
            }
            int[] now = v.draw(true, "HW");
            int off = 0;
            for (int p = 0; p < now.length; p++) if (now[p] != right[i % 2][p]) off++;
            System.out.println("turn " + i + ": " + off + " of " + now.length + " pixels differ");
            if (off > now.length / 50) wrong++; // the reader takes a neighbouring pixel in a few places
            compared++;
        }
        v.close();
        screen.close();
        check(wrong == 0, wrong + " of 8 pictures are wrong after a turn");
    }

    /** The guest changes its resolution again and again; every first picture after that has to be complete. */
    private static void sizesChange() throws Exception {
        Viewer gl = new Viewer(new Screen(360, 500), true);
        Viewer canvas = new Viewer(new Screen(360, 500), false);
        for (int i = 0; i < 12; i++) {
            for (Viewer v : new Viewer[] { gl, canvas }) {
                v.surface(100 + 40 * (i % 3), 90 + i);
                v.view("integer", 1f, 0f, 0f, false, false, false);
            }
            same("size " + i, gl.draw(false, "GL"), canvas.draw(false, canvasPath()), true);
        }
        gl.close();
        canvas.close();
    }

    private static void videos(String at, Viewer gl, Viewer canvas) throws Exception {
        Method start = VideoPipeline.class.getDeclaredMethod("startThread", boolean.class);
        start.setAccessible(true);
        Field queue = VideoPipeline.class.getDeclaredField("queue");
        queue.setAccessible(true);
        for (Viewer v : new Viewer[] { gl, canvas }) start.invoke(v.session.video, true);
        int[][] sizes = { { 160, 96 }, { 96, 128 }, { 160, 96 } };
        for (int i = 0; i < 2 * sizes.length; i++) {
            int w = sizes[i % 3][0], h = sizes[i % 3][1];
            byte[] jpeg = jpeg(w, h, i);
            DisplayState.StreamJob job = new DisplayState.StreamJob();
            job.dest = new DisplayState.Rect(30, 40, 30 + h, 40 + w);
            job.codecType = SpiceProto.VIDEO_CODEC_MJPEG;
            job.useJpeg = true;
            job.flags = i % 2 == 0 ? SpiceProto.STREAM_FLAG_TOP_DOWN : 0;
            job.w = job.areaW = w;
            job.h = job.areaH = h;
            job.dataLen = jpeg.length;
            for (Viewer v : new Viewer[] { gl, canvas }) {
                VideoQueue q = (VideoQueue) queue.get(v.session.video);
                q.put(job, jpeg);
                q.awaitIdle();
                v.view(i < 3 ? "fit" : "1:1", 1f, 0f, 0f, false, false, false);
                if (i == 4) {
                    Method cut = VideoPipeline.class.getDeclaredMethod("cutOverlay", DisplayState.Rect[].class);
                    cut.setAccessible(true);
                    cut.invoke(v.session.video, (Object) new DisplayState.Rect[] {
                        new DisplayState.Rect(30, 40, 60, 90), new DisplayState.Rect(70, 50, 100, 136) });
                }
            }
            same(at + " video " + i, gl.draw(false, "GL"), canvas.draw(false, canvasPath()), i >= 3);
        }
    }

    private static byte[] jpeg(int w, int h, int seed) {
        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) b.setPixel(x, y, 0xff000000 | x * 255 / w << 16 | y * 255 / h << 8 | seed * 40);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        b.compress(Bitmap.CompressFormat.JPEG, 90, out);
        return out.toByteArray();
    }

    /** The surface ends and another one of a different size comes, with the real thread. */
    private static void surfaceComesAndGoes() throws Exception {
        Viewer v = new Viewer(new Screen(320, 240), true);
        v.view("fit", 1f, 0f, 0f, false, false, false);
        v.renderer.start();
        int[] before = null;
        for (int i = 0; i < 6; i++) {
            v.renderer.request();
            int[] now = v.screen.pixels();
            if (i % 2 == 0) {
                if (before != null) check(java.util.Arrays.equals(before, now), "the picture is there again");
                before = now;
            }
            long begin = SystemClock.uptimeMillis();
            v.renderer.setSurfaceReady(false);
            check(SystemClock.uptimeMillis() - begin < 700L, "the surface is let go at once");
            v.screen.reader.close(); // using it now would be an error in the log
            v.screen = i % 2 == 0 ? new Screen(500, 200) : new Screen(320, 240);
            v.renderer.surfaceCreated();
        }
        v.renderer.request();
        v.screen.pixels();
        v.renderer.stop();
        for (int i = 0; i < 100 && v.session.video.memory.used() != 0; i++) Thread.sleep(10);
        check(v.session.video.memory.used() == 0, "all room is given back");
        check(v.log().indexOf("failed") < 0, "no failure: " + v.log());
        v.session.close();
        System.out.println("surface comes and goes ok");
    }

    private static void fallsBackToCanvas() throws Exception {
        Viewer v = new Viewer(new Screen(320, 240), true);
        v.view("fit", 1f, 0f, 0f, false, false, false);
        int[] gl = v.draw(true, "GL");
        v.screen.broken = true;
        v.renderer.surfaceCreated(); // forces a new EGL surface
        for (int i = 0; i < 3; i++) v.render.invoke(v.renderer, false);
        same("Canvas after OpenGL failed", v.draw(false, canvasPath()), gl, false);
        check(v.log().indexOf("using Canvas") >= 0, "the log tells: " + v.log());
        v.close();
    }

    /** A guest of 1920x1080: a small change, a video frame beside an unchanged picture, and both. */
    private static void benchmark(boolean gl) throws Exception {
        Viewer v = new Viewer(new Screen(1920, 1080), gl);
        v.surface(1920, 1080);
        v.view("1:1", 1f, 0f, 0f, false, false, false);
        String path = gl ? "GL" : canvasPath();
        v.render.invoke(v.renderer, true);
        v.screen.skip();
        long[] us = new long[25];
        for (int i = -5; i < us.length; i++) {
            v.fill(100 + i, 200, 60, 20, i * 0x10305);
            long begin = System.nanoTime();
            v.render.invoke(v.renderer, false);
            v.screen.skip(); // until the GPU is done
            if (i >= 0) us[i] = (System.nanoTime() - begin) / 1000L;
        }
        java.util.Arrays.sort(us);
        System.out.println(path + " small change, 1920x1080: p50 " + us[12] + " us, p95 " + us[23] + " us");
        v.close();
    }
}
