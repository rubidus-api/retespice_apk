/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.graphics.Bitmap;
import android.graphics.Rect;
import android.graphics.RectF;

/**
 * How ViewerRenderer puts a frame on the surface. Every call comes from its thread. It lives in
 * java-modern because GlPainter is compiled first; it uses nothing newer than API 9.
 *
 * The guest picture is kept between frames, so only its changed parts are given again.
 */
interface ScreenPainter {
    /** Short name for the session information. */
    String name();

    long pictureBytes(int w, int h);

    /** Room for a guest picture of this size, with undefined contents. False: not possible, the old one is gone. */
    boolean setPicture(int w, int h);

    /** Copies a part of the guest picture. Does not touch the surface. False: no room, give the whole picture. */
    boolean putPixels(int[] src, int offset, int stride, int x, int y, int w, int h);

    /** The surface has a new size or is a new one. */
    void surfaceChanged();

    /** Starts a frame. False: there is no surface to draw on at the moment. */
    boolean begin();
    int width();
    int height();

    void fill(float left, float top, float right, float bottom, int argb);
    void drawPicture(Rect src, Rect dst, boolean crisp);

    /** One part of a video frame. A bitmap with the same sequence has the same pixels. */
    void drawVideo(Bitmap frame, long sequence, Rect src, RectF dst, boolean flip,
            float clipLeft, float clipTop, float clipRight, float clipBottom);

    /** An image with transparency in its own size. A bitmap with the same generation has the same pixels. */
    void drawPointer(Bitmap image, long generation, float left, float top);

    /** Shows the frame, also after a failure in between. Throws if the surface is lost. */
    void end();

    /** Lets go of the surface, keeps the picture. */
    void releaseSurface();
    void release();
}
