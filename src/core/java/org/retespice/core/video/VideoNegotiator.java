/* SPDX-License-Identifier: MIT */
package org.retespice.core.video;

import org.retespice.core.proto.SpiceProto;

/**
 * Pure-Java SPICE Display video codec negotiation & auto-drop policy.
 * Exact port of rubraspice/src/core/rs_video.h & rs_video.c.
 */
public final class VideoNegotiator {

    public static final int AUTO_DROP_THRESHOLD = 3;

    public static final int[] PREF_ORDER = new int[] {
        SpiceProto.VIDEO_CODEC_H264,
        SpiceProto.VIDEO_CODEC_VP9,
        SpiceProto.VIDEO_CODEC_VP8,
        SpiceProto.VIDEO_CODEC_H265,
        SpiceProto.VIDEO_CODEC_MJPEG
    };

    public enum Verdict {
        NONE,
        SERVER_GST,
        SERVER_MJPEG,
        MJPEG_ONLY
    }

    private VideoNegotiator() {}

    public static int bit(int codec) {
        return (codec >= 0 && codec < 31) ? (1 << codec) : 0;
    }

    /** STREAM_REPORT is announced only on request: the server then changes quality and rate by it. */
    public static int displayCaps(int decodableMask, boolean streamReport) {
        int caps = displayCaps(decodableMask);
        return streamReport ? caps | (1 << SpiceProto.DISPLAY_CAP_STREAM_REPORT) : caps;
    }

    public static int displayCaps(int decodableMask) {
        int caps = (1 << SpiceProto.DISPLAY_CAP_SIZED_STREAM)
                | (1 << SpiceProto.DISPLAY_CAP_MONITORS_CONFIG)
                | (1 << SpiceProto.DISPLAY_CAP_LZ4_COMPRESSION)
                | (1 << SpiceProto.DISPLAY_CAP_PREF_COMPRESSION)
                | (1 << SpiceProto.DISPLAY_CAP_MULTI_CODEC)
                | (1 << SpiceProto.DISPLAY_CAP_CODEC_MJPEG)
                | (1 << SpiceProto.DISPLAY_CAP_PREF_VIDEO_CODEC_TYPE);
        if ((decodableMask & bit(SpiceProto.VIDEO_CODEC_VP8)) != 0) {
            caps |= (1 << SpiceProto.DISPLAY_CAP_CODEC_VP8);
        }
        if ((decodableMask & bit(SpiceProto.VIDEO_CODEC_H264)) != 0) {
            caps |= (1 << SpiceProto.DISPLAY_CAP_CODEC_H264);
        }
        if ((decodableMask & bit(SpiceProto.VIDEO_CODEC_VP9)) != 0) {
            caps |= (1 << SpiceProto.DISPLAY_CAP_CODEC_VP9);
        }
        if ((decodableMask & bit(SpiceProto.VIDEO_CODEC_H265)) != 0) {
            caps |= (1 << SpiceProto.DISPLAY_CAP_CODEC_H265);
        }
        return caps;
    }

    public static byte[] preferenceOrder(int decodableMask, int droppedMask) {
        int usable = decodableMask & ~droppedMask;
        int count = 1; /* MJPEG is always included last */
        for (int i = 0; i < PREF_ORDER.length; i++) {
            int c = PREF_ORDER[i];
            if (c != SpiceProto.VIDEO_CODEC_MJPEG && (usable & bit(c)) != 0) {
                count++;
            }
        }
        byte[] out = new byte[count];
        int p = 0;
        for (int i = 0; i < PREF_ORDER.length; i++) {
            int c = PREF_ORDER[i];
            if (c != SpiceProto.VIDEO_CODEC_MJPEG && (usable & bit(c)) != 0) {
                out[p++] = (byte) c;
            }
        }
        out[p] = (byte) SpiceProto.VIDEO_CODEC_MJPEG;
        return out;
    }

    public static Verdict judgeStream(int streamCodec, int preferredFirst) {
        if (preferredFirst <= 0 || preferredFirst == SpiceProto.VIDEO_CODEC_MJPEG) {
            return Verdict.MJPEG_ONLY;
        }
        if (streamCodec == SpiceProto.VIDEO_CODEC_MJPEG) {
            return Verdict.SERVER_MJPEG;
        }
        return Verdict.SERVER_GST;
    }

    /** One instance per stream generation. Waiting for output is not a failure. */
    public static final class Health {
        private int consecutive;
        public void record(int result) {
            if (result == 0) consecutive = 0;
            else if (result < 0 && consecutive < Integer.MAX_VALUE) consecutive++;
        }
        public int errors() { return consecutive; }
    }

    public static boolean shouldDrop(int codec, long errorCount, long frameCount, int threshold) {
        if (codec <= 0 || codec == SpiceProto.VIDEO_CODEC_MJPEG || codec > SpiceProto.VIDEO_CODEC_H265) {
            return false;
        }
        return frameCount == 0L && errorCount >= threshold;
    }

    public static String codecName(int codec) {
        switch (codec) {
            case SpiceProto.VIDEO_CODEC_MJPEG: return "MJPEG";
            case SpiceProto.VIDEO_CODEC_VP8: return "VP8";
            case SpiceProto.VIDEO_CODEC_H264: return "H264";
            case SpiceProto.VIDEO_CODEC_VP9: return "VP9";
            case SpiceProto.VIDEO_CODEC_H265: return "H265";
            default: return "NONE";
        }
    }

    public static String maskText(int mask) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < PREF_ORDER.length; i++) {
            int c = PREF_ORDER[i];
            if (c != SpiceProto.VIDEO_CODEC_MJPEG && (mask & bit(c)) != 0) {
                if (sb.length() > 0) sb.append(',');
                sb.append(codecName(c));
            }
        }
        if (sb.length() == 0) return "none (MJPEG only)";
        return sb.toString();
    }

    public static String verdictText(Verdict v) {
        if (v == null) return "none";
        switch (v) {
            case SERVER_GST: return "GStreamer HW/SW";
            case SERVER_MJPEG: return "server fell back to MJPEG";
            case MJPEG_ONLY: return "MJPEG only";
            default: return "none";
        }
    }
}
