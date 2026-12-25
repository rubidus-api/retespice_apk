/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.graphics.Rect;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;

import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Hardware/software MediaCodec video decoder bridge compiled against android-34.
 * Floor code must call this only behind Build.VERSION.SDK_INT >= 16.
 * Zero references to org.retespice.core.* or floor classes (pass-1 isolation).
 */
public final class MediaCodecModern {

    public static final int CODEC_VP8 = 2;
    public static final int CODEC_H264 = 3;
    public static final int CODEC_VP9 = 4;
    public static final int CODEC_H265 = 5;

    public static final int VIDEO_OK = 0;
    public static final int VIDEO_AGAIN = 1;
    public static final int VIDEO_ERR = -1;

    private static final String MIME_H264 = "video/avc";
    private static final String MIME_VP9 = "video/x-vnd.on2.vp9";
    private static final String MIME_VP8 = "video/x-vnd.on2.vp8";
    private static final String MIME_H265 = "video/hevc";

    private static final int COLOR_FORMAT_YUV420_PLANAR = 19;
    private static final int COLOR_FORMAT_YUV420_PACKED_PLANAR = 20;
    private static final int COLOR_FORMAT_YUV420_SEMI_PLANAR = 21;
    private static final int COLOR_FORMAT_YUV420_PACKED_SEMI_PLANAR = 39;
    private static final int COLOR_FORMAT_YUV420_FLEXIBLE = 0x7F420888;

    private static final int[] Y_TAB = new int[256];
    private static final int[] RV_TAB = new int[256];
    private static final int[] GU_TAB = new int[256];
    private static final int[] GV_TAB = new int[256];
    private static final int[] BU_TAB = new int[256];

    static {
        for (int i = 0; i < 256; i++) {
            int c = i - 16;
            if (c < 0) c = 0;
            int d = i - 128;
            Y_TAB[i] = 298 * c + 128;
            RV_TAB[i] = 409 * d;
            GU_TAB[i] = -100 * d;
            GV_TAB[i] = -208 * d;
            BU_TAB[i] = 516 * d;
        }
    }

    private MediaCodecModern() {}

    /** Stops and frees a codec that is not used again. A codec in its error state cannot be stopped. */
    static void end(MediaCodec codec) {
        try {
            codec.stop();
        } catch (RuntimeException failedBefore) {
            /* see above */
        }
        release(codec);
    }

    static void release(MediaCodec codec) {
        try {
            codec.release();
        } catch (RuntimeException mediaServerDied) {
            /* then nothing is left to free */
        }
    }

    private static final class StreamDec {
        MediaCodec codec;
        int codecType;
        int width;
        int height;
        long ptsUs;
        int inputsWithoutOutput;
        MediaFormat outputFormat;
        String decoderName = "";
        final MediaCodec.BufferInfo bufInfo = new MediaCodec.BufferInfo();
        byte[] yTmp;
        byte[] uTmp;
        byte[] vTmp;
        int[] xMapTmp;

        void release() {
            if (codec != null) {
                end(codec);
                codec = null;
            }
            outputFormat = null;
            yTmp = null;
            uTmp = null;
            vTmp = null;
            xMapTmp = null;
        }
    }

    private static final class Context {
        final Map<Integer, StreamDec> streams = new HashMap<Integer, StreamDec>();
        volatile String lastDecoderName = "";
        volatile String lastError = "";
    }

    private static String mimeForCodec(int codecType) {
        switch (codecType) {
            case CODEC_H264: return MIME_H264;
            case CODEC_VP9: return MIME_VP9;
            case CODEC_VP8: return MIME_VP8;
            case CODEC_H265: return MIME_H265;
            default: return null;
        }
    }

    private static int bitForMime(String mime) {
        if (mime == null) return 0;
        if (MIME_H264.equalsIgnoreCase(mime)) return 1 << CODEC_H264;
        if (MIME_VP9.equalsIgnoreCase(mime)) return 1 << CODEC_VP9;
        if (MIME_VP8.equalsIgnoreCase(mime)) return 1 << CODEC_VP8;
        if (MIME_H265.equalsIgnoreCase(mime)) return 1 << CODEC_H265;
        return 0;
    }

    @SuppressWarnings("deprecation")
    public static int probeDecodableMask() {
        int mask = 0;
        try {
            if (Build.VERSION.SDK_INT >= 21) {
                MediaCodecInfo[] infos = new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos();
                if (infos != null) {
                    for (int i = 0; i < infos.length; i++) {
                        MediaCodecInfo info = infos[i];
                        if (info == null || info.isEncoder()) continue;
                        String[] types = info.getSupportedTypes();
                        if (types == null) continue;
                        for (int j = 0; j < types.length; j++) {
                            mask |= bitForMime(types[j]);
                        }
                    }
                }
            } else {
                int count = MediaCodecList.getCodecCount();
                for (int i = 0; i < count; i++) {
                    MediaCodecInfo info = MediaCodecList.getCodecInfoAt(i);
                    if (info == null || info.isEncoder()) continue;
                    String[] types = info.getSupportedTypes();
                    if (types == null) continue;
                    for (int j = 0; j < types.length; j++) {
                        mask |= bitForMime(types[j]);
                    }
                }
            }
        } catch (Throwable ignored) {
            return 0;
        }
        return mask;
    }

    public static Object createContext() {
        return new Context();
    }

    public static String lastDecoderName(Object ctxObj) {
        if (!(ctxObj instanceof Context)) return "";
        return ((Context) ctxObj).lastDecoderName;
    }

    public static String lastError(Object ctxObj) {
        if (!(ctxObj instanceof Context)) return "";
        return ((Context) ctxObj).lastError;
    }

    public static void destroyStream(Object ctxObj, int streamId) {
        if (!(ctxObj instanceof Context)) return;
        Context ctx = (Context) ctxObj;
        synchronized (ctx) {
            StreamDec sd = ctx.streams.remove(Integer.valueOf(streamId));
            if (sd != null) sd.release();
        }
    }

    public static void destroyAll(Object ctxObj) {
        if (!(ctxObj instanceof Context)) return;
        Context ctx = (Context) ctxObj;
        synchronized (ctx) {
            Iterator<Map.Entry<Integer, StreamDec>> it = ctx.streams.entrySet().iterator();
            while (it.hasNext()) {
                StreamDec sd = it.next().getValue();
                if (sd != null) sd.release();
                it.remove();
            }
        }
    }

    @SuppressWarnings("deprecation")
    public static int decodeFrame(
            Object ctxObj,
            int streamId,
            int codecType,
            byte[] data,
            int off,
            int len,
            int w,
            int h,
            int[] outArgb) {
        if (!(ctxObj instanceof Context) || data == null || outArgb == null
                || off < 0 || len <= 0 || off > data.length - len
                || w <= 0 || h <= 0 || outArgb.length < (long) w * h) {
            return VIDEO_ERR;
        }
        String mime = mimeForCodec(codecType);
        if (mime == null) return VIDEO_ERR;

        Context ctx = (Context) ctxObj;
        synchronized (ctx) {
            StreamDec sd = ctx.streams.get(Integer.valueOf(streamId));
            if (sd != null && (sd.codecType != codecType || sd.width != w || sd.height != h)) {
                sd.release();
                ctx.streams.remove(Integer.valueOf(streamId));
                sd = null;
            }
            try {
                if (sd == null) {
                    sd = openDecoder(mime, codecType, w, h);
                    ctx.streams.put(Integer.valueOf(streamId), sd);
                    ctx.lastDecoderName = sd.decoderName;
                }
                MediaCodec codec = sd.codec;
                boolean produced = false;
                int inIdx = codec.dequeueInputBuffer(1000L);
                for (int retry = 0; inIdx < 0 && retry < 3; retry++) {
                    produced |= drainOutput(sd, 4, 0L, outArgb);
                    inIdx = codec.dequeueInputBuffer(4000L);
                }
                if (inIdx < 0) throw new IllegalStateException("video input stalled");
                ByteBuffer inBuf = (Build.VERSION.SDK_INT >= 21)
                        ? codec.getInputBuffer(inIdx) : codec.getInputBuffers()[inIdx];
                // All failures after dequeue must retire the decoder, including this slot.
                if (inBuf == null || inBuf.capacity() < len)
                    throw new IllegalStateException("input buffer too small");
                inBuf.clear();
                inBuf.put(data, off, len);
                codec.queueInputBuffer(inIdx, 0, len, sd.ptsUs, 0);
                sd.ptsUs += 33333L;

                produced |= drainOutput(sd, 8, produced ? 0L : 2000L, outArgb);
                if (produced) {
                    sd.inputsWithoutOutput = 0;
                    return VIDEO_OK;
                }
                // A quiet stream is fine. Only count accepted inputs with no usable output.
                if (++sd.inputsWithoutOutput >= 120) throw new IllegalStateException("video output stalled");
                return VIDEO_AGAIN;
            } catch (Exception | OutOfMemoryError t) {
                ctx.lastError = t.getClass().getSimpleName() + ": " + t.getMessage();
                if (sd != null) {
                    sd.release();
                    ctx.streams.remove(Integer.valueOf(streamId));
                }
                return VIDEO_ERR;
            }
        }
    }

    private static boolean drainOutput(StreamDec sd, int attempts, long timeoutUs, int[] outArgb) {
        MediaCodec codec = sd.codec;
        MediaCodec.BufferInfo info = sd.bufInfo;
        int latest = -1;
        int offset = 0, size = 0;
        try {
            for (int n = 0; n < attempts; n++) {
                int idx = codec.dequeueOutputBuffer(info, n == 0 ? timeoutUs : 0L);
                if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) break;
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (latest >= 0) {
                        int previous = latest;
                        latest = -1;
                        codec.releaseOutputBuffer(previous, false);
                    }
                    sd.outputFormat = codec.getOutputFormat();
                } else if (idx >= 0) {
                    if (info.size == 0 || (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        codec.releaseOutputBuffer(idx, false);
                        continue;
                    }
                    int previous = latest;
                    latest = idx;
                    if (previous >= 0) codec.releaseOutputBuffer(previous, false);
                    offset = info.offset;
                    size = info.size;
                }
            }
            if (latest < 0) return false;
            if (!extractArgb(codec, latest, sd, sd.width, sd.height, outArgb, offset, size))
                throw new IllegalStateException("unsupported video output layout");
            return true;
        } finally {
            if (latest >= 0) codec.releaseOutputBuffer(latest, false);
        }
    }

    private static StreamDec openDecoder(String mime, int codecType, int w, int h) throws Exception {
        int maxIn = Math.max(w * h, 1024 * 1024);
        MediaCodec codec = null;
        Throwable lastErr = null;

        // Tier 1: default decoder with flexible YUV420 + low-latency hints
        try {
            codec = MediaCodec.createDecoderByType(mime);
            MediaFormat fmt = MediaFormat.createVideoFormat(mime, w, h);
            fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxIn);
            if (Build.VERSION.SDK_INT >= 21) {
                fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, COLOR_FORMAT_YUV420_FLEXIBLE);
            }
            if (Build.VERSION.SDK_INT >= 23) {
                fmt.setInteger(MediaFormat.KEY_PRIORITY, 0);
            }
            if (Build.VERSION.SDK_INT >= 30) {
                fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
            }
            codec.configure(fmt, null, null, 0);
            codec.start();
        } catch (Throwable t1) {
            lastErr = t1;
            if (codec != null) {
                release(codec);
                codec = null;
            }
        }

        // Tier 2: fresh default decoder with plain format (no explicit COLOR_FORMAT / optional keys)
        if (codec == null) {
            try {
                codec = MediaCodec.createDecoderByType(mime);
                MediaFormat plain = MediaFormat.createVideoFormat(mime, w, h);
                plain.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxIn);
                codec.configure(plain, null, null, 0);
                codec.start();
            } catch (Throwable t2) {
                lastErr = t2;
                if (codec != null) {
                    release(codec);
                    codec = null;
                }
            }
        }

        // Tier 3 (API 21+): alternate decoder by name, preferring software decoders as fallback
        if (codec == null && Build.VERSION.SDK_INT >= 21) {
            MediaCodecInfo[] infos = new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos();
            if (infos != null) {
                String swCand = null;
                String altCand = null;
                for (int i = 0; i < infos.length; i++) {
                    MediaCodecInfo info = infos[i];
                    if (info == null || info.isEncoder()) continue;
                    String[] types = info.getSupportedTypes();
                    if (types == null) continue;
                    boolean supports = false;
                    for (int j = 0; j < types.length; j++) {
                        if (mime.equalsIgnoreCase(types[j])) {
                            supports = true;
                            break;
                        }
                    }
                    if (!supports) continue;
                    String name = info.getName();
                    if (name == null) continue;
                    boolean isSw = name.startsWith("c2.android.") || name.startsWith("OMX.google.");
                    if (isSw && swCand == null) swCand = name;
                    else if (!isSw && altCand == null) altCand = name;
                }
                String[] cands = new String[] { swCand, altCand };
                for (int i = 0; i < cands.length && codec == null; i++) {
                    if (cands[i] == null) continue;
                    try {
                        codec = MediaCodec.createByCodecName(cands[i]);
                        MediaFormat plain = MediaFormat.createVideoFormat(mime, w, h);
                        plain.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxIn);
                        codec.configure(plain, null, null, 0);
                        codec.start();
                    } catch (Throwable t3) {
                        lastErr = t3;
                        if (codec != null) {
                            release(codec);
                            codec = null;
                        }
                    }
                }
            }
        }

        if (codec == null) {
            if (lastErr instanceof Exception) throw (Exception) lastErr;
            throw new RuntimeException("No working decoder for " + mime, lastErr);
        }

        StreamDec sd = new StreamDec();
        sd.codec = codec;
        sd.codecType = codecType;
        sd.width = w;
        sd.height = h;
        try {
            if (Build.VERSION.SDK_INT >= 18) {
                sd.decoderName = codec.getName();
            }
        } catch (Throwable ignored) {
            sd.decoderName = mime;
        }
        return sd;
    }

    private static byte[] ensureByteBuf(byte[] arr, int need) {
        if (arr == null || arr.length < need) {
            return new byte[need];
        }
        return arr;
    }

    private static int[] ensureIntBuf(int[] arr, int need) {
        if (arr == null || arr.length < need) {
            return new int[need];
        }
        return arr;
    }

    @SuppressWarnings("deprecation")
    private static boolean extractArgb(
            MediaCodec codec, int outIdx, StreamDec sd, int dstW, int dstH, int[] outArgb, int offset, int size) {
        MediaFormat fmt = sd.outputFormat;
        if (Build.VERSION.SDK_INT >= 21) {
            Image img = null;
            try {
                img = codec.getOutputImage(outIdx);
                if (img != null && img.getPlanes() != null && img.getPlanes().length >= 3) {
                    return convertImageToArgb(img, sd, dstW, dstH, outArgb);
                }
            } catch (Throwable ignored) {
                /* fall through to ByteBuffer path */
            } finally {
                if (img != null) img.close();
            }
        }
        ByteBuffer buf = (Build.VERSION.SDK_INT >= 21)
                ? codec.getOutputBuffer(outIdx)
                : codec.getOutputBuffers()[outIdx];
        if (buf == null || fmt == null || offset < 0 || size <= 0 || offset > buf.capacity() - size)
            return false;
        buf = buf.duplicate();
        buf.limit(offset + size);
        buf.position(offset);
        int srcW = fmt.containsKey(MediaFormat.KEY_WIDTH) ? fmt.getInteger(MediaFormat.KEY_WIDTH) : dstW;
        int srcH = fmt.containsKey(MediaFormat.KEY_HEIGHT) ? fmt.getInteger(MediaFormat.KEY_HEIGHT) : dstH;
        int stride = (Build.VERSION.SDK_INT >= 23 && fmt.containsKey(MediaFormat.KEY_STRIDE))
                ? fmt.getInteger(MediaFormat.KEY_STRIDE)
                : (fmt.containsKey("stride") ? fmt.getInteger("stride") : srcW);
        int sliceH = (Build.VERSION.SDK_INT >= 23 && fmt.containsKey(MediaFormat.KEY_SLICE_HEIGHT))
                ? fmt.getInteger(MediaFormat.KEY_SLICE_HEIGHT)
                : (fmt.containsKey("slice-height") ? fmt.getInteger("slice-height") : srcH);
        if (stride == 0) stride = srcW;
        if (sliceH == 0) sliceH = srcH;
        if (srcW <= 0 || srcH <= 0 || stride < srcW || sliceH < srcH) return false;
        int left = fmt.containsKey("crop-left") ? fmt.getInteger("crop-left") : 0;
        int top = fmt.containsKey("crop-top") ? fmt.getInteger("crop-top") : 0;
        int right = fmt.containsKey("crop-right") ? fmt.getInteger("crop-right") : srcW - 1;
        int bottom = fmt.containsKey("crop-bottom") ? fmt.getInteger("crop-bottom") : srcH - 1;
        if (left < 0 || top < 0 || right < left || bottom < top || right >= srcW || bottom >= srcH)
            return false;
        int colorFmt = fmt.containsKey(MediaFormat.KEY_COLOR_FORMAT)
                ? fmt.getInteger(MediaFormat.KEY_COLOR_FORMAT)
                : COLOR_FORMAT_YUV420_SEMI_PLANAR;
        return convertYuvBufferToArgb(buf, sd, colorFmt, left, top, right + 1 - left,
                bottom + 1 - top, stride, sliceH, dstW, dstH, outArgb);
    }

    private static int clamp255(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }

    private static int packRgb(int yVal, int rv, int guv, int bu) {
        int r = clamp255((yVal + rv) >> 8);
        int g = clamp255((yVal + guv) >> 8);
        int b = clamp255((yVal + bu) >> 8);
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    private static boolean fitsPlane(int x, int y, int row, int pixel, int len) {
        return x >= 0 && y >= 0 && row > 0 && pixel > 0 && (long) x * pixel < row
                && (long) y * row + (long) x * pixel < len;
    }

    private static boolean convertImageToArgb(Image img, StreamDec sd, int dstW, int dstH, int[] outArgb) {
        Image.Plane[] planes = img.getPlanes();
        ByteBuffer yBuf = planes[0].getBuffer();
        ByteBuffer uBuf = planes[1].getBuffer();
        ByteBuffer vBuf = planes[2].getBuffer();
        int yRow = planes[0].getRowStride();
        int yPix = planes[0].getPixelStride();
        int uRow = planes[1].getRowStride();
        int uPix = planes[1].getPixelStride();
        int vRow = planes[2].getRowStride();
        int vPix = planes[2].getPixelStride();

        Rect crop = img.getCropRect();
        int cLeft = crop != null ? crop.left : 0;
        int cTop = crop != null ? crop.top : 0;
        int cW = crop != null ? crop.width() : img.getWidth();
        int cH = crop != null ? crop.height() : img.getHeight();
        if (cW <= 0 || cH <= 0) return false;

        int yPos = yBuf.position();
        int uPos = uBuf.position();
        int vPos = vBuf.position();
        int yLen = yBuf.remaining();
        int uLen = uBuf.remaining();
        int vLen = vBuf.remaining();
        if (cLeft < 0 || cTop < 0 || cLeft > img.getWidth() - cW || cTop > img.getHeight() - cH)
            return false;
        int lastX = cLeft + cW - 1, lastY = cTop + cH - 1;
        if (!fitsPlane(lastX, lastY, yRow, yPix, yLen)
                || !fitsPlane(lastX / 2, lastY / 2, uRow, uPix, uLen)
                || !fitsPlane(lastX / 2, lastY / 2, vRow, vPix, vLen)) return false;

        byte[] yArr = sd.yTmp = ensureByteBuf(sd.yTmp, yLen);
        byte[] uArr = sd.uTmp = ensureByteBuf(sd.uTmp, uLen);
        byte[] vArr = sd.vTmp = ensureByteBuf(sd.vTmp, vLen);
        yBuf.get(yArr, 0, yLen);
        uBuf.get(uArr, 0, uLen);
        vBuf.get(vArr, 0, vLen);
        yBuf.position(yPos);
        uBuf.position(uPos);
        vBuf.position(vPos);

        if (cW == dstW && cH == dstH && cLeft == 0 && cTop == 0
                && yPix == 1 && (uPix == 1 || uPix == 2) && (vPix == 1 || vPix == 2)) {
            int maxY = (dstH - 1) * yRow + (dstW - 1);
            int maxUvY = (dstH - 1) >> 1;
            int maxUvX = (dstW - 1) >> 1;
            int maxU = maxUvY * uRow + maxUvX * uPix;
            int maxV = maxUvY * vRow + maxUvX * vPix;
            if (maxY >= 0 && maxY < yLen && maxU >= 0 && maxU < uLen && maxV >= 0 && maxV < vLen) {
                int pairH = dstH & ~1;
                int pairW = dstW & ~1;
                for (int dy = 0; dy < pairH; dy += 2) {
                    int yOff0 = dy * yRow;
                    int yOff1 = yOff0 + yRow;
                    int uvY = dy >> 1;
                    int uOff = uvY * uRow;
                    int vOff = uvY * vRow;
                    int out0 = dy * dstW;
                    int out1 = out0 + dstW;
                    for (int dx = 0; dx < pairW; dx += 2) {
                        int uvX = dx >> 1;
                        int u = uArr[uOff + uvX * uPix] & 0xFF;
                        int v = vArr[vOff + uvX * vPix] & 0xFF;
                        int rv = RV_TAB[v];
                        int guv = GU_TAB[u] + GV_TAB[v];
                        int bu = BU_TAB[u];
                        outArgb[out0 + dx] = packRgb(Y_TAB[yArr[yOff0 + dx] & 0xFF], rv, guv, bu);
                        outArgb[out0 + dx + 1] = packRgb(Y_TAB[yArr[yOff0 + dx + 1] & 0xFF], rv, guv, bu);
                        outArgb[out1 + dx] = packRgb(Y_TAB[yArr[yOff1 + dx] & 0xFF], rv, guv, bu);
                        outArgb[out1 + dx + 1] = packRgb(Y_TAB[yArr[yOff1 + dx + 1] & 0xFF], rv, guv, bu);
                    }
                    if (pairW < dstW) {
                        int uvX = pairW >> 1;
                        int u = uArr[uOff + uvX * uPix] & 0xFF;
                        int v = vArr[vOff + uvX * vPix] & 0xFF;
                        int rv = RV_TAB[v];
                        int guv = GU_TAB[u] + GV_TAB[v];
                        int bu = BU_TAB[u];
                        outArgb[out0 + pairW] = packRgb(Y_TAB[yArr[yOff0 + pairW] & 0xFF], rv, guv, bu);
                        outArgb[out1 + pairW] = packRgb(Y_TAB[yArr[yOff1 + pairW] & 0xFF], rv, guv, bu);
                    }
                }
                if (pairH < dstH) {
                    int yOff0 = pairH * yRow;
                    int uvY = pairH >> 1;
                    int uOff = uvY * uRow;
                    int vOff = uvY * vRow;
                    int out0 = pairH * dstW;
                    for (int dx = 0; dx < dstW; dx++) {
                        int uvX = dx >> 1;
                        int u = uArr[uOff + uvX * uPix] & 0xFF;
                        int v = vArr[vOff + uvX * vPix] & 0xFF;
                        outArgb[out0 + dx] = packRgb(Y_TAB[yArr[yOff0 + dx] & 0xFF],
                                RV_TAB[v], GU_TAB[u] + GV_TAB[v], BU_TAB[u]);
                    }
                }
                return true;
            }
        }

        int[] xMap = sd.xMapTmp = ensureIntBuf(sd.xMapTmp, dstW);
        for (int dx = 0; dx < dstW; dx++) {
            xMap[dx] = cLeft + (int) (((long) dx * cW) / dstW);
        }
        for (int dy = 0; dy < dstH; dy++) {
            int sy = cTop + (int) (((long) dy * cH) / dstH);
            int uvY = sy >> 1;
            int yRowOff = sy * yRow;
            int uRowOff = uvY * uRow;
            int vRowOff = uvY * vRow;
            int outRow = dy * dstW;
            for (int dx = 0; dx < dstW; dx++) {
                int sx = xMap[dx];
                int uvX = sx >> 1;
                int yi = yRowOff + sx * yPix;
                int ui = uRowOff + uvX * uPix;
                int vi = vRowOff + uvX * vPix;
                int y = (yi >= 0 && yi < yLen) ? (yArr[yi] & 0xFF) : 16;
                int u = (ui >= 0 && ui < uLen) ? (uArr[ui] & 0xFF) : 128;
                int v = (vi >= 0 && vi < vLen) ? (vArr[vi] & 0xFF) : 128;
                outArgb[outRow + dx] = packRgb(Y_TAB[y], RV_TAB[v], GU_TAB[u] + GV_TAB[v], BU_TAB[u]);
            }
        }
        return true;
    }

    private static boolean convertYuvBufferToArgb(
            ByteBuffer buf, StreamDec sd, int colorFmt, int left, int top, int srcW, int srcH, int stride, int sliceH,
            int dstW, int dstH, int[] outArgb) {
        int base = buf.position();
        int lim = buf.limit();
        int total = lim - base;
        if ((long) stride * sliceH > total) return false;
        int ySize = stride * sliceH;
        if (total < ySize || ySize <= 0) return false;
        boolean semiPlanar = (colorFmt == COLOR_FORMAT_YUV420_SEMI_PLANAR
                || colorFmt == COLOR_FORMAT_YUV420_PACKED_SEMI_PLANAR);
        boolean planar = (colorFmt == COLOR_FORMAT_YUV420_PLANAR
                || colorFmt == COLOR_FORMAT_YUV420_PACKED_PLANAR);
        if (!semiPlanar && !planar) return false;

        int uvStride = planar ? (stride / 2 + stride % 2) : stride;
        int uPlane = ySize;
        long vOffset = ySize + (planar ? (long) uvStride * (sliceH / 2 + sliceH % 2) : 1L);
        int uvPix = planar ? 1 : 2;
        int lastX = (left + srcW - 1) / 2, lastY = (top + srcH - 1) / 2;
        if (vOffset >= total || (!planar && 2L * lastX + 1 >= stride)
                || !fitsPlane(lastX, lastY, uvStride, uvPix, total - (int) vOffset)) return false;
        int vPlane = (int) vOffset;
        byte[] arr = sd.yTmp = ensureByteBuf(sd.yTmp, total);
        buf.get(arr, 0, total);
        buf.position(base);

        if (left == 0 && top == 0 && srcW == dstW && srcH == dstH) {
            int maxY = (dstH - 1) * stride + (dstW - 1);
            int maxUvY = (dstH - 1) >> 1;
            int maxUvX = (dstW - 1) >> 1;
            int maxU = uPlane + maxUvY * uvStride + maxUvX * uvPix;
            int maxV = vPlane + maxUvY * uvStride + maxUvX * uvPix;
            if (maxY >= 0 && maxY < total && maxU >= 0 && maxU < total && maxV >= 0 && maxV < total) {
                int pairH = dstH & ~1;
                int pairW = dstW & ~1;
                for (int dy = 0; dy < pairH; dy += 2) {
                    int yOff0 = dy * stride;
                    int yOff1 = yOff0 + stride;
                    int uvY = dy >> 1;
                    int uOff = uPlane + uvY * uvStride;
                    int vOff = vPlane + uvY * uvStride;
                    int out0 = dy * dstW;
                    int out1 = out0 + dstW;
                    for (int dx = 0; dx < pairW; dx += 2) {
                        int uvStep = (dx >> 1) * uvPix;
                        int u = arr[uOff + uvStep] & 0xFF;
                        int v = arr[vOff + uvStep] & 0xFF;
                        int rv = RV_TAB[v];
                        int guv = GU_TAB[u] + GV_TAB[v];
                        int bu = BU_TAB[u];
                        outArgb[out0 + dx] = packRgb(Y_TAB[arr[yOff0 + dx] & 0xFF], rv, guv, bu);
                        outArgb[out0 + dx + 1] = packRgb(Y_TAB[arr[yOff0 + dx + 1] & 0xFF], rv, guv, bu);
                        outArgb[out1 + dx] = packRgb(Y_TAB[arr[yOff1 + dx] & 0xFF], rv, guv, bu);
                        outArgb[out1 + dx + 1] = packRgb(Y_TAB[arr[yOff1 + dx + 1] & 0xFF], rv, guv, bu);
                    }
                    if (pairW < dstW) {
                        int uvStep = (pairW >> 1) * uvPix;
                        int u = arr[uOff + uvStep] & 0xFF;
                        int v = arr[vOff + uvStep] & 0xFF;
                        int rv = RV_TAB[v];
                        int guv = GU_TAB[u] + GV_TAB[v];
                        int bu = BU_TAB[u];
                        outArgb[out0 + pairW] = packRgb(Y_TAB[arr[yOff0 + pairW] & 0xFF], rv, guv, bu);
                        outArgb[out1 + pairW] = packRgb(Y_TAB[arr[yOff1 + pairW] & 0xFF], rv, guv, bu);
                    }
                }
                if (pairH < dstH) {
                    int yOff0 = pairH * stride;
                    int uvY = pairH >> 1;
                    int uOff = uPlane + uvY * uvStride;
                    int vOff = vPlane + uvY * uvStride;
                    int out0 = pairH * dstW;
                    for (int dx = 0; dx < dstW; dx++) {
                        int uvStep = (dx >> 1) * uvPix;
                        int u = arr[uOff + uvStep] & 0xFF;
                        int v = arr[vOff + uvStep] & 0xFF;
                        outArgb[out0 + dx] = packRgb(Y_TAB[arr[yOff0 + dx] & 0xFF],
                                RV_TAB[v], GU_TAB[u] + GV_TAB[v], BU_TAB[u]);
                    }
                }
                return true;
            }
        }

        int[] xMap = sd.xMapTmp = ensureIntBuf(sd.xMapTmp, dstW);
        for (int dx = 0; dx < dstW; dx++) {
            xMap[dx] = left + (int) (((long) dx * srcW) / dstW);
        }
        for (int dy = 0; dy < dstH; dy++) {
            int sy = top + (int) (((long) dy * srcH) / dstH);
            int uvY = sy >> 1;
            int yRowOff = sy * stride;
            int uRowOff = uPlane + uvY * uvStride;
            int vRowOff = vPlane + uvY * uvStride;
            int outRow = dy * dstW;
            for (int dx = 0; dx < dstW; dx++) {
                int sx = xMap[dx];
                int uvStep = (sx >> 1) * uvPix;
                int yi = yRowOff + sx;
                int ui = uRowOff + uvStep;
                int vi = vRowOff + uvStep;
                int y = (yi < total) ? (arr[yi] & 0xFF) : 16;
                int u = (ui < total) ? (arr[ui] & 0xFF) : 128;
                int v = (vi < total) ? (arr[vi] & 0xFF) : 128;
                outArgb[outRow + dx] = packRgb(Y_TAB[y], RV_TAB[v], GU_TAB[u] + GV_TAB[v], BU_TAB[u]);
            }
        }
        return true;
    }
}
