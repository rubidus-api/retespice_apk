/* SPDX-License-Identifier: MIT */
package org.retespice.core.video;

/** Session cap for ARGB scratch, JPEG bitmaps, overlay slots and viewer back buffers.
 * Reserve the peak before replacement and release the previous owner only after success. */
public final class VideoMemory {
    private final long limit;
    private long used;

    public VideoMemory(long limit) { this.limit = limit; }
    public synchronized long used() { return used; }

    public synchronized boolean reserve(long bytes) {
        if (bytes < 0 || bytes > limit - used) return false;
        used += bytes;
        return true;
    }

    public synchronized void release(long bytes) {
        if (bytes < 0 || bytes > used) throw new IllegalStateException("unbalanced video allocation");
        used -= bytes;
    }
}
