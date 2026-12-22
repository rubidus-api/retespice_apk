/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.graphics.Canvas;
import android.os.Build;
import android.view.SurfaceHolder;

/**
 * Hardware-accelerated SurfaceHolder canvas bridge compiled against android-34.
 * Pass-1 isolated: zero references to org.retespice.core.* or floor classes.
 * Floor code must call this only behind Build.VERSION.SDK_INT >= 26.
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
}
