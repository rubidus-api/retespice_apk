/* SPDX-License-Identifier: MIT */
package org.retespice.core.video;

import java.util.Arrays;

/** Recent MJPEG latency from display message receipt to successful Canvas submission. */
public final class VideoTimings {
    private final int[] millis = new int[256];
    private long lastSequence, posts;

    public synchronized void posted(long sequence, long nanos) {
        if (sequence <= lastSequence || nanos < 0) return;
        lastSequence = sequence;
        millis[(int) (posts++ % millis.length)] = (int) Math.min(Integer.MAX_VALUE, nanos / 1000000L);
    }

    public synchronized String summary() {
        if (posts == 0) return "";
        int size = (int) Math.min(posts, millis.length);
        int[] sorted = new int[size];
        System.arraycopy(millis, 0, sorted, 0, size);
        Arrays.sort(sorted);
        return "MJPEG posted=" + posts + " p50/95/99=" + sorted[(size * 50 - 1) / 100] + "/"
                + sorted[(size * 95 - 1) / 100] + "/" + sorted[(size * 99 - 1) / 100] + " ms\n";
    }
}
