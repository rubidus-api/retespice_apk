/* SPDX-License-Identifier: MIT */
package org.retespice.core.codec;

import java.util.Arrays;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

import org.retespice.core.proto.SpiceProto;

/**
 * Pure-Java SPICE LZ_RGB, LZ_PLT, GLZ_RGB, ZLIB_GLZ_RGB, LZ_ALPHA, and LZ4 decoders.
 * Outputs top-down 32-bit ARGB (0xAARRGGBB).
 * Exact port of rubraspice/src/codec/rs_img_lz.c.
 */
public final class LzDecoder {

    private static final int LZ_MAGIC_LE = 0x4C5A2020; /* wire bytes "  ZL" */
    private static final long HARD_CAP_BYTES = 64L * 1024L * 1024L;

    private static final int LZ_TYPE_PLT1_LE = 1;
    private static final int LZ_TYPE_PLT1_BE = 2;
    private static final int LZ_TYPE_PLT4_LE = 3;
    private static final int LZ_TYPE_PLT4_BE = 4;
    private static final int LZ_TYPE_PLT8 = 5;
    private static final int LZ_TYPE_RGB16 = 6;
    private static final int LZ_TYPE_RGB24 = 7;
    private static final int LZ_TYPE_RGB32 = 8;
    private static final int LZ_TYPE_RGBA = 9;
    private static final int LZ_TYPE_XXXA = 10;
    private static final int LZ_TYPE_A8 = 11;

    private LzDecoder() {}

    static void flipTopDown(int[] argb, int w, int h) {
        if (h <= 1 || w <= 0) return;
        int half = h / 2;
        int[] row = new int[w];
        for (int y = 0; y < half; y++) {
            int top = y * w;
            int bot = (h - 1 - y) * w;
            System.arraycopy(argb, top, row, 0, w);
            System.arraycopy(argb, bot, argb, top, w);
            System.arraycopy(row, 0, argb, bot, w);
        }
    }

    private static void flipAlphaTopDown(int[] argb, int w, int h) {
        if (h <= 1) return;
        int half = h / 2;
        for (int y = 0; y < half; y++) {
            int top = y * w;
            int bot = (h - 1 - y) * w;
            for (int x = 0; x < w; x++) {
                int tp = argb[top + x];
                int bp = argb[bot + x];
                argb[top + x] = (tp & 0x00FFFFFF) | (bp & 0xFF000000);
                argb[bot + x] = (bp & 0x00FFFFFF) | (tp & 0xFF000000);
            }
        }
    }

    private static int expand5to8(int v) {
        int s = v & 0x1F;
        return (s << 3) | (s >>> 2);
    }

    private static void validateDims(int w, int h, int[] outArgb) throws CodecException {
        if (w <= 0 || h <= 0) {
            throw new CodecException(CodecException.INVALID_FORMAT, "invalid image dimensions");
        }
        if (w > (Integer.MAX_VALUE / 4)) {
            throw new CodecException(CodecException.OVERFLOW, "image width overflow");
        }
        long px = ((long) w) * ((long) h);
        if (px > outArgb.length) {
            throw new CodecException(CodecException.OUT_OF_BOUNDS, "output buffer too small");
        }
    }

    public static void decodeLz(
            int imageType,
            long imageId,
            byte[] msg,
            int payloadOff,
            int expectedW,
            int expectedH,
            GlzDict glzDict,
            PaletteCache palCache,
            int[] outArgb,
            boolean[] outHasAlpha) throws CodecException {
        if (outHasAlpha != null && outHasAlpha.length > 0) {
            outHasAlpha[0] = false;
        }
        if (msg == null || outArgb == null || payloadOff < 0 || payloadOff > msg.length) {
            throw new CodecException(CodecException.INVALID_FORMAT, "invalid LZ decode arguments");
        }
        int rem = msg.length - payloadOff;

        if (imageType == SpiceProto.IMAGE_TYPE_LZ_PLT) {
            decodeLzPlt(msg, payloadOff, expectedW, expectedH, palCache, outArgb);
            return;
        }
        if (imageType == SpiceProto.IMAGE_TYPE_LZ_RGB || imageType == SpiceProto.IMAGE_TYPE_GLZ_RGB) {
            if (rem < 4) {
                throw new CodecException(CodecException.INVALID_FORMAT, "truncated LZ data size");
            }
            long dsize = SpiceProto.getU32LE(msg, payloadOff);
            if (rem - 4 < dsize) {
                throw new CodecException(CodecException.INVALID_FORMAT, "truncated LZ blob");
            }
            decodeLzBlob(
                    imageType == SpiceProto.IMAGE_TYPE_GLZ_RGB,
                    imageId,
                    msg,
                    payloadOff + 4,
                    (int) dsize,
                    expectedW,
                    expectedH,
                    glzDict,
                    outArgb,
                    outHasAlpha);
            return;
        }
        if (imageType == SpiceProto.IMAGE_TYPE_ZLIB_GLZ_RGB) {
            if (rem < 8) {
                throw new CodecException(CodecException.INVALID_FORMAT, "truncated ZLIB_GLZ header");
            }
            if (expectedW <= 0 || expectedH <= 0 || expectedW > (Integer.MAX_VALUE / 4)) {
                throw new CodecException(CodecException.OVERFLOW, "ZLIB_GLZ dimensions overflow");
            }
            long pxBytes = ((long) expectedW) * ((long) expectedH) * 4L;
            long maxGlz = pxBytes + 4096L;
            if (maxGlz > HARD_CAP_BYTES) {
                maxGlz = HARD_CAP_BYTES;
            }
            long glzSize = SpiceProto.getU32LE(msg, payloadOff);
            long zlibSize = SpiceProto.getU32LE(msg, payloadOff + 4);
            if (glzSize < 33L || glzSize > maxGlz || rem - 8 < zlibSize) {
                throw new CodecException(CodecException.INVALID_FORMAT, "invalid ZLIB_GLZ sizes");
            }
            byte[] glzBuf = new byte[(int) glzSize];
            int written = inflateZlib(msg, payloadOff + 8, (int) zlibSize, glzBuf);
            decodeLzBlob(true, imageId, glzBuf, 0, written, expectedW, expectedH, glzDict, outArgb, outHasAlpha);
            return;
        }
        throw new CodecException(CodecException.UNSUPPORTED, "unsupported LZ image type: " + imageType);
    }

    private static int inflateZlib(byte[] src, int off, int len, byte[] dst) throws CodecException {
        Inflater inf = new Inflater(false);
        try {
            inf.setInput(src, off, len);
            int total = 0;
            while (!inf.finished()) {
                if (total >= dst.length) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "ZLIB stream exceeds declared glz_size");
                }
                int n = inf.inflate(dst, total, dst.length - total);
                if (n == 0) {
                    if (inf.needsInput() || inf.needsDictionary()) {
                        throw new CodecException(CodecException.INVALID_FORMAT, "incomplete ZLIB stream");
                    }
                    break;
                }
                total += n;
            }
            return total;
        } catch (DataFormatException e) {
            throw new CodecException(CodecException.INVALID_FORMAT, "corrupt ZLIB stream: " + e.getMessage());
        } finally {
            inf.end();
        }
    }

    private static void decodeLzBlob(
            boolean isGlz,
            long imageId,
            byte[] blob,
            int off,
            int len,
            int expectedW,
            int expectedH,
            GlzDict glzDict,
            int[] outArgb,
            boolean[] outHasAlpha) throws CodecException {
        int hdrMin = isGlz ? 33 : 28;
        if (len < hdrMin) {
            throw new CodecException(CodecException.INVALID_FORMAT, "LZ blob header too short");
        }
        int magic = SpiceProto.getI32LE(blob, off);
        long ver = SpiceProto.getU32BE(blob, off + 4);
        int lzType;
        long wU, hU;
        boolean topDown;
        long glzId = imageId;
        long winHeadDist = 0L;
        int pos;

        if (isGlz) {
            int typeByte = blob[off + 8] & 0xFF;
            lzType = typeByte & 0x0F;
            topDown = ((typeByte >>> 4) & 1) != 0;
            wU = SpiceProto.getU32BE(blob, off + 9);
            hU = SpiceProto.getU32BE(blob, off + 13);
            /* stride at +17 */
            glzId = SpiceProto.getU64BE(blob, off + 21);
            winHeadDist = SpiceProto.getU32BE(blob, off + 29);
            pos = off + 33;
        } else {
            long lzTypeU = SpiceProto.getU32BE(blob, off + 8);
            if (lzTypeU > 0xFFL) {
                throw new CodecException(CodecException.UNSUPPORTED, "unsupported LZ type: " + lzTypeU);
            }
            lzType = (int) lzTypeU;
            wU = SpiceProto.getU32BE(blob, off + 12);
            hU = SpiceProto.getU32BE(blob, off + 16);
            /* stride at +20 */
            topDown = SpiceProto.getU32BE(blob, off + 24) != 0L;
            pos = off + 28;
        }

        if (magic != LZ_MAGIC_LE || (ver >>> 16) != 1L || wU != expectedW || hU != expectedH) {
            throw new CodecException(CodecException.INVALID_FORMAT, "LZ header mismatch");
        }
        validateDims(expectedW, expectedH, outArgb);

        if (lzType != LZ_TYPE_RGB32 && lzType != LZ_TYPE_RGB24
                && lzType != LZ_TYPE_RGB16 && lzType != LZ_TYPE_RGBA) {
            throw new CodecException(CodecException.UNSUPPORTED, "unsupported LZ RGB type: " + lzType);
        }

        boolean isRgba = (lzType == LZ_TYPE_RGBA);
        if (outHasAlpha != null && outHasAlpha.length > 0) {
            outHasAlpha[0] = isRgba;
        }
        int rgbWireType = isRgba ? LZ_TYPE_RGB32 : lzType;
        int end = off + len;
        int totalPx = expectedW * expectedH;

        if (isGlz) {
            int consumed = decodeGlzStream(blob, pos, end - pos, rgbWireType, false, totalPx, glzDict, glzId, outArgb);
            if (isRgba) {
                decodeGlzStream(blob, pos + consumed, end - (pos + consumed), LZ_TYPE_RGBA, true, totalPx, glzDict, glzId, outArgb);
            }
            if (glzDict != null) {
                long minKeep = GlzDict.unsignedLessThan(glzId, winHeadDist) ? 0L : (glzId - winHeadDist);
                glzDict.evictOlderThan(minKeep);
                int[] dictCopy = new int[totalPx];
                System.arraycopy(outArgb, 0, dictCopy, 0, totalPx);
                glzDict.put(glzId, dictCopy, expectedW, expectedH);
            }
            if (!topDown) {
                flipTopDown(outArgb, expectedW, expectedH);
            }
        } else {
            int consumed = decodeLzRgbStream(blob, pos, end - pos, rgbWireType, totalPx, outArgb);
            if (isRgba) {
                decodeAlphaIntoArgb(blob, pos + consumed, end - (pos + consumed), totalPx, outArgb);
            }
            if (!topDown) {
                flipTopDown(outArgb, expectedW, expectedH);
            }
        }
    }

    private static int decodeLzRgbStream(
            byte[] src, int start, int srcLen, int lzType, int totalPx, int[] outArgb)
            throws CodecException {
        int pos = 0;
        int pxOut = 0;
        int bppWire = (lzType == LZ_TYPE_RGB16) ? 2 : 3;

        while (pxOut < totalPx) {
            if (pos >= srcLen) {
                throw new CodecException(CodecException.INVALID_FORMAT, "truncated LZ RGB stream");
            }
            int ctrl = src[start + pos++] & 0xFF;
            if (ctrl < 32) {
                int run = ctrl + 1;
                if (run > totalPx - pxOut) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "LZ literal run exceeds pixels");
                }
                long needBytes = ((long) run) * bppWire;
                if (srcLen - pos < needBytes) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "truncated LZ literal pixels");
                }
                for (int i = 0; i < run; i++) {
                    int p = start + pos;
                    if (lzType == LZ_TYPE_RGB16) {
                        int v = SpiceProto.getU16BE(src, p);
                        pos += 2;
                        int b = expand5to8(v);
                        int g = expand5to8(v >>> 5);
                        int r = expand5to8(v >>> 10);
                        outArgb[pxOut + i] = 0xFF000000 | (r << 16) | (g << 8) | b;
                    } else {
                        int b = src[p] & 0xFF;
                        int g = src[p + 1] & 0xFF;
                        int r = src[p + 2] & 0xFF;
                        outArgb[pxOut + i] = 0xFF000000 | (r << 16) | (g << 8) | b;
                        pos += 3;
                    }
                }
                pxOut += run;
            } else {
                long matchLen = ctrl >>> 5;
                long ofs = (ctrl & 0x1F) << 8;
                if (matchLen == 7L) {
                    int extra;
                    do {
                        if (pos >= srcLen) {
                            throw new CodecException(CodecException.INVALID_FORMAT, "truncated LZ length ext");
                        }
                        extra = src[start + pos++] & 0xFF;
                        matchLen += extra;
                        if (matchLen > totalPx) {
                            throw new CodecException(CodecException.OVERFLOW, "LZ match length overflow");
                        }
                    } while (extra == 255);
                }
                if (lzType == LZ_TYPE_RGB16) {
                    matchLen += 1L;
                }
                if (pos >= srcLen) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "truncated LZ offset low byte");
                }
                ofs += src[start + pos++] & 0xFF;
                if (ofs == ((31 << 8) | 255)) {
                    if (srcLen - pos < 2) {
                        throw new CodecException(CodecException.INVALID_FORMAT, "truncated LZ extended offset");
                    }
                    ofs += SpiceProto.getU16BE(src, start + pos);
                    pos += 2;
                }
                ofs += 1L;

                if (ofs == 0L || ofs > pxOut || matchLen > totalPx - pxOut) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "LZ match out of bounds");
                }
                int ofsI = (int) ofs;
                int lenI = (int) matchLen;
                if (ofsI == 1) {
                    Arrays.fill(outArgb, pxOut, pxOut + lenI, outArgb[pxOut - 1]);
                } else if (ofsI >= lenI) {
                    System.arraycopy(outArgb, pxOut - ofsI, outArgb, pxOut, lenI);
                } else {
                    for (int i = 0; i < lenI; i++) {
                        outArgb[pxOut + i] = outArgb[pxOut + i - ofsI];
                    }
                }
                pxOut += lenI;
            }
        }
        return pos;
    }

    private static int decodeGlzStream(
            byte[] src, int start, int srcLen, int lzType, boolean isAlpha, int totalPx,
            GlzDict glzDict, long glzBaseId, int[] outArgb) throws CodecException {
        int pos = 0;
        int pxOut = 0;
        int bppWire = isAlpha ? 1 : ((lzType == LZ_TYPE_RGB16) ? 2 : 3);

        while (pxOut < totalPx) {
            if (pos >= srcLen) {
                throw new CodecException(CodecException.INVALID_FORMAT,
                        isAlpha ? "truncated GLZ alpha stream" : "truncated GLZ RGB stream");
            }
            int ctrl = src[start + pos++] & 0xFF;
            if (ctrl < 32) {
                int run = ctrl + 1;
                if (run > totalPx - pxOut) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "GLZ literal run exceeds pixels");
                }
                long needBytes = ((long) run) * bppWire;
                if (srcLen - pos < needBytes) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "truncated GLZ literal pixels");
                }
                for (int i = 0; i < run; i++) {
                    int p = start + pos;
                    if (isAlpha) {
                        int a = src[p] & 0xFF;
                        outArgb[pxOut + i] = (outArgb[pxOut + i] & 0x00FFFFFF) | (a << 24);
                        pos += 1;
                    } else if (lzType == LZ_TYPE_RGB16) {
                        int v = SpiceProto.getU16BE(src, p);
                        pos += 2;
                        int b = expand5to8(v);
                        int g = expand5to8(v >>> 5);
                        int r = expand5to8(v >>> 10);
                        outArgb[pxOut + i] = 0xFF000000 | (r << 16) | (g << 8) | b;
                    } else {
                        int b = src[p] & 0xFF;
                        int g = src[p + 1] & 0xFF;
                        int r = src[p + 2] & 0xFF;
                        outArgb[pxOut + i] = 0xFF000000 | (r << 16) | (g << 8) | b;
                        pos += 3;
                    }
                }
                pxOut += run;
            } else {
                long matchLen = ctrl >>> 5;
                int pixelFlag = (ctrl >>> 4) & 1;
                long pixelOfs = ctrl & 0x0F;

                if (matchLen == 7L) {
                    int extra;
                    do {
                        if (pos >= srcLen) {
                            throw new CodecException(CodecException.INVALID_FORMAT, "truncated GLZ length ext");
                        }
                        extra = src[start + pos++] & 0xFF;
                        matchLen += extra;
                        if (matchLen > totalPx) {
                            throw new CodecException(CodecException.OVERFLOW, "GLZ match length overflow");
                        }
                    } while (extra == 255);
                }
                if (isAlpha) {
                    matchLen += 2L;
                } else if (lzType == LZ_TYPE_RGB16) {
                    matchLen += 1L;
                }
                if (srcLen - pos < 2) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "truncated GLZ match header");
                }
                int code = src[start + pos++] & 0xFF;
                pixelOfs += ((long) code) << 4;

                code = src[start + pos++] & 0xFF;
                int imageFlag = (code >>> 6) & 3;
                long imageDist = 0L;

                if (pixelFlag == 0) {
                    imageDist = code & 0x3F;
                    if (srcLen - pos < imageFlag) {
                        throw new CodecException(CodecException.INVALID_FORMAT, "truncated GLZ image dist");
                    }
                    for (int i = 0; i < imageFlag; i++) {
                        long b = src[start + pos++] & 0xFF;
                        imageDist += b << (6 + 8 * i);
                    }
                } else {
                    int longPix = (code >>> 5) & 1;
                    pixelOfs += ((long) (code & 0x1F)) << 12;
                    if (srcLen - pos < imageFlag) {
                        throw new CodecException(CodecException.INVALID_FORMAT, "truncated GLZ image dist");
                    }
                    for (int i = 0; i < imageFlag; i++) {
                        long b = src[start + pos++] & 0xFF;
                        imageDist += b << (8 * i);
                    }
                    if (longPix != 0) {
                        if (pos >= srcLen) {
                            throw new CodecException(CodecException.INVALID_FORMAT, "truncated GLZ long pixel ofs");
                        }
                        long b = src[start + pos++] & 0xFF;
                        pixelOfs += b << 17;
                    }
                }

                if (matchLen > totalPx - pxOut) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "GLZ match exceeds output pixels");
                }
                int lenI = (int) matchLen;

                if (imageDist == 0L) {
                    long ofs = pixelOfs + 1L;
                    if (ofs > pxOut) {
                        throw new CodecException(CodecException.INVALID_FORMAT, "GLZ intra-image offset invalid");
                    }
                    int ofsI = (int) ofs;
                    if (isAlpha) {
                        for (int i = 0; i < lenI; i++) {
                            int a = outArgb[pxOut + i - ofsI] & 0xFF000000;
                            outArgb[pxOut + i] = (outArgb[pxOut + i] & 0x00FFFFFF) | a;
                        }
                    } else if (ofsI == 1) {
                        Arrays.fill(outArgb, pxOut, pxOut + lenI, outArgb[pxOut - 1]);
                    } else if (ofsI >= lenI) {
                        System.arraycopy(outArgb, pxOut - ofsI, outArgb, pxOut, lenI);
                    } else {
                        for (int i = 0; i < lenI; i++) {
                            outArgb[pxOut + i] = outArgb[pxOut + i - ofsI];
                        }
                    }
                } else {
                    if (glzDict == null || GlzDict.unsignedLessThan(glzBaseId, imageDist)) {
                        throw new CodecException(CodecException.NOT_FOUND,
                                "GLZ ref image unavailable (id=" + glzBaseId + ", dist=" + imageDist + ", alpha=" + isAlpha + ")");
                    }
                    GlzDict.Entry ent = glzDict.find(glzBaseId - imageDist);
                    if (ent == null || ent.argb == null) {
                        throw new CodecException(CodecException.NOT_FOUND,
                                "GLZ ref image not in dictionary (id=" + glzBaseId + ", ref=" + (glzBaseId - imageDist)
                                        + ", dict=" + glzDict.size() + ", alpha=" + isAlpha + ")");
                    }
                    int entPx = ent.argb.length;
                    if (pixelOfs >= entPx || lenI > entPx - (int) pixelOfs) {
                        throw new CodecException(CodecException.INVALID_FORMAT, "GLZ ref offset out of bounds");
                    }
                    int srcIdx = (int) pixelOfs;
                    if (isAlpha) {
                        for (int i = 0; i < lenI; i++) {
                            int a = ent.argb[srcIdx + i] & 0xFF000000;
                            outArgb[pxOut + i] = (outArgb[pxOut + i] & 0x00FFFFFF) | a;
                        }
                    } else {
                        /* Force alpha=0xFF when copying into RGB target (matches rs_img_lz.c M-07) */
                        for (int i = 0; i < lenI; i++) {
                            outArgb[pxOut + i] = ent.argb[srcIdx + i] | 0xFF000000;
                        }
                    }
                }
                pxOut += lenI;
            }
        }
        return pos;
    }

    private static void decodeByteStream(
            byte[] src, int start, int srcLen, int totalElems, byte[] outBytes) throws CodecException {
        int pos = 0;
        int out = 0;
        while (out < totalElems) {
            if (pos >= srcLen) {
                throw new CodecException(CodecException.INVALID_FORMAT, "truncated LZ byte stream");
            }
            int ctrl = src[start + pos++] & 0xFF;
            if (ctrl < 32) {
                int run = ctrl + 1;
                if (run > totalElems - out || srcLen - pos < run) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "LZ byte literal out of bounds");
                }
                System.arraycopy(src, start + pos, outBytes, out, run);
                pos += run;
                out += run;
            } else {
                long matchLen = ctrl >>> 5;
                long ofs = (ctrl & 0x1F) << 8;
                if (matchLen == 7L) {
                    int extra;
                    do {
                        if (pos >= srcLen) {
                            throw new CodecException(CodecException.INVALID_FORMAT, "truncated LZ byte len ext");
                        }
                        extra = src[start + pos++] & 0xFF;
                        matchLen += extra;
                        if (matchLen > totalElems) {
                            throw new CodecException(CodecException.OVERFLOW, "LZ byte len overflow");
                        }
                    } while (extra == 255);
                }
                matchLen += 2L;
                if (pos >= srcLen) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "truncated LZ byte offset");
                }
                ofs += src[start + pos++] & 0xFF;
                if (ofs == ((31 << 8) | 255)) {
                    if (srcLen - pos < 2) {
                        throw new CodecException(CodecException.INVALID_FORMAT, "truncated LZ byte ext offset");
                    }
                    ofs += SpiceProto.getU16BE(src, start + pos);
                    pos += 2;
                }
                ofs += 1L;
                if (ofs == 0L || ofs > out || matchLen > totalElems - out) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "LZ byte match out of bounds");
                }
                int ofsI = (int) ofs;
                int lenI = (int) matchLen;
                if (ofsI == 1) {
                    Arrays.fill(outBytes, out, out + lenI, outBytes[out - 1]);
                } else if (ofsI >= lenI) {
                    System.arraycopy(outBytes, out - ofsI, outBytes, out, lenI);
                } else {
                    for (int i = 0; i < lenI; i++) {
                        outBytes[out + i] = outBytes[out + i - ofsI];
                    }
                }
                out += lenI;
            }
        }
    }

    private static void decodeAlphaIntoArgb(
            byte[] src, int start, int srcLen, int totalPx, int[] outArgb) throws CodecException {
        byte[] alpha = new byte[totalPx];
        decodeByteStream(src, start, srcLen, totalPx, alpha);
        for (int i = 0; i < totalPx; i++) {
            outArgb[i] = (outArgb[i] & 0x00FFFFFF) | ((alpha[i] & 0xFF) << 24);
        }
    }

    private static void decodeLzPlt(
            byte[] msg, int payloadOff, int expectedW, int expectedH,
            PaletteCache palCache, int[] outArgb) throws CodecException {
        int rem = msg.length - payloadOff;
        if (rem < 5) {
            throw new CodecException(CodecException.INVALID_FORMAT, "truncated LZ_PLT header");
        }
        int flags = msg[payloadOff] & 0xFF;
        long dataSize = SpiceProto.getU32LE(msg, payloadOff + 1);
        int cur = 5;

        int[] palEnts = new int[256];
        int numPal = 0;
        if ((flags & SpiceProto.BITMAP_FLAG_PAL_FROM_CACHE) != 0) {
            if (palCache == null) {
                throw new CodecException(CodecException.UNSUPPORTED, "palette cache unavailable");
            }
            if (rem - cur < 8) {
                throw new CodecException(CodecException.INVALID_FORMAT, "truncated LZ_PLT palette id");
            }
            long palId = SpiceProto.getU64LE(msg, payloadOff + cur);
            cur += 8;
            PaletteCache.Entry pe = palCache.find(palId);
            if (pe == null) {
                throw new CodecException(CodecException.NOT_FOUND, "LZ_PLT palette not found");
            }
            numPal = pe.numEnts;
            if (numPal > 0) {
                System.arraycopy(pe.ents, 0, palEnts, 0, numPal);
            }
        } else {
            if (rem - cur < 4) {
                throw new CodecException(CodecException.INVALID_FORMAT, "truncated LZ_PLT palette offset");
            }
            long palOff = SpiceProto.getU32LE(msg, payloadOff + cur);
            cur += 4;
            if (palOff != 0L) {
                if (palOff > msg.length || msg.length - palOff < 10L) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "invalid LZ_PLT palette offset");
                }
                int po = (int) palOff;
                long palUnique = SpiceProto.getU64LE(msg, po);
                numPal = SpiceProto.getU16LE(msg, po + 8);
                if (numPal > 256 || msg.length - (po + 10) < ((long) numPal) * 4L) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "invalid LZ_PLT palette entries");
                }
                for (int i = 0; i < numPal; i++) {
                    palEnts[i] = SpiceProto.getI32LE(msg, po + 10 + i * 4);
                }
                if ((flags & SpiceProto.BITMAP_FLAG_PAL_CACHE_ME) != 0 && palCache != null) {
                    palCache.put(palUnique, palEnts, numPal);
                }
            }
        }
        if (rem - cur < dataSize || dataSize < 28L) {
            throw new CodecException(CodecException.INVALID_FORMAT, "truncated LZ_PLT blob");
        }

        int bo = payloadOff + cur;
        int magic = SpiceProto.getI32LE(msg, bo);
        long ver = SpiceProto.getU32BE(msg, bo + 4);
        long lzTypeU = SpiceProto.getU32BE(msg, bo + 8);
        long wU = SpiceProto.getU32BE(msg, bo + 12);
        long hU = SpiceProto.getU32BE(msg, bo + 16);
        long stride = SpiceProto.getU32BE(msg, bo + 20);
        boolean topDown = SpiceProto.getU32BE(msg, bo + 24) != 0L;

        if (expectedW <= 0 || expectedH <= 0 || expectedW > (Integer.MAX_VALUE / 4)) {
            throw new CodecException(CodecException.OVERFLOW, "LZ_PLT dimension overflow");
        }
        if (magic != LZ_MAGIC_LE || (ver >>> 16) != 1L || wU != expectedW || hU != expectedH || stride == 0L) {
            throw new CodecException(CodecException.INVALID_FORMAT, "LZ_PLT header mismatch");
        }
        validateDims(expectedW, expectedH, outArgb);

        long minRow;
        switch ((int) lzTypeU) {
            case LZ_TYPE_PLT8: minRow = wU; break;
            case LZ_TYPE_PLT4_LE:
            case LZ_TYPE_PLT4_BE: minRow = (wU + 1L) / 2L; break;
            case LZ_TYPE_PLT1_LE:
            case LZ_TYPE_PLT1_BE: minRow = (wU + 7L) / 8L; break;
            default:
                throw new CodecException(CodecException.UNSUPPORTED, "unsupported LZ_PLT type: " + lzTypeU);
        }
        if (stride < minRow) {
            throw new CodecException(CodecException.INVALID_FORMAT, "LZ_PLT stride too small");
        }
        long rawBytes = stride * hU;
        if (rawBytes > HARD_CAP_BYTES) {
            throw new CodecException(CodecException.OVERFLOW, "LZ_PLT raw size exceeds cap");
        }
        byte[] idxBuf = new byte[(int) rawBytes];
        decodeByteStream(msg, bo + 28, (int) dataSize - 28, (int) rawBytes, idxBuf);

        int w = expectedW;
        int h = expectedH;
        int strideI = (int) stride;
        int lzType = (int) lzTypeU;
        for (int y = 0; y < h; y++) {
            int dstY = topDown ? y : (h - 1 - y);
            int srow = y * strideI;
            int drow = dstY * w;
            for (int x = 0; x < w; x++) {
                int idx;
                if (lzType == LZ_TYPE_PLT8) {
                    idx = idxBuf[srow + x] & 0xFF;
                } else if (lzType == LZ_TYPE_PLT4_BE) {
                    int b = idxBuf[srow + (x >>> 1)] & 0xFF;
                    idx = ((x & 1) == 0) ? (b >>> 4) : (b & 0x0F);
                } else if (lzType == LZ_TYPE_PLT4_LE) {
                    int b = idxBuf[srow + (x >>> 1)] & 0xFF;
                    idx = ((x & 1) == 0) ? (b & 0x0F) : (b >>> 4);
                } else if (lzType == LZ_TYPE_PLT1_BE) {
                    int b = idxBuf[srow + (x >>> 3)] & 0xFF;
                    idx = (b >>> (7 - (x & 7))) & 1;
                } else {
                    int b = idxBuf[srow + (x >>> 3)] & 0xFF;
                    idx = (b >>> (x & 7)) & 1;
                }
                int c = (idx < numPal)
                        ? palEnts[idx]
                        : ((lzType == LZ_TYPE_PLT1_BE || lzType == LZ_TYPE_PLT1_LE)
                                ? (idx != 0 ? 0xFFFFFFFF : 0xFF000000)
                                : 0);
                outArgb[drow + x] = c | 0xFF000000;
            }
        }
    }

    public static void decodeLzAlpha(
            byte[] alphaLz, int off, int len,
            int expectedW, int expectedH, boolean topDown, int[] outArgb) throws CodecException {
        if (alphaLz == null || outArgb == null || off < 0 || len < 0 || off + len > alphaLz.length) {
            throw new CodecException(CodecException.INVALID_FORMAT, "invalid LZ alpha arguments");
        }
        validateDims(expectedW, expectedH, outArgb);
        if (len < 28) {
            throw new CodecException(CodecException.INVALID_FORMAT, "LZ alpha missing 28-byte header");
        }
        int magic = SpiceProto.getI32LE(alphaLz, off);
        long ver = SpiceProto.getU32BE(alphaLz, off + 4);
        long lzType = SpiceProto.getU32BE(alphaLz, off + 8);
        long wU = SpiceProto.getU32BE(alphaLz, off + 12);
        long hU = SpiceProto.getU32BE(alphaLz, off + 16);
        long stride = SpiceProto.getU32BE(alphaLz, off + 20);
        boolean lzTopDown = SpiceProto.getU32BE(alphaLz, off + 24) != 0L;

        if (magic != LZ_MAGIC_LE || (ver >>> 16) != 1L || wU != expectedW || hU != expectedH) {
            throw new CodecException(CodecException.INVALID_FORMAT, "LZ alpha header mismatch");
        }
        if (lzType != LZ_TYPE_XXXA && lzType != LZ_TYPE_A8) {
            throw new CodecException(CodecException.UNSUPPORTED, "unsupported LZ alpha type: " + lzType);
        }
        long minStride = (lzType == LZ_TYPE_XXXA) ? (((long) expectedW) * 4L) : (long) expectedW;
        if (stride < minStride || lzTopDown != topDown) {
            throw new CodecException(CodecException.INVALID_FORMAT, "LZ alpha stride or top_down mismatch");
        }

        decodeAlphaIntoArgb(alphaLz, off + 28, len - 28, expectedW * expectedH, outArgb);
        if (!topDown) {
            flipAlphaTopDown(outArgb, expectedW, expectedH);
        }
    }

    private static int lz4DecompressBlock(
            byte[] src, int srcOff, int srcLen, byte[] dst, int dstStart, int dstCap)
            throws CodecException {
        int ip = 0;
        int op = dstStart;
        while (ip < srcLen) {
            int token = src[srcOff + ip++] & 0xFF;
            long litLen = token >>> 4;
            if (litLen == 15L) {
                int s;
                do {
                    if (ip >= srcLen) {
                        throw new CodecException(CodecException.INVALID_FORMAT, "truncated LZ4 literal len");
                    }
                    s = src[srcOff + ip++] & 0xFF;
                    litLen += s;
                    if (litLen > dstCap) {
                        throw new CodecException(CodecException.OVERFLOW, "LZ4 literal len overflow");
                    }
                } while (s == 255);
            }
            if (srcLen - ip < litLen || dstCap - op < litLen) {
                throw new CodecException(CodecException.INVALID_FORMAT, "LZ4 literal out of bounds");
            }
            int litI = (int) litLen;
            if (litI > 0) {
                System.arraycopy(src, srcOff + ip, dst, op, litI);
                ip += litI;
                op += litI;
            }
            if (ip >= srcLen) {
                break;
            }
            if (srcLen - ip < 2) {
                throw new CodecException(CodecException.INVALID_FORMAT, "truncated LZ4 match offset");
            }
            int offset = SpiceProto.getU16LE(src, srcOff + ip);
            ip += 2;
            if (offset == 0 || offset > op) {
                throw new CodecException(CodecException.INVALID_FORMAT, "invalid LZ4 match offset");
            }
            long matchLen = (token & 0x0F) + 4L;
            if ((token & 0x0F) == 15) {
                int s;
                do {
                    if (ip >= srcLen) {
                        throw new CodecException(CodecException.INVALID_FORMAT, "truncated LZ4 match len");
                    }
                    s = src[srcOff + ip++] & 0xFF;
                    matchLen += s;
                    if (matchLen > dstCap) {
                        throw new CodecException(CodecException.OVERFLOW, "LZ4 match len overflow");
                    }
                } while (s == 255);
            }
            if (dstCap - op < matchLen) {
                throw new CodecException(CodecException.INVALID_FORMAT, "LZ4 match out of bounds");
            }
            int mI = (int) matchLen;
            for (int i = 0; i < mI; i++) {
                dst[op + i] = dst[op + i - offset];
            }
            op += mI;
        }
        return op - dstStart;
    }

    public static void decodeLz4(
            byte[] payload, int off, int len,
            int expectedW, int expectedH,
            int[] outArgb, boolean[] outHasAlpha) throws CodecException {
        if (outHasAlpha != null && outHasAlpha.length > 0) {
            outHasAlpha[0] = false;
        }
        if (payload == null || outArgb == null || off < 0 || len < 0 || off + len > payload.length) {
            throw new CodecException(CodecException.INVALID_FORMAT, "invalid LZ4 arguments");
        }
        validateDims(expectedW, expectedH, outArgb);
        if (len < 2) {
            throw new CodecException(CodecException.INVALID_FORMAT, "truncated LZ4 header");
        }
        boolean topDown = payload[off] != 0;
        int spiceFmt = payload[off + 1] & 0xFF;
        int bpp;
        switch (spiceFmt) {
            case SpiceProto.BITMAP_FMT_16BIT: bpp = 2; break;
            case SpiceProto.BITMAP_FMT_24BIT: bpp = 3; break;
            case SpiceProto.BITMAP_FMT_32BIT:
            case SpiceProto.BITMAP_FMT_RGBA: bpp = 4; break;
            default:
                throw new CodecException(CodecException.UNSUPPORTED, "unsupported LZ4 format: " + spiceFmt);
        }

        int totalPx = expectedW * expectedH;
        long rawBytesL = ((long) totalPx) * bpp;
        if (rawBytesL > HARD_CAP_BYTES || rawBytesL > Integer.MAX_VALUE) {
            throw new CodecException(CodecException.OVERFLOW, "LZ4 raw size overflow");
        }
        int rawBytes = (int) rawBytesL;
        byte[] raw = new byte[rawBytes];

        int pos = 2;
        int totalWritten = 0;
        do {
            if (len - pos < 4) {
                throw new CodecException(CodecException.INVALID_FORMAT, "truncated LZ4 block size");
            }
            long blkSz = SpiceProto.getU32BE(payload, off + pos);
            pos += 4;
            if (blkSz == 0L || len - pos < blkSz) {
                throw new CodecException(CodecException.INVALID_FORMAT, "invalid LZ4 block size");
            }
            int blkWritten = lz4DecompressBlock(payload, off + pos, (int) blkSz, raw, totalWritten, rawBytes);
            if (blkWritten == 0) {
                throw new CodecException(CodecException.INVALID_FORMAT, "empty LZ4 block");
            }
            totalWritten += blkWritten;
            pos += (int) blkSz;
        } while (pos < len);

        if (totalWritten != rawBytes) {
            throw new CodecException(CodecException.INVALID_FORMAT, "LZ4 output size mismatch");
        }

        if (outHasAlpha != null && outHasAlpha.length > 0) {
            outHasAlpha[0] = (spiceFmt == SpiceProto.BITMAP_FMT_RGBA);
        }

        int w = expectedW;
        int h = expectedH;
        int srcStride = w * bpp;
        for (int y = 0; y < h; y++) {
            int dstY = topDown ? y : (h - 1 - y);
            int srow = y * srcStride;
            int drow = dstY * w;
            for (int x = 0; x < w; x++) {
                if (spiceFmt == SpiceProto.BITMAP_FMT_32BIT) {
                    outArgb[drow + x] = SpiceProto.getI32LE(raw, srow + x * 4) | 0xFF000000;
                } else if (spiceFmt == SpiceProto.BITMAP_FMT_RGBA) {
                    outArgb[drow + x] = SpiceProto.getI32LE(raw, srow + x * 4);
                } else if (spiceFmt == SpiceProto.BITMAP_FMT_24BIT) {
                    int p = srow + x * 3;
                    int b = raw[p] & 0xFF;
                    int g = raw[p + 1] & 0xFF;
                    int r = raw[p + 2] & 0xFF;
                    outArgb[drow + x] = 0xFF000000 | (r << 16) | (g << 8) | b;
                } else {
                    int v = SpiceProto.getU16LE(raw, srow + x * 2);
                    int b = expand5to8(v);
                    int g = expand5to8(v >>> 5);
                    int r = expand5to8(v >>> 10);
                    outArgb[drow + x] = 0xFF000000 | (r << 16) | (g << 8) | b;
                }
            }
        }
    }
}
