/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;

import java.io.IOException;
import java.util.Arrays;

import org.retespice.core.audio.AudioState;
import org.retespice.core.diag.LogRing;
import org.retespice.core.proto.SpiceChannel;
import org.retespice.core.proto.SpiceProto;

/**
 * Optional Android AudioRecord microphone capture engine (API 9+ safe, PCM S16 LE).
 * Runs capture on a dedicated daemon thread and streams ~20ms frames over CH_RECORD.
 */
final class AudioRecordEngine {

    private final LogRing logRing;
    private volatile boolean running;
    private volatile boolean muted;
    private volatile AudioRecord recorder;
    private Thread thread;
    private final AudioState.RecordState state;

    AudioRecordEngine(AudioState.RecordState state, LogRing logRing) {
        this.state = state;
        this.logRing = logRing;
    }

    synchronized void start(final SpiceChannel recordCh, final int channels, final int freq) {
        stop();
        if (recordCh == null || channels < 1 || channels > 2 || freq < AudioState.MIN_FREQ) return;
        int chMask = (channels == 1)
                ? AudioFormat.CHANNEL_IN_MONO
                : AudioFormat.CHANNEL_IN_STEREO;
        int minBuf = AudioRecord.getMinBufferSize(freq, chMask, AudioFormat.ENCODING_PCM_16BIT);
        if (minBuf <= 0) {
            logRing.append("[AudioRec] unsupported format " + freq + "Hz/" + channels + "ch");
            return;
        }
        final int frameBytes = Math.max(640, (freq / 50) * channels * 2);
        int bufBytes = Math.max(minBuf * 2, frameBytes * 4);
        final AudioRecord ar;
        try {
            ar = new AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    freq,
                    chMask,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufBytes);
        } catch (Throwable t) {
            logRing.append("[AudioRec] init failed: " + t.getMessage());
            return;
        }
        if (ar.getState() != AudioRecord.STATE_INITIALIZED) {
            try { ar.release(); } catch (Throwable ignored) {}
            logRing.append("[AudioRec] AudioRecord not initialized");
            return;
        }

        this.recorder = ar;
        this.running = true;
        thread = new Thread(new Runnable() {
            @Override public void run() {
                long t0 = System.currentTimeMillis();
                byte[] buf = new byte[frameBytes];
                try {
                    recordCh.sendRecordMode(0L, SpiceProto.AUDIO_DATA_MODE_RAW);
                    recordCh.sendRecordStartMark(0L);
                    ar.startRecording();
                    while (running) {
                        int n = ar.read(buf, 0, buf.length);
                        if (n <= 0) continue;
                        if (muted || state.muted) {
                            Arrays.fill(buf, 0, n, (byte) 0);
                        }
                        long ts = Math.max(0L, System.currentTimeMillis() - t0);
                        recordCh.sendRecordData(ts, buf, 0, n);
                        state.packetsTx++;
                        state.bytesTx += n;
                    }
                } catch (IOException ex) {
                    if (running) {
                        logRing.append("[AudioRec] tx error: " + ex.getMessage());
                    }
                } catch (Throwable t) {
                    if (running) {
                        logRing.append("[AudioRec] capture error: " + t.getMessage());
                    }
                } finally {
                    try { ar.stop(); } catch (Throwable ignored) {}
                    try { ar.release(); } catch (Throwable ignored) {}
                }
            }
        }, "retespice-audio-rec");
        thread.setDaemon(true);
        thread.start();
    }

    void setMuted(boolean m) {
        this.muted = m;
    }

    synchronized void stop() {
        running = false;
        AudioRecord ar = this.recorder;
        this.recorder = null;
        if (ar != null) {
            try { ar.stop(); } catch (Throwable ignored) {}
        }
        if (thread != null) {
            thread.interrupt();
            thread = null;
        }
    }

    void close() {
        stop();
    }
}
