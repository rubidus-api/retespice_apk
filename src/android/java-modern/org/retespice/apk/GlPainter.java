/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.annotation.TargetApi;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.graphics.RectF;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.view.Surface;
import android.view.SurfaceHolder;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;

/**
 * Draws with OpenGL ES 2 straight on the surface. The guest picture is a texture, and a change sends
 * only its own pixels; a hardware Canvas sends the whole picture again. putPixels() only collects the
 * pixels, because the caller holds the lock of the display then; begin() sends them.
 *
 * Failures of EGL and GL throw IllegalStateException; the caller then releases this painter.
 */
@TargetApi(21)
final class GlPainter implements ScreenPainter {

    static final int MIN_SDK = 21;
    private static final int MAX_PARTS = 32;

    private static final String VERTEX =
            "attribute vec2 corner;\n"
            + "uniform vec4 dst;\n"
            + "uniform vec4 src;\n"
            + "varying vec2 at;\n"
            + "void main() {\n"
            + "  gl_Position = vec4(mix(dst.xy, dst.zw, corner), 0.0, 1.0);\n"
            + "  at = mix(src.xy, src.zw, corner);\n"
            + "}\n";
    private static final String PRECISION =
            "#ifdef GL_FRAGMENT_PRECISION_HIGH\nprecision highp float;\n#else\nprecision mediump float;\n#endif\n";
    /** Kept half a pixel inside the source, so that a filter never reads beside it. */
    private static final String SAMPLE =
            PRECISION
            + "varying vec2 at;\n"
            + "uniform sampler2D image;\n"
            + "uniform vec4 inside;\n"
            + "void main() {\n"
            + "  vec4 c = texture2D(image, clamp(at, inside.xy, inside.zw));\n";
    /** The int pixels of the guest are B, G, R, X in memory. */
    private static final String PICTURE = SAMPLE + "  gl_FragColor = vec4(c.bgr, 1.0);\n}\n";
    private static final String VIDEO = SAMPLE + "  gl_FragColor = vec4(c.rgb, 1.0);\n}\n";
    private static final String POINTER = SAMPLE + "  gl_FragColor = c;\n}\n";
    private static final String COLOR =
            PRECISION
            + "uniform vec4 color;\n"
            + "void main() { gl_FragColor = color; }\n";

    private static final class Program {
        final int id, dst, src, inside, color;

        Program(String fragment) {
            int v = shader(GLES20.GL_VERTEX_SHADER, VERTEX);
            int f = shader(GLES20.GL_FRAGMENT_SHADER, fragment);
            id = GLES20.glCreateProgram();
            GLES20.glAttachShader(id, v);
            GLES20.glAttachShader(id, f);
            GLES20.glBindAttribLocation(id, 0, "corner");
            GLES20.glLinkProgram(id);
            int[] ok = new int[1];
            GLES20.glGetProgramiv(id, GLES20.GL_LINK_STATUS, ok, 0);
            if (ok[0] == 0) throw new IllegalStateException("GL program: " + GLES20.glGetProgramInfoLog(id));
            GLES20.glDeleteShader(v);
            GLES20.glDeleteShader(f);
            dst = GLES20.glGetUniformLocation(id, "dst");
            src = GLES20.glGetUniformLocation(id, "src");
            inside = GLES20.glGetUniformLocation(id, "inside");
            color = GLES20.glGetUniformLocation(id, "color");
        }

        private static int shader(int type, String source) {
            int s = GLES20.glCreateShader(type);
            GLES20.glShaderSource(s, source);
            GLES20.glCompileShader(s);
            int[] ok = new int[1];
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
            if (ok[0] == 0) throw new IllegalStateException("GL shader: " + GLES20.glGetShaderInfoLog(s));
            return s;
        }
    }

    private static final class Texture {
        final int id;
        int w, h;
        long content = Long.MIN_VALUE;
        private int filter;

        Texture(int id) {
            this.id = id;
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        }

        void bind(int wanted) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id);
            if (filter == wanted) return;
            filter = wanted;
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, wanted);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, wanted);
        }

        /** At least this size: a page with a video alternates between two sizes of frames. */
        void room(int needW, int needH, boolean exact) {
            if (exact ? w == needW && h == needH : w >= needW && h >= needH) return;
            w = exact ? needW : Math.max(w, needW);
            h = exact ? needH : Math.max(h, needH);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
        }
    }

    private final SurfaceHolder holder;
    private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
    private EGLContext context = EGL14.EGL_NO_CONTEXT;
    private EGLSurface surface = EGL14.EGL_NO_SURFACE;
    private EGLConfig config;
    private boolean surfaceStale;
    private int width, height, maxTexture;

    private Program pictureProgram, videoProgram, pointerProgram, colorProgram;
    private Texture picture, video, pointer;
    private FloatBuffer corners;

    private int picW, picH;
    private IntBuffer staged;
    private final int[] parts = new int[4 * MAX_PARTS];
    private int partCount;
    private final int[] tmp = new int[1];

    GlPainter(SurfaceHolder holder) { this.holder = holder; }

    @Override public String name() { return "GL"; }
    @Override public long pictureBytes(int w, int h) { return 4L * w * h; }

    // ------------------------------------------------------------------ guest picture

    @Override public boolean setPicture(int w, int h) {
        staged = null;
        partCount = 0;
        picW = picH = 0;
        if (maxTexture > 0 && (w > maxTexture || h > maxTexture)) return false;
        try {
            staged = ByteBuffer.allocateDirect(4 * w * h).order(ByteOrder.nativeOrder()).asIntBuffer();
        } catch (OutOfMemoryError noRoom) {
            return false;
        }
        picW = w;
        picH = h;
        return true;
    }

    @Override public boolean putPixels(int[] src, int offset, int stride, int x, int y, int w, int h) {
        if (w == picW && h == picH) {
            staged.clear();
            partCount = 0;
        }
        if (partCount >= MAX_PARTS || staged.remaining() < w * h) return false;
        if (stride == w) {
            staged.put(src, offset, w * h);
        } else {
            for (int row = 0; row < h; row++) staged.put(src, offset + row * stride, w);
        }
        int p = 4 * partCount++;
        parts[p] = x;
        parts[p + 1] = y;
        parts[p + 2] = w;
        parts[p + 3] = h;
        return true;
    }

    private void sendPixels() {
        if (partCount == 0) return;
        picture.bind(GLES20.GL_LINEAR);
        picture.room(picW, picH, true);
        int pos = 0;
        for (int i = 0; i < partCount; i++) {
            int p = 4 * i;
            staged.position(pos);
            GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, parts[p], parts[p + 1], parts[p + 2], parts[p + 3],
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, staged);
            pos += parts[p + 2] * parts[p + 3];
        }
        staged.clear();
        partCount = 0;
    }

    // ------------------------------------------------------------------ surface

    @Override public void surfaceChanged() { surfaceStale = true; }
    @Override public int width() { return width; }
    @Override public int height() { return height; }

    @Override public boolean begin() {
        if (surfaceStale) releaseSurface();
        if (surface == EGL14.EGL_NO_SURFACE) {
            Surface target = holder.getSurface();
            if (target == null || !target.isValid()) return false;
            openDisplay();
            surface = EGL14.eglCreateWindowSurface(display, config, target, new int[] { EGL14.EGL_NONE }, 0);
            if (surface == null || surface == EGL14.EGL_NO_SURFACE) {
                surface = EGL14.EGL_NO_SURFACE;
                throw eglFailure("surface");
            }
            if (!EGL14.eglMakeCurrent(display, surface, surface, context)) throw eglFailure("make current");
            // The newest frame replaces one that still waits for the screen, it does not queue behind it.
            EGL14.eglSwapInterval(display, 0);
            if (pictureProgram == null) prepare();
            surfaceStale = false;
        }
        width = query(EGL14.EGL_WIDTH);
        height = query(EGL14.EGL_HEIGHT);
        if (width <= 0 || height <= 0) return false;
        GLES20.glViewport(0, 0, width, height);
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST);
        GLES20.glDisable(GLES20.GL_BLEND);
        // Everything is drawn anew; this tells a tiling GPU not to load the last frame.
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        sendPixels();
        return true;
    }

    private int query(int what) {
        return EGL14.eglQuerySurface(display, surface, what, tmp, 0) ? tmp[0] : 0;
    }

    private void openDisplay() {
        if (context != EGL14.EGL_NO_CONTEXT) return;
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] version = new int[2];
        if (display == EGL14.EGL_NO_DISPLAY || !EGL14.eglInitialize(display, version, 0, version, 1)) {
            display = EGL14.EGL_NO_DISPLAY;
            throw eglFailure("display");
        }
        config = chooseConfig();
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
                new int[] { EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE }, 0);
        if (context == null || context == EGL14.EGL_NO_CONTEXT) {
            context = EGL14.EGL_NO_CONTEXT;
            throw eglFailure("context");
        }
    }

    /** Exactly 8 bits for each colour: EGL sorts deeper formats to the front. */
    private EGLConfig chooseConfig() {
        int[] want = {
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_NONE
        };
        EGLConfig[] found = new EGLConfig[64];
        if (!EGL14.eglChooseConfig(display, want, 0, found, 0, found.length, tmp, 0)) throw eglFailure("config");
        int n = tmp[0];
        EGLConfig best = null;
        int bestExtra = Integer.MAX_VALUE;
        for (int i = 0; i < n; i++) {
            if (attribute(found[i], EGL14.EGL_RED_SIZE) != 8 || attribute(found[i], EGL14.EGL_GREEN_SIZE) != 8
                    || attribute(found[i], EGL14.EGL_BLUE_SIZE) != 8) continue;
            int extra = attribute(found[i], EGL14.EGL_DEPTH_SIZE) + attribute(found[i], EGL14.EGL_STENCIL_SIZE)
                    + 8 * attribute(found[i], EGL14.EGL_SAMPLES)
                    + Math.abs(8 - attribute(found[i], EGL14.EGL_ALPHA_SIZE)); // RGBA, as the hardware Canvas
            if (extra < bestExtra) {
                best = found[i];
                bestExtra = extra;
            }
        }
        if (best == null) throw new IllegalStateException("EGL: no format with 8 bits");
        return best;
    }

    private int attribute(EGLConfig c, int what) {
        return EGL14.eglGetConfigAttrib(display, c, what, tmp, 0) ? tmp[0] : 0;
    }

    private void prepare() {
        GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, tmp, 0);
        maxTexture = tmp[0];
        if (picW > maxTexture || picH > maxTexture) {
            throw new IllegalStateException("GL: a picture of " + picW + "x" + picH + " is too large");
        }
        int[] ids = new int[3];
        GLES20.glGenTextures(3, ids, 0);
        picture = new Texture(ids[0]);
        video = new Texture(ids[1]);
        pointer = new Texture(ids[2]);
        corners = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer();
        corners.put(new float[] { 0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f }).position(0);
        GLES20.glEnableVertexAttribArray(0);
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, corners);
        GLES20.glDisable(GLES20.GL_DITHER);
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA);
        videoProgram = new Program(VIDEO);
        pointerProgram = new Program(POINTER);
        colorProgram = new Program(COLOR);
        pictureProgram = new Program(PICTURE);
    }

    @Override public void end() {
        int error = GLES20.glGetError();
        boolean shown = EGL14.eglSwapBuffers(display, surface);
        if (!shown) throw eglFailure("swap");
        if (error != GLES20.GL_NO_ERROR) throw new IllegalStateException("GL error 0x" + Integer.toHexString(error));
    }

    private static IllegalStateException eglFailure(String what) {
        return new IllegalStateException("EGL " + what + " failed: 0x" + Integer.toHexString(EGL14.eglGetError()));
    }

    @Override public void releaseSurface() {
        surfaceStale = false;
        if (surface == EGL14.EGL_NO_SURFACE) return;
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
        EGL14.eglDestroySurface(display, surface);
        surface = EGL14.EGL_NO_SURFACE;
    }

    /** The textures and programs go with the context. The display is shared with the whole app and stays. */
    @Override public void release() {
        releaseSurface();
        if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context);
        context = EGL14.EGL_NO_CONTEXT;
        if (display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglReleaseThread();
            EGL14.eglTerminate(display);
        }
        display = EGL14.EGL_NO_DISPLAY;
        pictureProgram = null;
        picture = video = pointer = null;
        staged = null;
        partCount = 0;
        picW = picH = 0;
    }

    // ------------------------------------------------------------------ drawing

    private void place(Program p, float l, float t, float r, float b) {
        GLES20.glUseProgram(p.id);
        GLES20.glUniform4f(p.dst, 2f * l / width - 1f, 1f - 2f * t / height, 2f * r / width - 1f, 1f - 2f * b / height);
    }

    private static void source(Program p, Texture t, float l, float top, float r, float b, boolean flip) {
        GLES20.glUniform4f(p.src, l / t.w, (flip ? b : top) / t.h, r / t.w, (flip ? top : b) / t.h);
        GLES20.glUniform4f(p.inside, (l + 0.5f) / t.w, (top + 0.5f) / t.h, (r - 0.5f) / t.w, (b - 0.5f) / t.h);
    }

    private static void draw() { GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4); }

    @Override public void fill(float left, float top, float right, float bottom, int argb) {
        float a = (argb >>> 24) / 255f;
        if (a < 1f) GLES20.glEnable(GLES20.GL_BLEND);
        place(colorProgram, left, top, right, bottom);
        GLES20.glUniform4f(colorProgram.color, a * ((argb >> 16) & 0xff) / 255f, a * ((argb >> 8) & 0xff) / 255f,
                a * (argb & 0xff) / 255f, a);
        draw();
        if (a < 1f) GLES20.glDisable(GLES20.GL_BLEND);
    }

    @Override public void drawPicture(Rect src, Rect dst, boolean crisp) {
        picture.bind(crisp ? GLES20.GL_NEAREST : GLES20.GL_LINEAR);
        place(pictureProgram, dst.left, dst.top, dst.right, dst.bottom);
        source(pictureProgram, picture, src.left, src.top, src.right, src.bottom, false);
        // A part of the picture goes on beside its edges, only the picture itself ends.
        GLES20.glUniform4f(pictureProgram.inside, 0f, 0f, 1f, 1f);
        draw();
    }

    private static void send(Texture t, Bitmap image, long content) {
        if (t.content == content) return;
        t.room(image.getWidth(), image.getHeight(), false);
        GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, image);
        t.content = content;
    }

    @Override public void drawVideo(Bitmap frame, long sequence, Rect src, RectF dst, boolean flip,
            float clipLeft, float clipTop, float clipRight, float clipBottom) {
        int l = Math.max(0, Math.round(clipLeft)), t = Math.max(0, Math.round(clipTop));
        int r = Math.min(width, Math.round(clipRight)), b = Math.min(height, Math.round(clipBottom));
        if (r <= l || b <= t) return;
        video.bind(GLES20.GL_LINEAR);
        send(video, frame, sequence);
        GLES20.glEnable(GLES20.GL_SCISSOR_TEST);
        GLES20.glScissor(l, height - b, r - l, b - t);
        place(videoProgram, dst.left, dst.top, dst.right, dst.bottom);
        source(videoProgram, video, src.left, src.top, src.right, src.bottom, flip);
        draw();
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST);
    }

    @Override public void drawPointer(Bitmap image, long generation, float left, float top) {
        int w = image.getWidth(), h = image.getHeight();
        pointer.bind(GLES20.GL_NEAREST);
        send(pointer, image, generation);
        GLES20.glEnable(GLES20.GL_BLEND);
        place(pointerProgram, left, top, left + w, top + h);
        source(pointerProgram, pointer, 0, 0, w, h, false);
        draw();
        GLES20.glDisable(GLES20.GL_BLEND);
    }
}
