/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Build;

/**
 * Reusable inBitmap JPEG decoder bridge for MJPEG streams (API 11+).
 * Pass-1 isolated: zero references to org.retespice.core.* or floor classes.
 * Floor code must call this only behind Build.VERSION.SDK_INT >= 11.
 */
public final class JpegModern {

    private JpegModern() {}

    private static final class Context {
        Bitmap reuseBitmap;
        int reuseW;
        int reuseH;
        final BitmapFactory.Options opts = new BitmapFactory.Options();

        void release() {
            if (reuseBitmap != null) {
                try {
                    if (!reuseBitmap.isRecycled()) {
                        reuseBitmap.recycle();
                    }
                } catch (Throwable ignored) {}
                reuseBitmap = null;
            }
            reuseW = 0;
            reuseH = 0;
        }
    }

    public static Object createContext() {
        return new Context();
    }

    public static void destroy(Object ctxObj) {
        if (!(ctxObj instanceof Context)) return;
        Context ctx = (Context) ctxObj;
        synchronized (ctx) {
            ctx.release();
        }
    }

    /**
     * Decodes a JPEG frame directly into a mutable Bitmap (reusing reuseTarget when compatible),
     * skipping getPixels/int[] copies for zero-copy GPU canvas video overlays.
     */
    @SuppressWarnings("deprecation")
    public static Bitmap decodeToBitmap(
            byte[] data,
            int off,
            int len,
            int expectedW,
            int expectedH,
            Bitmap reuseTarget,
            boolean preferRgb565) {
        if (data == null || off < 0 || len <= 0 || off + len > data.length
                || expectedW <= 0 || expectedH <= 0) {
            return null;
        }
        Bitmap bm = null;
        Bitmap scaled = null;
        Bitmap.Config cfg = preferRgb565 ? Bitmap.Config.RGB_565 : Bitmap.Config.ARGB_8888;
        try {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = false;
            opts.inSampleSize = 1;
            opts.inDither = false;
            opts.inPreferredConfig = cfg;
            if (Build.VERSION.SDK_INT >= 11) {
                opts.inMutable = true;
                if (reuseTarget != null && !reuseTarget.isRecycled()
                        && reuseTarget.isMutable()
                        && reuseTarget.getWidth() == expectedW
                        && reuseTarget.getHeight() == expectedH
                        && reuseTarget.getConfig() == cfg) {
                    opts.inBitmap = reuseTarget;
                }
            }
            try {
                bm = BitmapFactory.decodeByteArray(data, off, len, opts);
            } catch (IllegalArgumentException retry) {
                opts.inBitmap = null;
                bm = BitmapFactory.decodeByteArray(data, off, len, opts);
            }
            if (bm == null) return null;
            if (bm.getWidth() != expectedW || bm.getHeight() != expectedH) {
                scaled = Bitmap.createScaledBitmap(bm, expectedW, expectedH, true);
                if (bm != reuseTarget) {
                    try { bm.recycle(); } catch (Throwable ignored) {}
                }
                bm = null;
                return scaled;
            }
            return bm;
        } catch (Throwable t) {
            if (scaled != null && scaled != reuseTarget) {
                try { scaled.recycle(); } catch (Throwable ignored) {}
            }
            if (bm != null && bm != reuseTarget) {
                try { bm.recycle(); } catch (Throwable ignored) {}
            }
            return null;
        }
    }

    @SuppressWarnings("deprecation")
    public static boolean decode(
            Object ctxObj,
            byte[] data,
            int off,
            int len,
            int expectedW,
            int expectedH,
            int[] outArgb) {
        if (!(ctxObj instanceof Context) || data == null || outArgb == null
                || off < 0 || len <= 0 || off + len > data.length
                || expectedW <= 0 || expectedH <= 0 || outArgb.length < expectedW * expectedH) {
            return false;
        }
        Context ctx = (Context) ctxObj;
        synchronized (ctx) {
            Bitmap bm = null;
            Bitmap scaled = null;
            try {
                BitmapFactory.Options opts = ctx.opts;
                opts.inJustDecodeBounds = false;
                opts.inSampleSize = 1;
                opts.inDither = false;
                opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
                if (Build.VERSION.SDK_INT >= 11) {
                    opts.inMutable = true;
                    if (ctx.reuseBitmap != null && !ctx.reuseBitmap.isRecycled()
                            && ctx.reuseW == expectedW && ctx.reuseH == expectedH) {
                        opts.inBitmap = ctx.reuseBitmap;
                    } else {
                        opts.inBitmap = null;
                    }
                } else {
                    opts.inBitmap = null;
                }

                try {
                    bm = BitmapFactory.decodeByteArray(data, off, len, opts);
                } catch (IllegalArgumentException retry) {
                    opts.inBitmap = null;
                    bm = BitmapFactory.decodeByteArray(data, off, len, opts);
                }
                if (bm == null) return false;

                Bitmap src = bm;
                if (bm.getWidth() != expectedW || bm.getHeight() != expectedH) {
                    scaled = Bitmap.createScaledBitmap(bm, expectedW, expectedH, true);
                    src = scaled;
                }
                src.getPixels(outArgb, 0, expectedW, 0, 0, expectedW, expectedH);

                if (Build.VERSION.SDK_INT >= 11 && bm.isMutable()
                        && bm.getWidth() == expectedW && bm.getHeight() == expectedH) {
                    if (ctx.reuseBitmap != null && ctx.reuseBitmap != bm && !ctx.reuseBitmap.isRecycled()) {
                        ctx.reuseBitmap.recycle();
                    }
                    ctx.reuseBitmap = bm;
                    ctx.reuseW = expectedW;
                    ctx.reuseH = expectedH;
                    bm = null;
                } else if (ctx.reuseBitmap == bm) {
                    ctx.reuseBitmap = null;
                    ctx.reuseW = 0;
                    ctx.reuseH = 0;
                }
                return true;
            } catch (Throwable t) {
                return false;
            } finally {
                if (scaled != null && scaled != bm && scaled != ctx.reuseBitmap) {
                    try { scaled.recycle(); } catch (Throwable ignored) {}
                }
                if (bm != null && bm != ctx.reuseBitmap) {
                    try { bm.recycle(); } catch (Throwable ignored) {}
                }
            }
        }
    }
}
