/* SPDX-License-Identifier: MIT */
package org.retespice.core.video;

import org.retespice.core.proto.SpiceProto;

/**
 * Arrival statistics of one video stream for SPICE_MSGC_DISPLAY_STREAM_REPORT, with the rules of
 * spice-gtk: report when the window is full, the timeout passed, or three frames in a row were late.
 * Not thread-safe; DisplayState uses it under its lock.
 */
public final class StreamReport {
    public static final int BYTES = 32;
    private static final int LATE_IN_ROW = 3;

    /** Server multimedia time (u32 ms, wraps), advanced by the local monotonic clock. */
    public static final class Clock {
        private boolean known;
        private int offset;

        public synchronized void set(long serverMs, long localMs) {
            offset = (int) serverMs - (int) localMs;
            known = true;
        }

        public synchronized boolean isKnown() { return known; }
        public synchronized int at(long localMs) { return offset + (int) localMs; }
    }

    private final int streamId;
    private final int uniqueId;
    private final long maxWindow;
    private final long timeoutMs;
    private int startMmTime;
    private long startMs;
    private int frames;
    private int drops;
    private int lateInRow;

    public StreamReport(int streamId, int uniqueId, long maxWindow, long timeoutMs) {
        this.streamId = streamId;
        this.uniqueId = uniqueId;
        this.maxWindow = maxWindow;
        this.timeoutMs = timeoutMs;
    }

    /** Counts an arrived frame. Returns a message body when a report is due, else null. */
    public byte[] frame(int mmTime, long nowMs, Clock clock) {
        if (!clock.isKnown()) return null;
        // Some guest drivers send no time; such a frame cannot be called late.
        int delay = mmTime == 0 ? 0 : mmTime - clock.at(nowMs);
        if (frames == 0) {
            startMmTime = mmTime;
            startMs = nowMs;
        }
        frames++;
        if (delay < 0) {
            drops++;
            lateInRow++;
        } else {
            lateInRow = 0;
        }
        if (frames < maxWindow && nowMs - startMs < timeoutMs && lateInRow < LATE_IN_ROW) return null;

        byte[] b = new byte[BYTES];
        SpiceProto.putI32LE(b, 0, streamId);
        SpiceProto.putI32LE(b, 4, uniqueId);
        SpiceProto.putI32LE(b, 8, startMmTime);
        SpiceProto.putI32LE(b, 12, mmTime);
        SpiceProto.putI32LE(b, 16, frames);
        SpiceProto.putI32LE(b, 20, drops);
        SpiceProto.putI32LE(b, 24, delay);
        // "No playback": video is not timed by audio here, and the server slows down on a falling value.
        SpiceProto.putI32LE(b, 28, -1);
        frames = drops = lateInRow = 0;
        return b;
    }
}
