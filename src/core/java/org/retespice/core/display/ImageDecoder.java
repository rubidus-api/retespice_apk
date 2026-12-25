/* SPDX-License-Identifier: MIT */
package org.retespice.core.display;

import org.retespice.core.codec.BitmapDecoder;
import org.retespice.core.codec.CodecException;
import org.retespice.core.codec.GlzDict;
import org.retespice.core.codec.LzDecoder;
import org.retespice.core.codec.PaletteCache;
import org.retespice.core.codec.QuicDecoder;
import org.retespice.core.proto.SpiceProto;

/**
 * Turns the images inside draw messages into pixels, with the caches the server relies on. Used by
 * the display thread alone and without DisplayState.lock, so a large image does not stop the screen.
 */
final class ImageDecoder {

    /** Pixels of an image. They can belong to a surface, the cache or the scratch buffer. */
    static final class Image {
        final int[] pixels;
        final int w;
        final int h;
        final boolean hasAlpha;
        /** The pixels are a surface of the server. */
        final boolean surface;

        Image(int[] pixels, int w, int h, boolean hasAlpha, boolean surface) {
            this.surface = surface;
            this.pixels = pixels;
            this.w = w;
            this.h = h;
            this.hasAlpha = hasAlpha;
        }
    }

    private final DisplayState state;
    private final DisplayState.DisplayStats stats;
    final PixmapCache cache;
    final PaletteCache palCache = new PaletteCache();
    private final GlzDict glzDict;
    private volatile int glzCountSnap;
    private int[] scratch;

    ImageDecoder(DisplayState state, DisplayBudget budget) {
        this.state = state;
        this.stats = state.stats;
        this.cache = new PixmapCache(budget.pixmapCacheBytes);
        this.glzDict = new GlzDict(budget.glzDictBytes);
    }

    int glzCount() { return glzCountSnap; }
    int scratchPixels() { return scratch == null ? 0 : scratch.length; }
    void dropScratch() { scratch = null; }

    void clear() {
        cache.clear();
        palCache.clear();
        glzDict.reset();
        glzCountSnap = 0;
    }

    /** Null when the draw has no mask. */
    Blitter.Mask decodeMask(byte[] msg, DrawParser.QMask qm) throws CodecException {
        if (qm == null || qm.bitmapOff == 0L) return null;
        return new Blitter.Mask(decode(msg, qm.bitmapOff, false), qm);
    }

    /** With allowScratch the pixels are valid only until the next call that allows it. */
    Image decode(byte[] msg, long imgOffL, boolean allowScratch) throws CodecException {
        if (imgOffL < 0L || imgOffL > msg.length || msg.length - imgOffL < 18L) {
            throw new CodecException(CodecException.INVALID_FORMAT, "image descriptor out of bounds");
        }
        int imgOff = (int) imgOffL;
        long imgId = SpiceProto.getU64LE(msg, imgOff);
        int imgType = msg[imgOff + 8] & 0xFF;
        int imgFlags = msg[imgOff + 9] & 0xFF;
        long wU = SpiceProto.getU32LE(msg, imgOff + 10);
        long hU = SpiceProto.getU32LE(msg, imgOff + 14);
        int payloadOff = imgOff + 18;

        if (imgType == SpiceProto.IMAGE_TYPE_FROM_CACHE
                || imgType == SpiceProto.IMAGE_TYPE_FROM_CACHE_LOSSLESS) {
            PixmapCache.Entry ent = cache.get(imgId);
            if (ent == null) {
                throw new CodecException(CodecException.NOT_FOUND, "pixmap cache miss id=" + imgId);
            }
            synchronized (state.lock) { stats.countImage(imgType); }
            return new Image(ent.pixels, ent.width, ent.height, ent.hasAlpha, false);
        }

        if (imgType == SpiceProto.IMAGE_TYPE_SURFACE) {
            if (msg.length - payloadOff < 4) {
                throw new CodecException(CodecException.INVALID_FORMAT, "IMAGE_TYPE_SURFACE truncated");
            }
            int sid = SpiceProto.getI32LE(msg, payloadOff);
            DisplayState.Surface s;
            synchronized (state.lock) { s = state.findSurface(sid); }
            if (s == null || s.pixels == null) {
                throw new CodecException(CodecException.NOT_FOUND, "source surface not found: " + sid);
            }
            return new Image(s.pixels, s.width, s.height, s.format == SpiceProto.SURFACE_FMT_32_ARGB, true);
        }

        if (wU <= 0L || hU <= 0L || wU > (Integer.MAX_VALUE / 4) || hU > Integer.MAX_VALUE) {
            throw new CodecException(CodecException.INVALID_FORMAT, "invalid image dimensions");
        }
        long pxBytes = wU * hU * 4L;
        if (pxBytes > state.budget().maxSurfaceBytes) {
            throw new CodecException(CodecException.OVERFLOW, "image exceeds surface budget");
        }
        int w = (int) wU;
        int h = (int) hU;
        int needPx = w * h;
        int[] pixels;
        if (allowScratch) {
            if (scratch == null || scratch.length < needPx) {
                scratch = new int[needPx];
            }
            pixels = scratch;
        } else {
            pixels = new int[needPx];
        }
        boolean[] hasAlpha = new boolean[1];

        synchronized (state.lock) { stats.countImage(imgType); }
        try {
            switch (imgType) {
                case SpiceProto.IMAGE_TYPE_BITMAP:
                    BitmapDecoder.decode(msg, payloadOff, w, h, palCache, pixels, hasAlpha);
                    break;
                case SpiceProto.IMAGE_TYPE_QUIC: {
                    if (msg.length - payloadOff < 4) {
                        throw new CodecException(CodecException.INVALID_FORMAT, "truncated QUIC size");
                    }
                    long qsize = SpiceProto.getU32LE(msg, payloadOff);
                    if (msg.length - payloadOff - 4 < qsize) {
                        throw new CodecException(CodecException.INVALID_FORMAT, "truncated QUIC payload");
                    }
                    QuicDecoder.decode(msg, payloadOff + 4, (int) qsize, w, h, pixels, hasAlpha);
                    break;
                }
                case SpiceProto.IMAGE_TYPE_LZ_RGB:
                case SpiceProto.IMAGE_TYPE_LZ_PLT:
                    LzDecoder.decodeLz(imgType, imgId, msg, payloadOff, w, h, null, palCache, pixels, hasAlpha);
                    break;
                case SpiceProto.IMAGE_TYPE_GLZ_RGB:
                case SpiceProto.IMAGE_TYPE_ZLIB_GLZ_RGB:
                    LzDecoder.decodeLz(imgType, imgId, msg, payloadOff, w, h, glzDict, palCache, pixels, hasAlpha);
                    break;
                case SpiceProto.IMAGE_TYPE_LZ4: {
                    if (msg.length - payloadOff < 4) {
                        throw new CodecException(CodecException.INVALID_FORMAT, "truncated LZ4 size");
                    }
                    long dsize = SpiceProto.getU32LE(msg, payloadOff);
                    if (msg.length - payloadOff - 4 < dsize) {
                        throw new CodecException(CodecException.INVALID_FORMAT, "truncated LZ4 payload");
                    }
                    LzDecoder.decodeLz4(msg, payloadOff + 4, (int) dsize, w, h, pixels, hasAlpha);
                    break;
                }
                case SpiceProto.IMAGE_TYPE_JPEG:
                case SpiceProto.IMAGE_TYPE_JPEG_ALPHA: {
                    int hdrBytes = (imgType == SpiceProto.IMAGE_TYPE_JPEG_ALPHA) ? 9 : 4;
                    if (msg.length - payloadOff < hdrBytes) {
                        throw new CodecException(CodecException.INVALID_FORMAT, "truncated JPEG header");
                    }
                    int jflags = 0;
                    long jsize;
                    long dataSize = 0L;
                    int joff = payloadOff + hdrBytes;
                    if (imgType == SpiceProto.IMAGE_TYPE_JPEG_ALPHA) {
                        jflags = msg[payloadOff] & 0xFF;
                        jsize = SpiceProto.getU32LE(msg, payloadOff + 1);
                        dataSize = SpiceProto.getU32LE(msg, payloadOff + 5);
                        if (msg.length - joff < dataSize || dataSize <= jsize) {
                            throw new CodecException(CodecException.INVALID_FORMAT, "invalid JPEG_ALPHA sizes");
                        }
                    } else {
                        jsize = SpiceProto.getU32LE(msg, payloadOff);
                        if (msg.length - joff < jsize) {
                            throw new CodecException(CodecException.INVALID_FORMAT, "truncated JPEG data");
                        }
                    }
                    DisplayState.JpegDecoder jpeg = state.jpegDecoder;
                    if (jpeg == null) {
                        throw new CodecException(CodecException.UNSUPPORTED, "no JPEG decoder installed");
                    }
                    if (!jpeg.decode(msg, joff, (int) jsize, w, h, pixels)) {
                        throw new CodecException(CodecException.INVALID_FORMAT, "JPEG decode failed");
                    }
                    if (imgType == SpiceProto.IMAGE_TYPE_JPEG_ALPHA) {
                        LzDecoder.decodeLzAlpha(
                                msg, joff + (int) jsize, (int) (dataSize - jsize),
                                w, h, (jflags & 1) != 0, pixels);
                        hasAlpha[0] = true;
                    }
                    break;
                }
                default:
                    throw new CodecException(CodecException.UNSUPPORTED, "unsupported image type: " + imgType);
            }
        } catch (CodecException ex) {
            synchronized (state.lock) { stats.lastErrorImgType = imgType; }
            throw ex;
        }

        if ((imgFlags & (SpiceProto.IMAGE_FLAG_CACHE_ME | SpiceProto.IMAGE_FLAG_CACHE_REPLACE_ME)) != 0) {
            cache.put(imgId, w, h, pixels, hasAlpha[0]);
        }
        glzCountSnap = glzDict.size();
        return new Image(pixels, w, h, hasAlpha[0], false);
    }
}
