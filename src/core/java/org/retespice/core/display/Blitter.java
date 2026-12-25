/* SPDX-License-Identifier: MIT */
package org.retespice.core.display;

import java.util.Arrays;

import org.retespice.core.display.DisplayState.Rect;
import org.retespice.core.display.DrawParser.Brush;
import org.retespice.core.display.DrawParser.ClipList;
import org.retespice.core.display.DrawParser.DisplayBase;
import org.retespice.core.display.DrawParser.Draw;
import org.retespice.core.display.ImageDecoder.Image;
import org.retespice.core.proto.SpiceProto;

/** Puts pixels on surfaces. Everything here runs under DisplayState.lock. */
final class Blitter {

    interface Damage {
        void add(DisplayState.Surface dst, Rect r);
    }

    static final class Mask {
        final boolean invers;
        final int posX;
        final int posY;
        final int[] pixels;
        final int w;
        final int h;

        Mask(Image img, DrawParser.QMask qm) {
            invers = (qm.flags & SpiceProto.MASK_FLAG_INVERS) != 0;
            posX = qm.posX;
            posY = qm.posY;
            pixels = img.pixels;
            w = img.w;
            h = img.h;
        }

        private Mask(Mask m) {
            invers = m.invers;
            posX = m.posX;
            posY = m.posY;
            pixels = m.pixels.clone();
            w = m.w;
            h = m.h;
        }

        /** For a mask that is the surface being drawn on. */
        Mask copy() { return new Mask(this); }
    }

    private final Damage damage;
    private int[] flipRowScratch;
    private int[] sxMapScratch;

    Blitter(Damage damage) { this.damage = damage; }

    /** Draws one message; mask, src and pat are null where the message has none. */
    void draw(Draw d, DisplayState.Surface dst, Mask mask, Image src, Image pat) {
        DisplayBase base = d.base;
        if (mask != null && mask.pixels == dst.pixels) mask = mask.copy();
        switch (d.type) {
            case SpiceProto.MSG_DISPLAY_DRAW_COPY:
            case SpiceProto.MSG_DISPLAY_DRAW_BLEND:
                blitClipped(dst, base.box, base.clip, mask, src.pixels, src.w, src.h, d.srcArea,
                        d.rop, false, src.hasAlpha, false, 255, false, 0);
                break;
            case SpiceProto.MSG_DISPLAY_DRAW_ALPHA_BLEND:
                if (d.alpha == 0) break;
                boolean srcHasAlpha = src.surface
                        ? (d.alphaFlags & SpiceProto.ALPHA_FLAG_SRC_SURFACE_HAS_ALPHA) != 0 : src.hasAlpha;
                boolean destHasAlpha = (d.alphaFlags & SpiceProto.ALPHA_FLAG_DEST_HAS_ALPHA) != 0
                        && dst.format == SpiceProto.SURFACE_FMT_32_ARGB;
                blitClipped(dst, base.box, base.clip, null, src.pixels, src.w, src.h, d.srcArea,
                        0, true, srcHasAlpha, destHasAlpha, d.alpha, false, 0);
                break;
            case SpiceProto.MSG_DISPLAY_DRAW_TRANSPARENT:
                blitClipped(dst, base.box, base.clip, null, src.pixels, src.w, src.h, d.srcArea,
                        SpiceProto.ROPD_OP_PUT, false, false, false, 255, true, d.trueColor);
                break;
            case SpiceProto.MSG_DISPLAY_DRAW_OPAQUE:
                applyDrawOpaque(dst, base, d.srcArea, d.brush, d.rop, mask, src, pat);
                break;
            case SpiceProto.MSG_DISPLAY_DRAW_FILL:
                applyDrawFill(dst, base, d.brush, d.rop, mask, pat);
                break;
            case SpiceProto.MSG_DISPLAY_DRAW_BLACKNESS:
                fillRectClipped(dst, base.box, base.clip, mask, 0, SpiceProto.ROPD_OP_BLACKNESS, false);
                break;
            case SpiceProto.MSG_DISPLAY_DRAW_WHITENESS:
                fillRectClipped(dst, base.box, base.clip, mask, 0, SpiceProto.ROPD_OP_WHITENESS, false);
                break;
            case SpiceProto.MSG_DISPLAY_DRAW_INVERS:
                fillRectClipped(dst, base.box, base.clip, mask, 0, SpiceProto.ROPD_OP_INVERS, false);
                break;
            case SpiceProto.MSG_DISPLAY_COPY_BITS:
                copyBits(dst, base, d.srcX, d.srcY);
                break;
            default:
                break;
        }
    }

    /** Draws one opaque video frame. */
    void frame(DisplayState.Surface dst, Rect dest, ClipList clip, int[] argb, int w, int h, Rect srcArea) {
        blitClipped(dst, dest, clip, null, argb, w, h, srcArea,
                SpiceProto.ROPD_OP_PUT, false, false, false, 255, false, 0);
    }

    void flipArrayTopDown(int[] argb, int w, int h) {
        if (flipRowScratch == null || flipRowScratch.length < w) {
            flipRowScratch = new int[w];
        }
        int half = h / 2;
        for (int y = 0; y < half; y++) {
            int top = y * w;
            int bot = (h - 1 - y) * w;
            System.arraycopy(argb, top, flipRowScratch, 0, w);
            System.arraycopy(argb, bot, argb, top, w);
            System.arraycopy(flipRowScratch, 0, argb, bot, w);
        }
    }

    private void fillRectClipped(
            DisplayState.Surface dst, Rect box, ClipList clip, Mask mask,
            int color, int rop, boolean srcIsBrush) {
        Rect surfR = new Rect(0, 0, dst.height, dst.width);
        Rect baseR = box.intersect(surfR);
        if (baseR.isEmpty()) return;

        boolean noMask = (mask == null);
        int invFlags = SpiceProto.ROPD_INVERS_DEST | SpiceProto.ROPD_INVERS_SRC
                | SpiceProto.ROPD_INVERS_BRUSH | SpiceProto.ROPD_INVERS_RES;
        boolean fastFill = noMask && ((rop & invFlags) == 0)
                && (rop == SpiceProto.ROPD_OP_PUT
                    || rop == SpiceProto.ROPD_OP_BLACKNESS
                    || rop == SpiceProto.ROPD_OP_WHITENESS);
        int fillPx = fastFill ? applyRopPx(0, color, rop, srcIsBrush) : 0;

        int nClips = (clip != null && clip.hasClip) ? clip.rects.length : 1;
        for (int ci = 0; ci < nClips; ci++) {
            Rect cr = (clip != null && clip.hasClip) ? baseR.intersect(clip.rects[ci]) : baseR;
            if (cr.isEmpty()) continue;
            if (fastFill) {
                for (int y = cr.top; y < cr.bottom; y++) {
                    int row = y * dst.width;
                    Arrays.fill(dst.pixels, row + cr.left, row + cr.right, fillPx);
                }
            } else {
                for (int y = cr.top; y < cr.bottom; y++) {
                    int row = y * dst.width;
                    for (int x = cr.left; x < cr.right; x++) {
                        if (!maskAllows(mask, box, x, y)) continue;
                        dst.pixels[row + x] = applyRopPx(dst.pixels[row + x], color, rop, srcIsBrush);
                    }
                }
            }
            damage.add(dst, cr);
        }
    }

    private void blitClipped(
            DisplayState.Surface dst, Rect box, ClipList clip, Mask mask,
            int[] srcArgb, int srcW, int srcH, Rect srcArea,
            int rop, boolean alphaBlend, boolean srcHasAlpha, boolean destHasAlpha,
            int globalAlpha, boolean hasColorKey, int transparentRgb) {
        Rect surfR = new Rect(0, 0, dst.height, dst.width);
        Rect baseR = box.intersect(surfR);
        if (baseR.isEmpty()) return;

        long boxW = (long) box.right - box.left;
        long boxH = (long) box.bottom - box.top;
        long saW = (long) srcArea.right - srcArea.left;
        long saH = (long) srcArea.bottom - srcArea.top;
        if (boxW <= 0L || boxH <= 0L || saW <= 0L || saH <= 0L) return;

        int[] srcView = (srcArgb == dst.pixels) ? srcArgb.clone() : srcArgb;
        int[] dstPixels = dst.pixels;
        int dstW = dst.width;
        boolean noMask = (mask == null);
        boolean oneToOne = (boxW == saW && boxH == saH);
        int nClips = (clip != null && clip.hasClip) ? clip.rects.length : 1;

        if (!hasColorKey && !alphaBlend && rop == SpiceProto.ROPD_OP_PUT && noMask && oneToOne) {
            for (int ci = 0; ci < nClips; ci++) {
                Rect cr = (clip != null && clip.hasClip) ? baseR.intersect(clip.rects[ci]) : baseR;
                if (cr.isEmpty()) continue;
                /* Server coordinates: the shift and the sums need more than 32 bits. */
                long dy = (long) srcArea.top - box.top;
                long dx = (long) srcArea.left - box.left;
                long ys = Math.max(cr.top, -dy);
                long xs = Math.max(cr.left, -dx);
                long ye = Math.min(cr.bottom, srcH - dy);
                long xe = Math.min(cr.right, srcW - dx);
                if (xs >= xe || ys >= ye) continue;
                int copyW = (int) (xe - xs);
                int rows = (int) (ye - ys);
                int sOff = (int) ((ys + dy) * srcW + xs + dx);
                int dOff = (int) (ys * dstW + xs);
                for (int r = 0; r < rows; r++, sOff += srcW, dOff += dstW) {
                    if (!srcHasAlpha) {
                        System.arraycopy(srcView, sOff, dstPixels, dOff, copyW);
                    } else {
                        for (int i = 0; i < copyW; i++) {
                            dstPixels[dOff + i] = srcView[sOff + i] | 0xFF000000;
                        }
                    }
                }
                damage.add(dst, cr);
            }
            return;
        }

        int keyRgb = transparentRgb & 0x00FFFFFF;
        for (int ci = 0; ci < nClips; ci++) {
            Rect cr = (clip != null && clip.hasClip) ? baseR.intersect(clip.rects[ci]) : baseR;
            if (cr.isEmpty()) continue;
            int cw = cr.right - cr.left;
            int[] sxMap = null;
            if (!oneToOne) {
                if (sxMapScratch == null || sxMapScratch.length < cw) {
                    sxMapScratch = new int[cw];
                }
                sxMap = sxMapScratch;
                for (int i = 0; i < cw; i++) {
                    long dx = (long) (cr.left + i) - box.left;
                    if (dx < 0L) {
                        sxMap[i] = -1;
                    } else {
                        long sx = srcArea.left + (dx * saW) / boxW;
                        sxMap[i] = (sx < 0L || sx >= srcW) ? -1 : (int) sx;
                    }
                }
            }
            for (int y = cr.top; y < cr.bottom; y++) {
                long dy = (long) y - box.top;
                if (dy < 0L) continue;
                long sy = oneToOne ? (srcArea.top + dy) : (srcArea.top + (dy * saH) / boxH);
                if (sy < 0L || sy >= srcH) continue;
                int drow = y * dstW;
                int srow = ((int) sy) * srcW;

                for (int i = 0; i < cw; i++) {
                    int x = cr.left + i;
                    if (!noMask && !maskAllows(mask, box, x, y)) continue;
                    int sx;
                    if (oneToOne) {
                        long dx = (long) x - box.left;
                        if (dx < 0L) continue;
                        long sxL = srcArea.left + dx;
                        if (sxL < 0L || sxL >= srcW) continue;
                        sx = (int) sxL;
                    } else {
                        sx = sxMap[i];
                        if (sx < 0) continue;
                    }
                    int spx = srcView[srow + sx];

                    if (hasColorKey) {
                        if ((spx & 0x00FFFFFF) == keyRgb) continue;
                        dstPixels[drow + x] = spx | 0xFF000000;
                    } else if (alphaBlend) {
                        int dpx = dstPixels[drow + x];
                        int sa = (spx >>> 24) & 0xFF;
                        int sr = (spx >>> 16) & 0xFF;
                        int sg = (spx >>> 8) & 0xFF;
                        int sb = spx & 0xFF;
                        int da = (dpx >>> 24) & 0xFF;
                        int dr = (dpx >>> 16) & 0xFF;
                        int dg = (dpx >>> 8) & 0xFF;
                        int db = dpx & 0xFF;
                        int outA, outR, outG, outB;
                        if (srcHasAlpha) {
                            int effA = (sa * globalAlpha) / 255;
                            int inv = 255 - effA;
                            outR = Math.min(255, (sr * globalAlpha) / 255 + (dr * inv) / 255);
                            outG = Math.min(255, (sg * globalAlpha) / 255 + (dg * inv) / 255);
                            outB = Math.min(255, (sb * globalAlpha) / 255 + (db * inv) / 255);
                            outA = destHasAlpha ? Math.min(255, effA + (da * inv) / 255) : 0xFF;
                        } else {
                            int inv = 255 - globalAlpha;
                            outR = (sr * globalAlpha + dr * inv) / 255;
                            outG = (sg * globalAlpha + dg * inv) / 255;
                            outB = (sb * globalAlpha + db * inv) / 255;
                            outA = destHasAlpha ? Math.min(255, globalAlpha + (da * inv) / 255) : 0xFF;
                        }
                        dstPixels[drow + x] = (outA << 24) | (outR << 16) | (outG << 8) | outB;
                    } else if (rop == SpiceProto.ROPD_OP_PUT) {
                        dstPixels[drow + x] = spx | 0xFF000000;
                    } else {
                        dstPixels[drow + x] = applyRopPx(dstPixels[drow + x], spx, rop, false);
                    }
                }
            }
            damage.add(dst, cr);
        }
    }

    private void applyDrawOpaque(
            DisplayState.Surface dst, DisplayBase base, Rect srcArea, Brush brush, int rop,
            Mask mask, Image src, Image pat) {
        int[] srcView = (src.pixels == dst.pixels) ? src.pixels.clone() : src.pixels;
        int[] patView = (pat != null && pat.pixels == dst.pixels) ? pat.pixels.clone() : (pat != null ? pat.pixels : null);

        long boxW = (long) base.box.right - base.box.left;
        long boxH = (long) base.box.bottom - base.box.top;
        long saW = (long) srcArea.right - srcArea.left;
        long saH = (long) srcArea.bottom - srcArea.top;
        if (boxW <= 0L || boxH <= 0L || saW <= 0L || saH <= 0L || src.w <= 0 || src.h <= 0) {
            return;
        }
        Rect surfR = new Rect(0, 0, dst.height, dst.width);
        Rect baseR = base.box.intersect(surfR);
        int nClips = base.clip.hasClip ? base.clip.rects.length : 1;
        for (int ci = 0; ci < nClips; ci++) {
            Rect cr = base.clip.hasClip ? baseR.intersect(base.clip.rects[ci]) : baseR;
            if (cr.isEmpty()) continue;
            for (int y = cr.top; y < cr.bottom; y++) {
                long dy = (long) y - base.box.top;
                if (dy < 0L) continue;
                long sy = srcArea.top + (dy * saH) / boxH;
                if (sy < 0L || sy >= src.h) continue;
                int drow = y * dst.width;
                int srow = ((int) sy) * src.w;
                int prow = 0;
                if (patView != null && pat.w > 0 && pat.h > 0) {
                    long pyS = ((long) y - brush.patY) % pat.h;
                    if (pyS < 0L) pyS += pat.h;
                    prow = ((int) pyS) * pat.w;
                }
                for (int x = cr.left; x < cr.right; x++) {
                    if (!maskAllows(mask, base.box, x, y)) continue;
                    long dx = (long) x - base.box.left;
                    if (dx < 0L) continue;
                    long sx = srcArea.left + (dx * saW) / boxW;
                    if (sx < 0L || sx >= src.w) continue;
                    int spx = srcView[srow + (int) sx];
                    int bpx = 0;
                    if (brush.type == SpiceProto.BRUSH_SOLID) {
                        bpx = brush.color;
                    } else if (patView != null) {
                        long pxS = ((long) x - brush.patX) % pat.w;
                        if (pxS < 0L) pxS += pat.w;
                        bpx = patView[prow + (int) pxS];
                    }
                    dst.pixels[drow + x] = applyOpaqueRopPx(spx, bpx, rop);
                }
            }
            damage.add(dst, cr);
        }
    }

    private void applyDrawFill(
            DisplayState.Surface dst, DisplayBase base, Brush brush, int rop, Mask mask, Image pat) {
        if (brush.type == SpiceProto.BRUSH_SOLID || brush.type == SpiceProto.BRUSH_NONE) {
            int col = (brush.type == SpiceProto.BRUSH_SOLID) ? brush.color : 0;
            fillRectClipped(dst, base.box, base.clip, mask, col, rop, true);
        } else if (brush.type == SpiceProto.BRUSH_PATTERN && pat != null && pat.w > 0 && pat.h > 0) {
            int[] patView = (pat.pixels == dst.pixels) ? pat.pixels.clone() : pat.pixels;
            Rect surfR = new Rect(0, 0, dst.height, dst.width);
            Rect baseR = base.box.intersect(surfR);
            int nClips = base.clip.hasClip ? base.clip.rects.length : 1;
            for (int ci = 0; ci < nClips; ci++) {
                Rect cr = base.clip.hasClip ? baseR.intersect(base.clip.rects[ci]) : baseR;
                if (cr.isEmpty()) continue;
                for (int y = cr.top; y < cr.bottom; y++) {
                    long pyS = ((long) y - brush.patY) % pat.h;
                    if (pyS < 0L) pyS += pat.h;
                    int drow = y * dst.width;
                    int prow = ((int) pyS) * pat.w;
                    for (int x = cr.left; x < cr.right; x++) {
                        if (!maskAllows(mask, base.box, x, y)) continue;
                        long pxS = ((long) x - brush.patX) % pat.w;
                        if (pxS < 0L) pxS += pat.w;
                        int c = patView[prow + (int) pxS];
                        dst.pixels[drow + x] = applyRopPx(dst.pixels[drow + x], c, rop, true);
                    }
                }
                damage.add(dst, cr);
            }
        }
    }

    private void copyBits(DisplayState.Surface dst, DisplayBase base, int srcX, int srcY) {
        Rect surfR = new Rect(0, 0, dst.height, dst.width);
        Rect r = base.box.intersect(surfR);
        if (r.isEmpty()) return;

        long dx = (long) base.box.left - srcX;
        long dy = (long) base.box.top - srcY;
        long dl = r.left;
        long dt = r.top;
        long dr = r.right;
        long db = r.bottom;

        if (dl - dx < 0L) dl = dx;
        if (dt - dy < 0L) dt = dy;
        long srcLimR = dx + dst.width;
        long srcLimB = dy + dst.height;
        if (dr > srcLimR) dr = srcLimR;
        if (db > srcLimB) db = srcLimB;
        if (dl < 0L) dl = 0L;
        if (dt < 0L) dt = 0L;
        if (dr > dst.width) dr = dst.width;
        if (db > dst.height) db = dst.height;
        if (dl >= dr || dt >= db) return;

        Rect clamped = new Rect((int) dt, (int) dl, (int) db, (int) dr);
        boolean topToBottom = (dy <= 0L);
        int nClips = base.clip.hasClip ? base.clip.rects.length : 1;
        int[] srcBase = (base.clip.hasClip && nClips > 1 && (dx != 0L || dy != 0L))
                ? dst.pixels.clone() : dst.pixels;

        for (int ci = 0; ci < nClips; ci++) {
            Rect cr = base.clip.hasClip ? clamped.intersect(base.clip.rects[ci]) : clamped;
            if (cr.isEmpty()) continue;
            int w = cr.right - cr.left;
            int h = cr.bottom - cr.top;
            for (int i = 0; i < h; i++) {
                int y = topToBottom ? (cr.top + i) : (cr.bottom - 1 - i);
                int sy = (int) (y - dy);
                int dstOff = y * dst.width + cr.left;
                int srcOff = sy * dst.width + (int) (cr.left - dx);
                System.arraycopy(srcBase, srcOff, dst.pixels, dstOff, w);
            }
            damage.add(dst, cr);
        }
    }

    private static boolean maskAllows(Mask m, Rect box, int x, int y) {
        if (m == null) return true;
        long mx = ((long) x - box.left) + m.posX;
        long my = ((long) y - box.top) + m.posY;
        if (mx < 0L || my < 0L || mx >= m.w || my >= m.h) return false;
        int px = m.pixels[(int) (my * m.w + mx)];
        boolean bit = (px & 0x00FFFFFF) != 0;
        return m.invers ? !bit : bit;
    }

    private static int applyRopPx(int dstPx, int srcPx, int rop, boolean srcIsBrush) {
        int invFlag = srcIsBrush ? SpiceProto.ROPD_INVERS_BRUSH : SpiceProto.ROPD_INVERS_SRC;
        int s = ((rop & invFlag) != 0) ? ~srcPx : srcPx;
        int d = ((rop & SpiceProto.ROPD_INVERS_DEST) != 0) ? ~dstPx : dstPx;
        int res = s;

        if ((rop & SpiceProto.ROPD_OP_BLACKNESS) != 0) res = 0x00000000;
        else if ((rop & SpiceProto.ROPD_OP_WHITENESS) != 0) res = 0x00FFFFFF;
        else if ((rop & SpiceProto.ROPD_OP_INVERS) != 0) res = ~d;
        else if ((rop & SpiceProto.ROPD_OP_OR) != 0) res = s | d;
        else if ((rop & SpiceProto.ROPD_OP_AND) != 0) res = s & d;
        else if ((rop & SpiceProto.ROPD_OP_XOR) != 0) res = s ^ d;

        if ((rop & SpiceProto.ROPD_INVERS_RES) != 0) res = ~res;
        return (res & 0x00FFFFFF) | 0xFF000000;
    }

    private static int applyOpaqueRopPx(int srcPx, int brushPx, int rop) {
        int s = ((rop & SpiceProto.ROPD_INVERS_SRC) != 0) ? ~srcPx : srcPx;
        int b = ((rop & SpiceProto.ROPD_INVERS_BRUSH) != 0) ? ~brushPx : brushPx;
        int res = s;

        if ((rop & SpiceProto.ROPD_OP_BLACKNESS) != 0) res = 0x00000000;
        else if ((rop & SpiceProto.ROPD_OP_WHITENESS) != 0) res = 0x00FFFFFF;
        else if ((rop & SpiceProto.ROPD_OP_INVERS) != 0) res = ~b;
        else if ((rop & SpiceProto.ROPD_OP_OR) != 0) res = s | b;
        else if ((rop & SpiceProto.ROPD_OP_AND) != 0) res = s & b;
        else if ((rop & SpiceProto.ROPD_OP_XOR) != 0) res = s ^ b;

        if ((rop & SpiceProto.ROPD_INVERS_RES) != 0) res = ~res;
        return (res & 0x00FFFFFF) | 0xFF000000;
    }
}
