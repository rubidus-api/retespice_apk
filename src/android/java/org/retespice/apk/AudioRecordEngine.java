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
    private final AudioState.RecordState state;
    private volatile boolean muted;
    private Capture current;

    AudioRecordEngine(AudioState.RecordState state, LogRing logRing) {
        this.state = state;
        this.logRing = logRing;
    }

    synchronized void start(SpiceChannel recordCh, int channels, int freq) {
        Capture previous = current;
        stop();
        // Some devices give the microphone to one recorder only, so the old one goes first.
        if (previous != null) previous.awaitRelease(500L);
        if (recordCh == null || channels < 1 || channels > 2 || freq < AudioState.MIN_FREQ) return;
        int chMask = (channels == 1)
                ? AudioFormat.CHANNEL_IN_MONO
                : AudioFormat.CHANNEL_IN_STEREO;
        int minBuf = AudioRecord.getMinBufferSize(freq, chMask, AudioFormat.ENCODING_PCM_16BIT);
        if (minBuf <= 0) {
            logRing.append("[AudioRec] unsupported format " + freq + "Hz/" + channels + "ch");
            return;
        }
        int frameBytes = Math.max(640, (freq / 50) * channels * 2);
        int bufBytes = Math.max(minBuf * 2, frameBytes * 4);
        AudioRecord ar;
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
            ar.release();
            logRing.append("[AudioRec] AudioRecord not initialized");
            return;
        }

        Capture c = new Capture(recordCh, ar, frameBytes);
        Thread thread = new Thread(c, "retespice-audio-rec");
        thread.setDaemon(true);
        boolean launched = false;
        try {
            thread.start();
            launched = true;
        } finally {
            if (!launched) c.release();
        }
        current = c;
    }

    /** One recording. It has its own stop flag, so a restart cannot revive the previous one. */
    private final class Capture implements Runnable {
        private final SpiceChannel ch;
        private final AudioRecord rec;
        private final int frameBytes;
        private volatile boolean stopped;
        private boolean released; /* guarded by this */

        Capture(SpiceChannel ch, AudioRecord rec, int frameBytes) {
            this.ch = ch;
            this.rec = rec;
            this.frameBytes = frameBytes;
        }

        @Override
        public void run() {
            long t0 = System.currentTimeMillis();
            try {
                byte[] buf = new byte[frameBytes];
                ch.sendRecordMode(0L, SpiceProto.AUDIO_DATA_MODE_RAW);
                ch.sendRecordStartMark(0L);
                rec.startRecording();
                while (!stopped) {
                    int n = rec.read(buf, 0, buf.length);
                    if (stopped) break;
                    if (n < 0) throw new IOException("microphone error " + n);
                    if (n == 0) {
                        Thread.sleep(5L);
                        continue;
                    }
                    if (muted || state.muted) {
                        Arrays.fill(buf, 0, n, (byte) 0);
                    }
                    long ts = Math.max(0L, System.currentTimeMillis() - t0);
                    ch.sendRecordData(ts, buf, 0, n);
                    state.packetsTx++;
                    state.bytesTx += n;
                }
            } catch (Throwable t) {
                if (!stopped) logRing.append("[AudioRec] stopped: " + t.getMessage());
            } finally {
                release();
            }
        }

        /** Ends a read in progress; the thread then releases the recorder. */
        synchronized void stop() {
            stopped = true;
            if (released) return;
            stopRecorder();
        }

        private void stopRecorder() {
            try {
                rec.stop();
            } catch (IllegalStateException notRecording) {
                /* it stands still already */
            }
        }

        synchronized void release() {
            if (released) return;
            released = true;
            stopRecorder();
            rec.release();
            notifyAll();
        }

        synchronized void awaitRelease(long limitMs) {
            long end = System.nanoTime() + limitMs * 1000000L;
            try {
                for (long left = limitMs; !released && left > 0L; left = (end - System.nanoTime()) / 1000000L) {
                    wait(left);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    void setMuted(boolean m) {
        this.muted = m;
    }

    synchronized void stop() {
        if (current != null) current.stop();
        current = null;
    }

    void close() {
        stop();
    }
}
