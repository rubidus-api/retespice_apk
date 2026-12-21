/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Opus audio decoder bridge using Android MediaCodec (API 21+).
 * Pass-1 isolated: zero references to org.retespice.core.* or floor classes.
 * Floor code must call only behind Build.VERSION.SDK_INT >= 21.
 */
public final class OpusModern {

    private static final String MIME_OPUS = "audio/opus";

    private OpusModern() {}

    private static final class Handle {
        MediaCodec codec;
        long ptsUs;

        void release() {
            if (codec != null) {
                try { codec.stop(); } catch (Throwable ignored) {}
                try { codec.release(); } catch (Throwable ignored) {}
                codec = null;
            }
        }
    }

    public static boolean probeOpusDecoder() {
        try {
            MediaCodecInfo[] infos = new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos();
            if (infos == null) return false;
            for (int i = 0; i < infos.length; i++) {
                MediaCodecInfo info = infos[i];
                if (info == null || info.isEncoder()) continue;
                String[] types = info.getSupportedTypes();
                if (types == null) continue;
                for (int j = 0; j < types.length; j++) {
                    if (MIME_OPUS.equalsIgnoreCase(types[j])) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
            return false;
        }
        return false;
    }

    public static Object createDecoder(int sampleRate, int channels) {
        if (sampleRate <= 0 || channels < 1 || channels > 2) return null;
        MediaCodec codec = null;
        try {
            // RFC 7845 OpusHead (19 bytes)
            ByteBuffer head = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN);
            head.put(new byte[] { 'O', 'p', 'u', 's', 'H', 'e', 'a', 'd' });
            head.put((byte) 1);           // version
            head.put((byte) channels);    // channel count
            head.putShort((short) 312);   // pre-skip (typical 6.5 ms @ 48 kHz)
            head.putInt(sampleRate);      // input sample rate
            head.putShort((short) 0);     // output gain
            head.put((byte) 0);           // channel mapping family 0
            head.flip();

            // CSD-1: codec delay in nanoseconds (6.5 ms)
            ByteBuffer csd1 = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
            csd1.putLong(6500000L);
            csd1.flip();

            // CSD-2: seek pre-roll in nanoseconds (80 ms)
            ByteBuffer csd2 = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
            csd2.putLong(80000000L);
            csd2.flip();

            MediaFormat fmt = MediaFormat.createAudioFormat(MIME_OPUS, sampleRate, channels);
            fmt.setByteBuffer("csd-0", head);
            fmt.setByteBuffer("csd-1", csd1);
            fmt.setByteBuffer("csd-2", csd2);

            codec = MediaCodec.createDecoderByType(MIME_OPUS);
            codec.configure(fmt, null, null, 0);
            codec.start();

            Handle h = new Handle();
            h.codec = codec;
            return h;
        } catch (Throwable ignored) {
            if (codec != null) {
                try { codec.release(); } catch (Throwable ignored2) {}
            }
            return null;
        }
    }

    public static byte[] decodePacket(Object handleObj, byte[] data, int off, int len) {
        if (!(handleObj instanceof Handle) || data == null || off < 0 || len <= 0 || off + len > data.length) {
            return null;
        }
        Handle h = (Handle) handleObj;
        MediaCodec codec = h.codec;
        if (codec == null) return null;
        synchronized (h) {
            try {
                int inIdx = codec.dequeueInputBuffer(10000L);
                if (inIdx >= 0) {
                    ByteBuffer inBuf = codec.getInputBuffer(inIdx);
                    if (inBuf == null || inBuf.capacity() < len) return null;
                    inBuf.clear();
                    inBuf.put(data, off, len);
                    codec.queueInputBuffer(inIdx, 0, len, h.ptsUs, 0);
                    h.ptsUs += 20000L;
                }
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                ByteArrayOutputStream out = null;
                byte[] scratch = null;
                for (int tries = 0; tries < 6; tries++) {
                    int outIdx = codec.dequeueOutputBuffer(info, tries == 0 ? 10000L : 1000L);
                    if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) break;
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue;
                    if (outIdx >= 0) {
                        ByteBuffer ob = codec.getOutputBuffer(outIdx);
                        if (ob != null && info.size > 0) {
                            if (out == null) out = new ByteArrayOutputStream(info.size);
                            if (scratch == null || scratch.length < info.size) {
                                scratch = new byte[info.size];
                            }
                            ob.position(info.offset);
                            ob.limit(info.offset + info.size);
                            ob.get(scratch, 0, info.size);
                            out.write(scratch, 0, info.size);
                        }
                        codec.releaseOutputBuffer(outIdx, false);
                    }
                }
                return out == null ? new byte[0] : out.toByteArray();
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    public static void destroy(Object handleObj) {
        if (!(handleObj instanceof Handle)) return;
        Handle h = (Handle) handleObj;
        synchronized (h) {
            h.release();
        }
    }
}
