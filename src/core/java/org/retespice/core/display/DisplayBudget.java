/* SPDX-License-Identifier: MIT */
package org.retespice.core.display;

/**
 * Memory-class-aware budgets for SPICE Display surfaces, pixmap cache, GLZ dictionary,
 * and optional RGB_565 viewer backing bitmap.
 */
public final class DisplayBudget {

    public final int maxSurfaceBytes;
    public final int pixmapCacheBytes;
    public final int glzDictBytes;
    public final int glzWindowPixels;
    public final boolean preferRgb565;

    public DisplayBudget(
            int maxSurfaceBytes,
            int pixmapCacheBytes,
            int glzDictBytes,
            int glzWindowPixels,
            boolean preferRgb565) {
        this.maxSurfaceBytes = maxSurfaceBytes;
        this.pixmapCacheBytes = pixmapCacheBytes;
        this.glzDictBytes = glzDictBytes;
        this.glzWindowPixels = glzWindowPixels;
        this.preferRgb565 = preferRgb565;
    }

    /** SPICE MSGC_DISPLAY_INIT.pixmap_cache_size is in pixels, not bytes. */
    public long pixmapCachePixels() {
        return pixmapCacheBytes / 4L;
    }

    public static DisplayBudget forHeapMb(int heapMb) {
        if (heapMb <= 48) {
            return new DisplayBudget(
                    16 * 1024 * 1024,
                    4 * 1024 * 1024,
                    6 * 1024 * 1024,
                    1 * 1024 * 1024,
                    true);
        }
        if (heapMb <= 128) {
            return new DisplayBudget(
                    32 * 1024 * 1024,
                    12 * 1024 * 1024,
                    12 * 1024 * 1024,
                    2 * 1024 * 1024,
                    false);
        }
        return new DisplayBudget(
                64 * 1024 * 1024,
                32 * 1024 * 1024,
                24 * 1024 * 1024,
                4 * 1024 * 1024,
                false);
    }
}
