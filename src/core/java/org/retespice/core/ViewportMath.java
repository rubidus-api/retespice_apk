/* SPDX-License-Identifier: MIT */
package org.retespice.core;

/**
 * Pure-Java viewport, independent system-bar guard margin (D8), and zoom/pan math (D7).
 */
public final class ViewportMath {

    public static final int MIN_GUEST_W = 320;
    public static final int MAX_GUEST_W = 7680;
    public static final int MIN_GUEST_H = 200;
    public static final int MAX_GUEST_H = 4320;

    public static final float MIN_ZOOM = 1.0f;
    public static final float MAX_ZOOM = 4.0f;

    public static final class Insets {
        public static final Insets ZERO = new Insets(0, 0, 0, 0);

        public final int left;
        public final int top;
        public final int right;
        public final int bottom;

        public Insets(int left, int top, int right, int bottom) {
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
        }
    }

    /**
     * Independent composable bar-guard configuration (Q4 / D8).
     * autoInsets and extraGuard combine additively per edge:
     *   effectiveSide = (autoInsets ? max(0, osInsetSide) : 0) + max(0, extraSide)
     */
    public static final class BarGuardConfig {
        public final boolean autoInsets;
        public final boolean immersive;
        public final Insets extraGuard;

        public BarGuardConfig(boolean autoInsets, boolean immersive, Insets extraGuard) {
            this.autoInsets = autoInsets;
            this.immersive = immersive;
            this.extraGuard = extraGuard == null ? Insets.ZERO : extraGuard;
        }

        public static BarGuardConfig dexDefault(int topPx, int bottomPx) {
            return new BarGuardConfig(true, true, new Insets(0, topPx, 0, bottomPx));
        }
    }

    public static final class RectI {
        public final int left;
        public final int top;
        public final int right;
        public final int bottom;

        public RectI(int left, int top, int right, int bottom) {
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
        }

        public int width() {
            return Math.max(0, right - left);
        }

        public int height() {
            return Math.max(0, bottom - top);
        }
    }

    public static final class ViewerLayout {
        public final RectI dstRect;
        public final RectI srcRect;
        public final int scrollMaxX;
        public final int scrollMaxY;
        public final boolean crispNearest;

        public ViewerLayout(RectI dstRect, RectI srcRect, int scrollMaxX, int scrollMaxY, boolean crispNearest) {
            this.dstRect = dstRect;
            this.srcRect = srcRect;
            this.scrollMaxX = scrollMaxX;
            this.scrollMaxY = scrollMaxY;
            this.crispNearest = crispNearest;
        }
    }

    public static final class FloatingPlacement {
        public final String edge;
        public final int posPermille;

        public FloatingPlacement(String edge, int posPermille) {
            this.edge = edge;
            this.posPermille = posPermille;
        }
    }

    public static final class SizeI {
        public final int width;
        public final int height;

        public SizeI(int width, int height) {
            this.width = width;
            this.height = height;
        }
    }

    private ViewportMath() {}

    public static Insets computeEffectiveInsets(Insets osInsets, BarGuardConfig cfg) {
        Insets os = osInsets == null ? Insets.ZERO : osInsets;
        Insets extra = (cfg == null || cfg.extraGuard == null) ? Insets.ZERO : cfg.extraGuard;
        boolean useOs = cfg == null || cfg.autoInsets;

        long l = (useOs ? Math.max(0, os.left) : 0L) + Math.max(0, extra.left);
        long t = (useOs ? Math.max(0, os.top) : 0L) + Math.max(0, extra.top);
        long r = (useOs ? Math.max(0, os.right) : 0L) + Math.max(0, extra.right);
        long b = (useOs ? Math.max(0, os.bottom) : 0L) + Math.max(0, extra.bottom);

        return new Insets(clampInt(l), clampInt(t), clampInt(r), clampInt(b));
    }

    public static RectI computeSafeViewport(int windowW, int windowH, Insets effectiveInsets) {
        if (windowW <= 0 || windowH <= 0) {
            return new RectI(0, 0, 0, 0);
        }
        Insets in = effectiveInsets == null ? Insets.ZERO : effectiveInsets;
        long left = Math.min(windowW, Math.max(0, in.left));
        long top = Math.min(windowH, Math.max(0, in.top));
        long right = Math.max(left, (long) windowW - Math.max(0, in.right));
        long bottom = Math.max(top, (long) windowH - Math.max(0, in.bottom));
        return new RectI((int) left, (int) top, (int) right, (int) bottom);
    }

    public static SizeI computeAutoResizeTarget(int windowW, int windowH, Insets osInsets, BarGuardConfig cfg) {
        Insets eff = computeEffectiveInsets(osInsets, cfg);
        RectI safe = computeSafeViewport(windowW, windowH, eff);
        int w = Math.max(MIN_GUEST_W, Math.min(MAX_GUEST_W, safe.width()));
        int h = Math.max(MIN_GUEST_H, Math.min(MAX_GUEST_H, safe.height()));
        return new SizeI(w, h);
    }

    /** Shorter side below which a guest desktop is hard to use. */
    public static final int FIT_MIN_SIDE = 600;

    /** The guest size for Auto: the area itself, or the same shape enlarged when the area is very small. */
    public static SizeI fitGuestSize(SizeI area) {
        int side = Math.min(area.width, area.height);
        if (side >= FIT_MIN_SIDE) return area;
        return new SizeI(Math.min(MAX_GUEST_W, Math.round((float) area.width * FIT_MIN_SIDE / side)),
                Math.min(MAX_GUEST_H, Math.round((float) area.height * FIT_MIN_SIDE / side)));
    }

    public static float clampZoom(float zoom) {
        if (Float.isNaN(zoom) || Float.isInfinite(zoom)) return MIN_ZOOM;
        if (zoom < MIN_ZOOM) return MIN_ZOOM;
        if (zoom > MAX_ZOOM) return MAX_ZOOM;
        return zoom;
    }

    public static float clampPanOffset(float pan, float contentSpan, float viewportSpan) {
        if (Float.isNaN(pan) || Float.isInfinite(pan)) return 0.0f;
        if (Float.isNaN(contentSpan) || Float.isNaN(viewportSpan) || contentSpan <= viewportSpan) {
            return 0.0f;
        }
        float maxPan = contentSpan - viewportSpan;
        if (pan < 0.0f) return 0.0f;
        if (pan > maxPan) return maxPan;
        return pan;
    }

    public static ViewerLayout computeViewerLayout(
            String scaleMode, RectI safeVp, int guestW, int guestH,
            float zoom, float panX, float panY) {
        return computeViewerLayout(scaleMode, safeVp, guestW, guestH, zoom, panX, panY, 0);
    }

    /**
     * Computes viewer src/dst rects without shrinking the guest canvas when the soft keyboard
     * covers the bottom of safeVp. occludedBottomPx is the pixel height occluded above safeVp.bottom.
     */
    public static ViewerLayout computeViewerLayout(
            String scaleMode, RectI safeVp, int guestW, int guestH,
            float zoom, float panX, float panY, int occludedBottomPx) {
        if (safeVp == null || guestW <= 0 || guestH <= 0 || safeVp.width() <= 0 || safeVp.height() <= 0) {
            RectI empty = new RectI(0, 0, 0, 0);
            return new ViewerLayout(empty, empty, 0, 0, false);
        }
        int availW = safeVp.width();
        int availH = safeVp.height();
        float z = clampZoom(zoom);
        String mode = scaleMode == null ? "fit" : scaleMode.trim().toLowerCase(java.util.Locale.US);

        float contentW;
        float contentH;
        boolean crisp = false;
        if ("1:1".equals(mode) || "one_to_one".equals(mode)) {
            contentW = guestW * z;
            contentH = guestH * z;
            crisp = (Math.abs(z - Math.round(z)) < 0.001f);
        } else if ("stretch".equals(mode)) {
            contentW = availW * z;
            contentH = availH * z;
        } else if ("integer".equals(mode)) {
            int s = Math.min(availW / guestW, availH / guestH);
            if (s >= 1) {
                contentW = guestW * s * z;
                contentH = guestH * s * z;
                crisp = (Math.abs(z - Math.round(z)) < 0.001f) && (s * z >= 2.0f);
            } else {
                float fitScale = Math.min((float) availW / guestW, (float) availH / guestH);
                contentW = guestW * fitScale * z;
                contentH = guestH * fitScale * z;
            }
        } else {
            /* "fit" or "auto_resize" */
            float fitScale = Math.min((float) availW / guestW, (float) availH / guestH);
            contentW = guestW * fitScale;
            contentH = guestH * fitScale;
            // Guests round the requested size, often down to a multiple of 8. Fill that last 1%.
            if (availW - contentW <= availW * 0.01f) contentW = availW;
            if (availH - contentH <= availH * 0.01f) contentH = availH;
            contentW *= z;
            contentH *= z;
        }

        float scaleX = contentW / guestW;
        float scaleY = contentH / guestH;

        int dstL, dstR, srcL, srcR, scrollMaxX;
        if (contentW <= availW + 0.5f) {
            int dw = Math.max(1, Math.min(availW, Math.round(contentW)));
            dstL = safeVp.left + (availW - dw) / 2;
            dstR = dstL + dw;
            srcL = 0;
            srcR = guestW;
            scrollMaxX = 0;
        } else {
            scrollMaxX = Math.max(0, Math.round(contentW - availW));
            float px = clampPanOffset(panX, contentW, availW);
            int visW = Math.max(1, Math.min(guestW, Math.round(availW / scaleX)));
            srcL = Math.max(0, Math.min(guestW - visW, Math.round(px / scaleX)));
            srcR = srcL + visW;
            dstL = safeVp.left;
            dstR = safeVp.right;
        }

        int dstT, dstB, srcT, srcB, scrollMaxY;
        if (occludedBottomPx > 0) {
            int visBottom = Math.max(safeVp.top + 1, safeVp.bottom - occludedBottomPx);
            float baseTop = (contentH <= availH + 0.5f)
                    ? (safeVp.top + (availH - contentH) * 0.5f)
                    : (float) safeVp.top;
            float maxTop = Math.max(baseTop, (float) safeVp.top);
            float minTop = Math.min((float) safeVp.top, (float) visBottom - contentH);
            float maxPanY = Math.max(0.0f, maxTop - minTop);
            scrollMaxY = Math.max(0, Math.round(maxPanY));
            float py = (maxPanY > 0.0f)
                    ? Math.max(0.0f, Math.min(maxPanY, (Float.isNaN(panY) || Float.isInfinite(panY)) ? 0.0f : panY))
                    : 0.0f;
            float virtualTop = maxTop - py;
            float virtualBottom = virtualTop + contentH;
            dstT = Math.max(safeVp.top, Math.round(virtualTop));
            dstB = Math.min(safeVp.bottom, Math.round(virtualBottom));
            if (dstB <= dstT) {
                dstB = Math.min(safeVp.bottom, dstT + 1);
            }
            float cropTop = Math.max(0.0f, dstT - virtualTop);
            float visSpan = Math.max(1.0f, (float) (dstB - dstT));
            srcT = Math.max(0, Math.min(guestH - 1, Math.round(cropTop / scaleY)));
            srcB = Math.max(srcT + 1, Math.min(guestH, Math.round((cropTop + visSpan) / scaleY)));
        } else if (contentH <= availH + 0.5f) {
            int dh = Math.max(1, Math.min(availH, Math.round(contentH)));
            dstT = safeVp.top + (availH - dh) / 2;
            dstB = dstT + dh;
            srcT = 0;
            srcB = guestH;
            scrollMaxY = 0;
        } else {
            scrollMaxY = Math.max(0, Math.round(contentH - availH));
            float py = clampPanOffset(panY, contentH, availH);
            int visH = Math.max(1, Math.min(guestH, Math.round(availH / scaleY)));
            srcT = Math.max(0, Math.min(guestH - visH, Math.round(py / scaleY)));
            srcB = srcT + visH;
            dstT = safeVp.top;
            dstB = safeVp.bottom;
        }

        return new ViewerLayout(
                new RectI(dstL, dstT, dstR, dstB),
                new RectI(srcL, srcT, srcR, srcB),
                scrollMaxX, scrollMaxY, crisp);
    }

    public static boolean mapViewToGuest(
            float vx, float vy, ViewerLayout layout, int guestW, int guestH, int[] outXY) {
        if (layout == null || outXY == null || outXY.length < 2 || guestW <= 0 || guestH <= 0) {
            return false;
        }
        int dw = layout.dstRect.width();
        int dh = layout.dstRect.height();
        int sw = layout.srcRect.width();
        int sh = layout.srcRect.height();
        if (dw <= 0 || dh <= 0 || sw <= 0 || sh <= 0) return false;
        if (vx < layout.dstRect.left || vx >= layout.dstRect.right
                || vy < layout.dstRect.top || vy >= layout.dstRect.bottom) {
            return false;
        }
        float nx = (vx - layout.dstRect.left) / (float) dw;
        float ny = (vy - layout.dstRect.top) / (float) dh;
        int gx = layout.srcRect.left + (int) Math.floor(nx * sw);
        int gy = layout.srcRect.top + (int) Math.floor(ny * sh);
        if (gx < 0) gx = 0;
        if (gy < 0) gy = 0;
        if (gx >= guestW) gx = guestW - 1;
        if (gy >= guestH) gy = guestH - 1;
        outXY[0] = gx;
        outXY[1] = gy;
        return true;
    }

    public static FloatingPlacement snapFloatingBox(
            int centerX, int centerY, RectI safeVp, int boxW, int boxH) {
        if (safeVp == null || safeVp.width() <= 0 || safeVp.height() <= 0) {
            return new FloatingPlacement("top", 900);
        }
        int dLeft = Math.abs(centerX - safeVp.left);
        int dRight = Math.abs(safeVp.right - centerX);
        int dTop = Math.abs(centerY - safeVp.top);
        int dBottom = Math.abs(safeVp.bottom - centerY);

        int minD = Math.min(Math.min(dLeft, dRight), Math.min(dTop, dBottom));
        String edge;
        int pos;
        if (minD == dTop) {
            edge = "top";
            int span = Math.max(1, safeVp.width() - boxW);
            pos = Math.round(((float) (centerX - safeVp.left - boxW / 2) * 1000f) / span);
        } else if (minD == dBottom) {
            edge = "bottom";
            int span = Math.max(1, safeVp.width() - boxW);
            pos = Math.round(((float) (centerX - safeVp.left - boxW / 2) * 1000f) / span);
        } else if (minD == dLeft) {
            edge = "left";
            int span = Math.max(1, safeVp.height() - boxH);
            pos = Math.round(((float) (centerY - safeVp.top - boxH / 2) * 1000f) / span);
        } else {
            edge = "right";
            int span = Math.max(1, safeVp.height() - boxH);
            pos = Math.round(((float) (centerY - safeVp.top - boxH / 2) * 1000f) / span);
        }
        if (pos < 0) pos = 0;
        if (pos > 1000) pos = 1000;
        return new FloatingPlacement(edge, pos);
    }

    public static void placeFloatingBox(
            String edge, int posPermille, RectI safeVp, int boxW, int boxH, int marginPx, int[] outXY) {
        if (safeVp == null || outXY == null || outXY.length < 2) return;
        int p = Math.max(0, Math.min(1000, posPermille));
        int minX = safeVp.left + marginPx;
        int maxX = Math.max(minX, safeVp.right - boxW - marginPx);
        int minY = safeVp.top + marginPx;
        int maxY = Math.max(minY, safeVp.bottom - boxH - marginPx);
        int x, y;
        if ("bottom".equals(edge)) {
            x = minX + Math.round(((maxX - minX) * p) / 1000f);
            y = maxY;
        } else if ("left".equals(edge)) {
            x = minX;
            y = minY + Math.round(((maxY - minY) * p) / 1000f);
        } else if ("right".equals(edge)) {
            x = maxX;
            y = minY + Math.round(((maxY - minY) * p) / 1000f);
        } else {
            x = minX + Math.round(((maxX - minX) * p) / 1000f);
            y = minY;
        }
        outXY[0] = Math.max(minX, Math.min(maxX, x));
        outXY[1] = Math.max(minY, Math.min(maxY, y));
    }

    /** Places a control at a per-mille position inside an area. */
    public static void placeInArea(int permilleX, int permilleY, RectI area, int w, int h, int[] outXY) {
        outXY[0] = area.left + Math.round(Math.max(0, area.width() - w) * permilleX / 1000f);
        outXY[1] = area.top + Math.round(Math.max(0, area.height() - h) * permilleY / 1000f);
    }

    /** The reverse of {@link #placeInArea}, limited to 0..1000. */
    public static void positionInArea(int x, int y, RectI area, int w, int h, int[] outPermille) {
        outPermille[0] = permille(x - area.left, area.width() - w);
        outPermille[1] = permille(y - area.top, area.height() - h);
    }

    private static int permille(int offset, int span) {
        return Math.max(0, Math.min(1000, Math.round(offset * 1000f / Math.max(1, span))));
    }

    private static int clampInt(long v) {
        if (v < 0L) return 0;
        if (v > Integer.MAX_VALUE) return Integer.MAX_VALUE;
        return (int) v;
    }
}
