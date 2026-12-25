/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Build;

import org.retespice.core.audio.AudioState;
import org.retespice.core.proto.SpiceProto;

/**
 * Android AudioTrack PCM playback engine (API 9+ safe) with optional OpusModern (API 21+).
 */
final class AudioPlaybackEngine {

    private AudioTrack track;
    private static final int MAX_OPUS_RESTARTS = 5;

    private Object opusHandle;
    private int opusRestarts; /* in a row */
    private int curChannels;
    private int curFreq;
    private float volumeGain = 1.0f;
    private boolean serverMuted;
    private volatile boolean localMuted;
    private byte[] scratch;

    synchronized void start(int channels, int freq, int mode) {
        stop();
        int chMask = (channels == 1)
                ? AudioFormat.CHANNEL_OUT_MONO
                : AudioFormat.CHANNEL_OUT_STEREO;
        int minBuf = AudioTrack.getMinBufferSize(freq, chMask, AudioFormat.ENCODING_PCM_16BIT);
        if (minBuf <= 0) {
            minBuf = Math.max(4096, freq / 25 * channels * 2);
        }
        int bufBytes = Math.max(minBuf * 2, 8192);
        AudioTrack t = new AudioTrack(
                AudioManager.STREAM_MUSIC,
                freq,
                chMask,
                AudioFormat.ENCODING_PCM_16BIT,
                bufBytes,
                AudioTrack.MODE_STREAM);
        if (t.getState() != AudioTrack.STATE_INITIALIZED) {
            t.release();
            return;
        }
        if (mode == SpiceProto.AUDIO_DATA_MODE_OPUS && Build.VERSION.SDK_INT >= 21) {
            opusHandle = OpusModern.createDecoder(freq, channels);
        }
        opusRestarts = 0;
        this.track = t;
        this.curChannels = channels;
        this.curFreq = freq;
        try {
            t.play();
        } catch (IllegalStateException ex) {
            stop();
        }
    }

    synchronized void writeData(int mode, byte[] data, int off, int len) {
        AudioTrack t = this.track;
        if (t == null || data == null || len <= 0) return;

        byte[] pcm = data;
        int pOff = off;
        int pLen = len;
        if (mode == SpiceProto.AUDIO_DATA_MODE_OPUS) {
            if (Build.VERSION.SDK_INT < 21 || opusHandle == null) {
                return;
            }
            byte[] decoded = OpusModern.decodePacket(opusHandle, data, off, len);
            if (decoded == null) {
                // A codec in the error state never recovers, so a new one takes the next packet.
                OpusModern.destroy(opusHandle);
                opusHandle = opusRestarts++ < MAX_OPUS_RESTARTS
                        ? OpusModern.createDecoder(curFreq, curChannels) : null;
                return;
            }
            opusRestarts = 0;
            if (decoded.length == 0) return;
            pcm = decoded;
            pOff = 0;
            pLen = decoded.length;
        } else if (mode != SpiceProto.AUDIO_DATA_MODE_RAW) {
            return;
        }

        boolean muted = serverMuted || localMuted;
        if (!muted && volumeGain >= 0.999f) {
            t.write(pcm, pOff, pLen);
            return;
        }
        if (scratch == null || scratch.length < pLen) {
            scratch = new byte[pLen];
        }
        int n = AudioState.scalePcmS16Le(pcm, pOff, pLen, volumeGain, muted, scratch);
        if (n > 0) {
            t.write(scratch, 0, n);
        }
    }

    synchronized void setVolume(float gain) {
        this.volumeGain = gain < 0f ? 0f : (gain > 1f ? 1f : gain);
    }

    synchronized void setServerMute(boolean muted) {
        this.serverMuted = muted;
    }

    void setLocalMute(boolean muted) {
        this.localMuted = muted;
    }

    boolean isLocalMuted() {
        return localMuted;
    }

    synchronized int sampleRate() { return curFreq; }
    synchronized int channels() { return curChannels; }

    synchronized void stop() {
        if (track != null) {
            try {
                track.stop();
            } catch (IllegalStateException notPlaying) {
                /* it stands still already */
            }
            track.release();
            track = null;
        }
        if (opusHandle != null && Build.VERSION.SDK_INT >= 21) {
            OpusModern.destroy(opusHandle);
        }
        opusHandle = null;
        curChannels = 0;
        curFreq = 0;
    }

    void close() {
        stop();
    }
}
