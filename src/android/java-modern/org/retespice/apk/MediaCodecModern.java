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
    private static final int COLOR_FORMAT_YUV420_SEMI_PLANAR = 21;
    private static final int COLOR_FORMAT_YUV420_FLEXIBLE = 0x7F420888;

    private MediaCodecModern() {}

    private static final class StreamDec {
        MediaCodec codec;
        int codecType;
        int width;
        int height;
        long ptsUs;
        MediaFormat outputFormat;
        String decoderName = "";

        void release() {
            if (codec != null) {
                try { codec.stop(); } catch (Throwable ignored) {}
                try { codec.release(); } catch (Throwable ignored) {}
                codec = null;
            }
            outputFormat = null;
        }
    }

    private static final class Context {
        final Map<Integer, StreamDec> streams = new HashMap<Integer, StreamDec>();
        volatile String lastDecoderName = "";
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
                || off < 0 || len <= 0 || off + len > data.length
                || w <= 0 || h <= 0 || outArgb.length < w * h) {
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

                int inIdx = codec.dequeueInputBuffer(10000L);
                if (inIdx >= 0) {
                    ByteBuffer inBuf = (Build.VERSION.SDK_INT >= 21)
                            ? codec.getInputBuffer(inIdx)
                            : codec.getInputBuffers()[inIdx];
                    if (inBuf == null || inBuf.capacity() < len) {
                        return VIDEO_ERR;
                    }
                    inBuf.clear();
                    inBuf.put(data, off, len);
                    codec.queueInputBuffer(inIdx, 0, len, sd.ptsUs, 0);
                    sd.ptsUs += 33333L;
                }

                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                boolean gotFrame = false;
                for (int tries = 0; tries < 4; tries++) {
                    int outIdx = codec.dequeueOutputBuffer(info, tries == 0 ? 15000L : 2000L);
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        sd.outputFormat = codec.getOutputFormat();
                        continue;
                    }
                    if (outIdx == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) {
                        continue;
                    }
                    if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        break;
                    }
                    if (outIdx >= 0) {
                        boolean converted = false;
                        if (info.size > 0 || Build.VERSION.SDK_INT >= 21) {
                            converted = extractArgb(codec, outIdx, sd.outputFormat, w, h, outArgb);
                        }
                        codec.releaseOutputBuffer(outIdx, false);
                        if (converted) {
                            gotFrame = true;
                        }
                    }
                }
                return gotFrame ? VIDEO_OK : VIDEO_AGAIN;
            } catch (Throwable t) {
                if (sd != null) {
                    sd.release();
                    ctx.streams.remove(Integer.valueOf(streamId));
                }
                return VIDEO_ERR;
            }
        }
    }

    private static StreamDec openDecoder(String mime, int codecType, int w, int h) throws Exception {
        MediaCodec codec = MediaCodec.createDecoderByType(mime);
        MediaFormat fmt = MediaFormat.createVideoFormat(mime, w, h);
        if (Build.VERSION.SDK_INT >= 21) {
            fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, COLOR_FORMAT_YUV420_FLEXIBLE);
        }
        codec.configure(fmt, null, null, 0);
        codec.start();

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

    @SuppressWarnings("deprecation")
    private static boolean extractArgb(
            MediaCodec codec, int outIdx, MediaFormat fmt, int dstW, int dstH, int[] outArgb) {
        if (Build.VERSION.SDK_INT >= 21) {
            Image img = null;
            try {
                img = codec.getOutputImage(outIdx);
                if (img != null && img.getPlanes() != null && img.getPlanes().length >= 3) {
                    return convertImageToArgb(img, dstW, dstH, outArgb);
                }
            } catch (Throwable ignored) {
                /* fall through to ByteBuffer path */
            } finally {
                if (img != null) {
                    try { img.close(); } catch (Throwable ignored) {}
                }
            }
        }
        ByteBuffer buf = (Build.VERSION.SDK_INT >= 21)
                ? codec.getOutputBuffer(outIdx)
                : codec.getOutputBuffers()[outIdx];
        if (buf == null || fmt == null) return false;
        int srcW = fmt.containsKey(MediaFormat.KEY_WIDTH) ? fmt.getInteger(MediaFormat.KEY_WIDTH) : dstW;
        int srcH = fmt.containsKey(MediaFormat.KEY_HEIGHT) ? fmt.getInteger(MediaFormat.KEY_HEIGHT) : dstH;
        int stride = (Build.VERSION.SDK_INT >= 23 && fmt.containsKey(MediaFormat.KEY_STRIDE))
                ? fmt.getInteger(MediaFormat.KEY_STRIDE)
                : (fmt.containsKey("stride") ? fmt.getInteger("stride") : srcW);
        int sliceH = (Build.VERSION.SDK_INT >= 23 && fmt.containsKey(MediaFormat.KEY_SLICE_HEIGHT))
                ? fmt.getInteger(MediaFormat.KEY_SLICE_HEIGHT)
                : (fmt.containsKey("slice-height") ? fmt.getInteger("slice-height") : srcH);
        if (stride < srcW) stride = srcW;
        if (sliceH < srcH) sliceH = srcH;
        int colorFmt = fmt.containsKey(MediaFormat.KEY_COLOR_FORMAT)
                ? fmt.getInteger(MediaFormat.KEY_COLOR_FORMAT)
                : COLOR_FORMAT_YUV420_SEMI_PLANAR;
        return convertYuvBufferToArgb(buf, colorFmt, srcW, srcH, stride, sliceH, dstW, dstH, outArgb);
    }

    private static boolean convertImageToArgb(Image img, int dstW, int dstH, int[] outArgb) {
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

        int yBase = yBuf.position();
        int uBase = uBuf.position();
        int vBase = vBuf.position();
        int yLim = yBuf.limit();
        int uLim = uBuf.limit();
        int vLim = vBuf.limit();

        for (int dy = 0; dy < dstH; dy++) {
            int sy = cTop + (int) (((long) dy * cH) / dstH);
            int uvY = sy >> 1;
            int outRow = dy * dstW;
            for (int dx = 0; dx < dstW; dx++) {
                int sx = cLeft + (int) (((long) dx * cW) / dstW);
                int uvX = sx >> 1;
                int yi = yBase + sy * yRow + sx * yPix;
                int ui = uBase + uvY * uRow + uvX * uPix;
                int vi = vBase + uvY * vRow + uvX * vPix;
                int y = (yi >= yBase && yi < yLim) ? (yBuf.get(yi) & 0xFF) : 16;
                int u = (ui >= uBase && ui < uLim) ? (uBuf.get(ui) & 0xFF) : 128;
                int v = (vi >= vBase && vi < vLim) ? (vBuf.get(vi) & 0xFF) : 128;
                outArgb[outRow + dx] = yuvToArgb(y, u, v);
            }
        }
        return true;
    }

    private static boolean convertYuvBufferToArgb(
            ByteBuffer buf, int colorFmt, int srcW, int srcH, int stride, int sliceH,
            int dstW, int dstH, int[] outArgb) {
        int base = buf.position();
        int lim = buf.limit();
        int ySize = stride * sliceH;
        if (base + ySize > lim) return false;
        boolean semiPlanar = (colorFmt == COLOR_FORMAT_YUV420_SEMI_PLANAR);
        boolean planar = (colorFmt == COLOR_FORMAT_YUV420_PLANAR);
        if (!semiPlanar && !planar) return false;

        int uvStride = planar ? (stride >> 1) : stride;
        int uPlane = base + ySize;
        int vPlane = planar ? (uPlane + uvStride * (sliceH >> 1)) : (uPlane + 1);

        for (int dy = 0; dy < dstH; dy++) {
            int sy = (int) (((long) dy * srcH) / dstH);
            int uvY = sy >> 1;
            int outRow = dy * dstW;
            for (int dx = 0; dx < dstW; dx++) {
                int sx = (int) (((long) dx * srcW) / dstW);
                int uvX = sx >> 1;
                int yi = base + sy * stride + sx;
                int ui, vi;
                if (planar) {
                    ui = uPlane + uvY * uvStride + uvX;
                    vi = vPlane + uvY * uvStride + uvX;
                } else {
                    ui = uPlane + uvY * uvStride + (uvX << 1);
                    vi = ui + 1;
                }
                int y = (yi < lim) ? (buf.get(yi) & 0xFF) : 16;
                int u = (ui < lim) ? (buf.get(ui) & 0xFF) : 128;
                int v = (vi < lim) ? (buf.get(vi) & 0xFF) : 128;
                outArgb[outRow + dx] = yuvToArgb(y, u, v);
            }
        }
        return true;
    }

    private static int yuvToArgb(int y, int u, int v) {
        int c = y - 16;
        if (c < 0) c = 0;
        int d = u - 128;
        int e = v - 128;
        int r = (298 * c + 409 * e + 128) >> 8;
        int g = (298 * c - 100 * d - 208 * e + 128) >> 8;
        int b = (298 * c + 516 * d + 128) >> 8;
        if (r < 0) r = 0; else if (r > 255) r = 255;
        if (g < 0) g = 0; else if (g > 255) g = 255;
        if (b < 0) b = 0; else if (b > 255) b = 255;
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }
}
