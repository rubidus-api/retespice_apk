/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Build;
import android.view.SurfaceHolder;

/**
 * Draws with the Canvas of the surface, on Android 8.0 and newer with the hardware one. For old
 * devices, and in place of GlPainter where that does not work.
 */
final class CanvasPainter implements ScreenPainter {

    private final SurfaceHolder holder;
    private final Bitmap.Config config;
    private final Paint smooth = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint crisp = new Paint();
    private final Paint color = new Paint();
    private boolean allowHardware = true;
    private boolean hardware;
    /** Size of the last frame of the hardware Canvas; 0 before the first one. */
    private int postedW, postedH;
    private Bitmap back;
    private Canvas canvas;

    CanvasPainter(SurfaceHolder holder, boolean rgb565) {
        this.holder = holder;
        crisp.setFilterBitmap(false); // on by default since Android 10
        config = rgb565 ? Bitmap.Config.RGB_565 : Bitmap.Config.ARGB_8888;
    }

    @Override public String name() { return hardware ? "HW" : "SW"; }
    @Override public long pictureBytes(int w, int h) { return (config == Bitmap.Config.RGB_565 ? 2L : 4L) * w * h; }

    @Override public boolean setPicture(int w, int h) {
        Bitmap old = back;
        back = null;
        if (old != null) old.recycle();
        try {
            back = Bitmap.createBitmap(w, h, config);
        } catch (IllegalArgumentException | OutOfMemoryError allocationFailure) {
            return false;
        }
        if (Build.VERSION.SDK_INT >= 12) SurfaceModern.setHasAlphaFalse(back);
        return true;
    }

    @Override public boolean putPixels(int[] src, int offset, int stride, int x, int y, int w, int h) {
        back.setPixels(src, offset, stride, x, y, w, h);
        return true;
    }

    @Override public void surfaceChanged() {}

    @Override public boolean begin() {
        hardware = false;
        canvas = null;
        if (allowHardware && Build.VERSION.SDK_INT >= 26) {
            canvas = SurfaceModern.lockHardwareCanvas(holder);
            if (canvas != null && postedW != 0 && (canvas.getWidth() != postedW || canvas.getHeight() != postedH)) {
                // The buffer for this frame may be there since the last one, in the old size. Use it up.
                canvas.drawColor(ViewerRenderer.BACKGROUND);
                postedW = postedH = 0;
                holder.unlockCanvasAndPost(canvas);
                canvas = SurfaceModern.lockHardwareCanvas(holder);
            }
            hardware = canvas != null;
            allowHardware = hardware;
        }
        if (canvas == null) canvas = holder.lockCanvas();
        return canvas != null;
    }

    @Override public int width() { return canvas.getWidth(); }
    @Override public int height() { return canvas.getHeight(); }

    @Override public void fill(float left, float top, float right, float bottom, int argb) {
        color.setColor(argb);
        canvas.drawRect(left, top, right, bottom, color);
    }

    @Override public void drawPicture(Rect src, Rect dst, boolean asIs) {
        canvas.drawBitmap(back, src, dst, asIs ? crisp : smooth);
    }

    @Override public void drawVideo(Bitmap frame, long sequence, Rect src, RectF dst, boolean flip,
            float clipLeft, float clipTop, float clipRight, float clipBottom) {
        canvas.save();
        canvas.clipRect(clipLeft, clipTop, clipRight, clipBottom);
        if (flip) canvas.scale(1f, -1f, (dst.left + dst.right) * 0.5f, (dst.top + dst.bottom) * 0.5f);
        canvas.drawBitmap(frame, src, dst, smooth);
        canvas.restore();
    }

    @Override public void drawPointer(Bitmap image, long generation, float left, float top) {
        canvas.drawBitmap(image, left, top, crisp);
    }

    @Override public void end() {
        Canvas done = canvas;
        canvas = null;
        if (hardware) {
            postedW = done.getWidth();
            postedH = done.getHeight();
        }
        holder.unlockCanvasAndPost(done);
    }

    @Override public void releaseSurface() {}

    @Override public void release() {
        if (back != null) back.recycle();
        back = null;
    }
}
