/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.Build;
import android.view.SurfaceHolder;

/**
 * Hardware-accelerated SurfaceHolder canvas and opaque Bitmap hints compiled against android-34.
 * Pass-1 isolated: zero references to org.retespice.core.* or floor classes.
 * Floor code must call lockHardwareCanvas behind SDK >= 26 and setHasAlphaFalse behind SDK >= 12.
 */
public final class SurfaceModern {

    private SurfaceModern() {}

    public static Canvas lockHardwareCanvas(SurfaceHolder holder) {
        if (holder == null || Build.VERSION.SDK_INT < 26) {
            return null;
        }
        try {
            return holder.lockHardwareCanvas();
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static void setHasAlphaFalse(Bitmap bmp) {
        if (bmp == null || Build.VERSION.SDK_INT < 12) {
            return;
        }
        try {
            bmp.setHasAlpha(false);
        } catch (Throwable ignored) {}
    }
}
