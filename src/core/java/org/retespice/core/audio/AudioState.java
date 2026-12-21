/* SPDX-License-Identifier: MIT */
package org.retespice.core.audio;

import org.retespice.core.proto.SpiceProto;

/**
 * Pure-Java SPICE Playback & Record channel state machines and S16 PCM helpers.
 * Zero android.* imports; matches rubraspice/src/core/rs_audio.h & rs_audio.c.
 */
public final class AudioState {

    public static final int MIN_FREQ = 8000;
    public static final int MAX_FREQ = 192000;
    public static final int MAX_CHANNELS = 2;
    public static final int MAX_VOL_CHANNELS = 8;
    public static final int MAX_PACKET_BYTES = 1024 * 1024;

    private AudioState() {}

    public interface PlaybackCallbacks {
        void onStart(int channels, int freq, int mode);
        void onStop();
        void onMode(int mode);
        void onData(long timeMs, int mode, byte[] data, int off, int len);
        void onVolume(int nchannels, int[] vol);
        void onMute(boolean muted);
    }

    public static final class PlaybackState {
        public boolean started;
        public int mode = SpiceProto.AUDIO_DATA_MODE_RAW;
        public int channels;
        public int format;
        public int frequency;
        public boolean muted;
        public int nvolume;
        public final int[] volume = new int[MAX_VOL_CHANNELS];
        public long latencyMs;
        public long packetsRx;
        public long bytesRx;
        public long framesRx;

        public void handleMsg(int msgType, byte[] body, PlaybackCallbacks cbs) {
            byte[] b = body == null ? new byte[0] : body;
            switch (msgType) {
                case SpiceProto.MSG_PLAYBACK_MODE: {
                    if (b.length < 6) {
                        throw new IllegalArgumentException("PLAYBACK_MODE too short");
                    }
                    int m = SpiceProto.getU16LE(b, 4);
                    if (m == SpiceProto.AUDIO_DATA_MODE_INVALID) {
                        throw new IllegalArgumentException("invalid playback mode");
                    }
                    if (m != SpiceProto.AUDIO_DATA_MODE_RAW && m != SpiceProto.AUDIO_DATA_MODE_OPUS) {
                        throw new UnsupportedOperationException("unsupported playback mode: " + modeName(m));
                    }
                    this.mode = m;
                    if (cbs != null) cbs.onMode(m);
                    break;
                }
                case SpiceProto.MSG_PLAYBACK_START: {
                    if (b.length < 10) {
                        throw new IllegalArgumentException("PLAYBACK_START too short");
                    }
                    long ch = SpiceProto.getU32LE(b, 0);
                    int fmt = SpiceProto.getU16LE(b, 4);
                    long freq = SpiceProto.getU32LE(b, 6);
                    if (ch < 1L || ch > MAX_CHANNELS
                            || fmt != SpiceProto.AUDIO_FMT_S16
                            || freq < MIN_FREQ || freq > MAX_FREQ) {
                        throw new IllegalArgumentException(
                                "invalid PLAYBACK_START ch=" + ch + " fmt=" + fmt + " freq=" + freq);
                    }
                    this.started = true;
                    this.channels = (int) ch;
                    this.format = fmt;
                    this.frequency = (int) freq;
                    if (cbs != null) cbs.onStart(this.channels, this.frequency, this.mode);
                    break;
                }
                case SpiceProto.MSG_PLAYBACK_STOP:
                    this.started = false;
                    if (cbs != null) cbs.onStop();
                    break;
                case SpiceProto.MSG_PLAYBACK_DATA: {
                    if (b.length < 4 || b.length > MAX_PACKET_BYTES) {
                        throw new IllegalArgumentException("invalid PLAYBACK_DATA size: " + b.length);
                    }
                    long timeMs = SpiceProto.getU32LE(b, 0);
                    int plen = b.length - 4;
                    this.packetsRx++;
                    this.bytesRx += plen;
                    if (this.mode == SpiceProto.AUDIO_DATA_MODE_RAW && this.channels > 0) {
                        this.framesRx += plen / (this.channels * 2L);
                    }
                    if (plen > 0 && cbs != null) {
                        cbs.onData(timeMs, this.mode, b, 4, plen);
                    }
                    break;
                }
                case SpiceProto.MSG_PLAYBACK_VOLUME: {
                    this.nvolume = parseVolume(b, this.volume);
                    if (cbs != null) cbs.onVolume(this.nvolume, this.volume);
                    break;
                }
                case SpiceProto.MSG_PLAYBACK_MUTE: {
                    if (b.length < 1) {
                        throw new IllegalArgumentException("PLAYBACK_MUTE too short");
                    }
                    this.muted = (b[0] != 0);
                    if (cbs != null) cbs.onMute(this.muted);
                    break;
                }
                case SpiceProto.MSG_PLAYBACK_LATENCY: {
                    if (b.length < 4) {
                        throw new IllegalArgumentException("PLAYBACK_LATENCY too short");
                    }
                    this.latencyMs = SpiceProto.getU32LE(b, 0);
                    break;
                }
                default:
                    break;
            }
        }
    }

    public interface RecordCallbacks {
        void onStart(int channels, int freq);
        void onStop();
        void onVolume(int nchannels, int[] vol);
        void onMute(boolean muted);
    }

    public static final class RecordState {
        public boolean started;
        public int mode = SpiceProto.AUDIO_DATA_MODE_RAW;
        public int channels;
        public int format;
        public int frequency;
        public boolean muted;
        public int nvolume;
        public final int[] volume = new int[MAX_VOL_CHANNELS];
        public long packetsTx;
        public long bytesTx;

        public void handleMsg(int msgType, byte[] body, RecordCallbacks cbs) {
            byte[] b = body == null ? new byte[0] : body;
            switch (msgType) {
                case SpiceProto.MSG_RECORD_START: {
                    if (b.length < 10) {
                        throw new IllegalArgumentException("RECORD_START too short");
                    }
                    long ch = SpiceProto.getU32LE(b, 0);
                    int fmt = SpiceProto.getU16LE(b, 4);
                    long freq = SpiceProto.getU32LE(b, 6);
                    if (ch < 1L || ch > MAX_CHANNELS
                            || fmt != SpiceProto.AUDIO_FMT_S16
                            || freq < MIN_FREQ || freq > MAX_FREQ) {
                        throw new IllegalArgumentException(
                                "invalid RECORD_START ch=" + ch + " fmt=" + fmt + " freq=" + freq);
                    }
                    this.started = true;
                    this.channels = (int) ch;
                    this.format = fmt;
                    this.frequency = (int) freq;
                    if (cbs != null) cbs.onStart(this.channels, this.frequency);
                    break;
                }
                case SpiceProto.MSG_RECORD_STOP:
                    this.started = false;
                    if (cbs != null) cbs.onStop();
                    break;
                case SpiceProto.MSG_RECORD_VOLUME: {
                    this.nvolume = parseVolume(b, this.volume);
                    if (cbs != null) cbs.onVolume(this.nvolume, this.volume);
                    break;
                }
                case SpiceProto.MSG_RECORD_MUTE: {
                    if (b.length < 1) {
                        throw new IllegalArgumentException("RECORD_MUTE too short");
                    }
                    this.muted = (b[0] != 0);
                    if (cbs != null) cbs.onMute(this.muted);
                    break;
                }
                default:
                    break;
            }
        }
    }

    private static int parseVolume(byte[] body, int[] outVol) {
        if (body == null || body.length < 1) {
            throw new IllegalArgumentException("AUDIO_VOLUME too short");
        }
        int n = body[0] & 0xFF;
        if (body.length < 1 + n * 2) {
            throw new IllegalArgumentException("AUDIO_VOLUME truncated");
        }
        int copyN = Math.min(n, MAX_VOL_CHANNELS);
        for (int i = 0; i < copyN; i++) {
            outVol[i] = SpiceProto.getU16LE(body, 1 + i * 2);
        }
        return copyN;
    }

    public static byte[] encodeRecordMode(long timeMs, int mode) {
        byte[] out = new byte[6];
        SpiceProto.putU32LE(out, 0, timeMs);
        SpiceProto.putU16LE(out, 4, mode);
        return out;
    }

    public static byte[] encodeRecordStartMark(long timeMs) {
        byte[] out = new byte[4];
        SpiceProto.putU32LE(out, 0, timeMs);
        return out;
    }

    public static byte[] encodeRecordData(long timeMs, byte[] payload, int off, int len) {
        if (len < 0 || len > MAX_PACKET_BYTES - 4) {
            throw new IllegalArgumentException("invalid record packet length: " + len);
        }
        if (len > 0 && (payload == null || off < 0 || off + len > payload.length)) {
            throw new IllegalArgumentException("invalid record payload bounds");
        }
        byte[] out = new byte[4 + len];
        SpiceProto.putU32LE(out, 0, timeMs);
        if (len > 0) {
            System.arraycopy(payload, off, out, 4, len);
        }
        return out;
    }

    public static String modeName(int mode) {
        switch (mode) {
            case SpiceProto.AUDIO_DATA_MODE_RAW: return "PCM";
            case SpiceProto.AUDIO_DATA_MODE_OPUS: return "Opus";
            case SpiceProto.AUDIO_DATA_MODE_CELT_0_5_1: return "CELT";
            default: return "unknown";
        }
    }

    public static float volumeToFloat(int nchannels, int[] vol) {
        if (nchannels <= 0 || vol == null) return 1.0f;
        int n = Math.min(nchannels, vol.length);
        if (n == 0) return 1.0f;
        long sum = 0L;
        for (int i = 0; i < n; i++) {
            sum += (vol[i] & 0xFFFF);
        }
        float avg = (float) sum / (n * 65535.0f);
        if (avg < 0.0f) return 0.0f;
        if (avg > 1.0f) return 1.0f;
        return avg;
    }

    /**
     * Scales signed 16-bit LE PCM samples in [off, off+len) into dst[0..len).
     * Odd trailing byte (if any) is copied/zeroed safely.
     */
    public static int scalePcmS16Le(byte[] src, int off, int len, float gain, boolean muted, byte[] dst) {
        if (src == null || dst == null || len <= 0) return 0;
        int n = Math.min(len, Math.min(src.length - off, dst.length));
        if (n <= 0) return 0;
        if (muted || gain <= 0.0001f) {
            for (int i = 0; i < n; i++) dst[i] = 0;
            return n;
        }
        if (gain >= 0.999f) {
            System.arraycopy(src, off, dst, 0, n);
            return n;
        }
        int pairs = n / 2;
        for (int i = 0; i < pairs; i++) {
            int p = off + i * 2;
            short s = (short) ((src[p] & 0xFF) | ((src[p + 1] & 0xFF) << 8));
            int scaled = Math.round(s * gain);
            if (scaled > 32767) scaled = 32767;
            else if (scaled < -32768) scaled = -32768;
            dst[i * 2] = (byte) (scaled & 0xFF);
            dst[i * 2 + 1] = (byte) ((scaled >>> 8) & 0xFF);
        }
        if ((n & 1) != 0) dst[n - 1] = 0;
        return n;
    }
}
