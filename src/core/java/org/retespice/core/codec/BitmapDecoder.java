/* SPDX-License-Identifier: MIT */
package org.retespice.core.codec;

import org.retespice.core.proto.SpiceProto;

/**
 * Pure-Java SPICE_IMAGE_TYPE_BITMAP decoder outputting top-down 32-bit ARGB (0xAARRGGBB).
 * Exact port of rubraspice/src/codec/rs_img_bitmap.c.
 */
public final class BitmapDecoder {

    private BitmapDecoder() {}

    static int expand5to8(int v) {
        int s = v & 0x1F;
        return (s << 3) | (s >>> 2);
    }

    public static void decode(
            byte[] msg,
            int payloadOff,
            int expectedW,
            int expectedH,
            PaletteCache palCache,
            int[] outArgb,
            boolean[] outHasAlpha) throws CodecException {
        if (outHasAlpha != null && outHasAlpha.length > 0) {
            outHasAlpha[0] = false;
        }
        if (msg == null || outArgb == null || expectedW <= 0 || expectedH <= 0) {
            throw new CodecException(CodecException.INVALID_FORMAT, "invalid bitmap decode arguments");
        }
        if (expectedW > (Integer.MAX_VALUE / 4)) {
            throw new CodecException(CodecException.OVERFLOW, "bitmap width overflow");
        }
        long totalPx = ((long) expectedW) * ((long) expectedH);
        if (totalPx > outArgb.length) {
            throw new CodecException(CodecException.OUT_OF_BOUNDS, "bitmap output buffer too small");
        }

        /* SpiceBitmap fixed header: format(1), flags(1), x(4), y(4), stride(4) = 14 bytes */
        if (payloadOff < 0 || payloadOff > msg.length || msg.length - payloadOff < 14) {
            throw new CodecException(CodecException.INVALID_FORMAT, "truncated bitmap header");
        }
        int pos = payloadOff;
        int fmt = msg[pos] & 0xFF;
        int flags = msg[pos + 1] & 0xFF;
        long bw = SpiceProto.getU32LE(msg, pos + 2);
        long bh = SpiceProto.getU32LE(msg, pos + 6);
        long stride = SpiceProto.getU32LE(msg, pos + 10);
        pos += 14;

        if (bw != expectedW || bh != expectedH || stride == 0L) {
            throw new CodecException(CodecException.INVALID_FORMAT, "bitmap dimension or stride mismatch");
        }

        int[] paletteEnts = new int[256];
        int numPal = 0;
        if ((flags & SpiceProto.BITMAP_FLAG_PAL_FROM_CACHE) != 0) {
            if (palCache == null) {
                throw new CodecException(CodecException.UNSUPPORTED, "palette cache unavailable");
            }
            if (msg.length - pos < 8) {
                throw new CodecException(CodecException.INVALID_FORMAT, "truncated palette cache id");
            }
            long palId = SpiceProto.getU64LE(msg, pos);
            pos += 8;
            PaletteCache.Entry pe = palCache.find(palId);
            if (pe == null) {
                throw new CodecException(CodecException.NOT_FOUND, "palette not found in cache");
            }
            numPal = pe.numEnts;
            if (numPal > 0) {
                System.arraycopy(pe.ents, 0, paletteEnts, 0, numPal);
            }
        } else {
            if (msg.length - pos < 4) {
                throw new CodecException(CodecException.INVALID_FORMAT, "truncated palette offset");
            }
            long palOff = SpiceProto.getU32LE(msg, pos);
            pos += 4;
            if (palOff != 0L) {
                if (palOff > msg.length || msg.length - palOff < 10L) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "invalid palette offset");
                }
                int po = (int) palOff;
                long palUnique = SpiceProto.getU64LE(msg, po);
                numPal = SpiceProto.getU16LE(msg, po + 8);
                if (numPal > 256) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "palette exceeds 256 entries");
                }
                long palBytes = ((long) numPal) * 4L;
                if (msg.length - (po + 10) < palBytes) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "truncated palette entries");
                }
                for (int i = 0; i < numPal; i++) {
                    paletteEnts[i] = SpiceProto.getI32LE(msg, po + 10 + i * 4);
                }
                if ((flags & SpiceProto.BITMAP_FLAG_PAL_CACHE_ME) != 0 && palCache != null) {
                    palCache.put(palUnique, paletteEnts, numPal);
                }
            }
        }

        /* Inline pixel data starts immediately after palette reference */
        int srcOff = pos;
        long srcBytes = stride * bh;
        if (srcBytes > Integer.MAX_VALUE || srcOff > msg.length || msg.length - srcOff < srcBytes) {
            throw new CodecException(CodecException.INVALID_FORMAT, "truncated bitmap pixel data");
        }

        long minRow;
        switch (fmt) {
            case SpiceProto.BITMAP_FMT_32BIT:
            case SpiceProto.BITMAP_FMT_RGBA:
                minRow = bw * 4L;
                break;
            case SpiceProto.BITMAP_FMT_24BIT:
                minRow = bw * 3L;
                break;
            case SpiceProto.BITMAP_FMT_16BIT:
                minRow = bw * 2L;
                break;
            case SpiceProto.BITMAP_FMT_8BIT:
            case SpiceProto.BITMAP_FMT_8BIT_A:
                minRow = bw;
                break;
            case SpiceProto.BITMAP_FMT_4BIT_LE:
            case SpiceProto.BITMAP_FMT_4BIT_BE:
                minRow = (bw + 1L) / 2L;
                break;
            case SpiceProto.BITMAP_FMT_1BIT_LE:
            case SpiceProto.BITMAP_FMT_1BIT_BE:
                minRow = (bw + 7L) / 8L;
                break;
            default:
                throw new CodecException(CodecException.UNSUPPORTED, "unsupported bitmap format: " + fmt);
        }
        if (stride < minRow) {
            throw new CodecException(CodecException.INVALID_FORMAT, "bitmap stride smaller than row width");
        }

        int strideI = (int) stride;
        int w = expectedW;
        int h = expectedH;
        boolean topDown = (flags & SpiceProto.BITMAP_FLAG_TOP_DOWN) != 0;

        for (int y = 0; y < h; y++) {
            int dstY = topDown ? y : (h - 1 - y);
            int srow = srcOff + y * strideI;
            int drow = dstY * w;

            switch (fmt) {
                case SpiceProto.BITMAP_FMT_32BIT:
                    for (int x = 0; x < w; x++) {
                        outArgb[drow + x] = SpiceProto.getI32LE(msg, srow + x * 4) | 0xFF000000;
                    }
                    break;
                case SpiceProto.BITMAP_FMT_RGBA:
                    for (int x = 0; x < w; x++) {
                        outArgb[drow + x] = SpiceProto.getI32LE(msg, srow + x * 4);
                    }
                    break;
                case SpiceProto.BITMAP_FMT_24BIT:
                    for (int x = 0; x < w; x++) {
                        int p = srow + x * 3;
                        int b = msg[p] & 0xFF;
                        int g = msg[p + 1] & 0xFF;
                        int r = msg[p + 2] & 0xFF;
                        outArgb[drow + x] = 0xFF000000 | (r << 16) | (g << 8) | b;
                    }
                    break;
                case SpiceProto.BITMAP_FMT_16BIT:
                    for (int x = 0; x < w; x++) {
                        int px = SpiceProto.getU16LE(msg, srow + x * 2);
                        int b = expand5to8(px);
                        int g = expand5to8(px >>> 5);
                        int r = expand5to8(px >>> 10);
                        outArgb[drow + x] = 0xFF000000 | (r << 16) | (g << 8) | b;
                    }
                    break;
                case SpiceProto.BITMAP_FMT_8BIT:
                    for (int x = 0; x < w; x++) {
                        int idx = msg[srow + x] & 0xFF;
                        int c = (idx < numPal) ? paletteEnts[idx] : 0;
                        outArgb[drow + x] = c | 0xFF000000;
                    }
                    break;
                case SpiceProto.BITMAP_FMT_8BIT_A:
                    for (int x = 0; x < w; x++) {
                        int a = msg[srow + x] & 0xFF;
                        outArgb[drow + x] = (a << 24) | (a << 16) | (a << 8) | a;
                    }
                    break;
                case SpiceProto.BITMAP_FMT_4BIT_LE:
                case SpiceProto.BITMAP_FMT_4BIT_BE:
                    for (int x = 0; x < w; x++) {
                        int by = msg[srow + (x >>> 1)] & 0xFF;
                        int idx = (fmt == SpiceProto.BITMAP_FMT_4BIT_BE)
                                ? (((x & 1) == 0) ? (by >>> 4) : (by & 0x0F))
                                : (((x & 1) == 0) ? (by & 0x0F) : (by >>> 4));
                        int c = (idx < numPal) ? paletteEnts[idx] : 0;
                        outArgb[drow + x] = c | 0xFF000000;
                    }
                    break;
                case SpiceProto.BITMAP_FMT_1BIT_LE:
                case SpiceProto.BITMAP_FMT_1BIT_BE:
                    for (int x = 0; x < w; x++) {
                        int by = msg[srow + (x >>> 3)] & 0xFF;
                        int bit = (fmt == SpiceProto.BITMAP_FMT_1BIT_BE)
                                ? ((by >>> (7 - (x & 7))) & 1)
                                : ((by >>> (x & 7)) & 1);
                        int c = (bit < numPal) ? paletteEnts[bit] : (bit != 0 ? 0xFFFFFFFF : 0xFF000000);
                        outArgb[drow + x] = c | 0xFF000000;
                    }
                    break;
                default:
                    throw new CodecException(CodecException.UNSUPPORTED, "unsupported bitmap format: " + fmt);
            }
        }

        if (outHasAlpha != null && outHasAlpha.length > 0) {
            outHasAlpha[0] = (fmt == SpiceProto.BITMAP_FMT_RGBA || fmt == SpiceProto.BITMAP_FMT_8BIT_A);
        }
    }
}
