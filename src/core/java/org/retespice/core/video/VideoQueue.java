/* SPDX-License-Identifier: MIT */
package org.retespice.core.video;

import java.io.IOException;
import java.util.LinkedList;
import org.retespice.core.display.DisplayState;
import org.retespice.core.display.DisplayState.StreamJob;
import org.retespice.core.display.DisplayState.Rect;
import org.retespice.core.display.OverlayRegion;

/** One display producer and one MJPEG consumer. Ownership transfers at put().
 * The producer must awaitIdle before changing stream state or writing the overlay. A draw that only
 * replaces pixels beside every frame in here need not wait: see touches(). */
public final class VideoQueue {
    public static final class Frame {
        public final StreamJob job;
        public final byte[] body;
        Frame(StreamJob job, byte[] body) { this.job = job; this.body = body; }
    }

    private final LinkedList<Frame> pending = new LinkedList<Frame>();
    private final int limit;
    private long bytes, dropped;
    private Frame active;
    private boolean closed;

    public VideoQueue(int limit) { this.limit = limit; }
    public synchronized long bytes() { return bytes; }
    public synchronized long dropped() { return dropped; }

    private static boolean sameArea(Rect a, Rect b) {
        return a.left == b.left && a.right == b.right && a.top == b.top && a.bottom == b.bottom;
    }

    public synchronized void put(StreamJob job, byte[] body) throws IOException {
        if (body.length > limit) throw new IOException("MJPEG frame exceeds queue budget");
        while (!closed) {
            Frame old = null;
            boolean mustWait = false;
            for (Frame f : pending) {
                if (f.job.id == job.id) {
                    if (sameArea(job.dest, f.job.dest)) old = f;
                    else mustWait = true;
                    break;
                }
            }
            long retained = bytes - (old == null ? 0 : old.body.length);
            if (!mustWait && retained + body.length <= limit
                    && (old != null || pending.size() < DisplayState.MAX_STREAMS)) {
                if (old != null) {
                    pending.remove(old);
                    dropped++;
                }
                pending.addLast(new Frame(job, body));
                bytes = retained + body.length;
                notifyAll();
                return;
            }
            waitForWorker();
        }
        throw new IOException("video queue closed");
    }

    public synchronized Frame take() throws InterruptedException {
        while (!closed && pending.isEmpty()) wait();
        if (closed) return null;
        if (active != null) throw new IllegalStateException("concurrent video writers");
        active = pending.removeFirst();
        return active;
    }

    public synchronized void done() {
        bytes -= active.body.length;
        active = null;
        notifyAll();
    }

    private void waitForWorker() throws IOException {
        try { wait(); }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("video wait interrupted");
        }
    }

    public synchronized void awaitIdle() throws IOException {
        while (!closed && (active != null || !pending.isEmpty())) waitForWorker();
        if (closed) throw new IOException("video queue closed");
    }

    /**
     * True if a frame that waits or is being decoded covers a part of area on that surface. Once false it
     * stays false until the producer puts another frame, so the producer can draw there in the meantime.
     */
    public synchronized boolean touches(int surfaceId, Rect[] area) {
        if (active != null && touches(active, surfaceId, area)) return true;
        for (Frame f : pending) {
            if (touches(f, surfaceId, area)) return true;
        }
        return false;
    }

    private static boolean touches(Frame f, int surfaceId, Rect[] area) {
        return f.job.surfaceId == surfaceId && OverlayRegion.touches(new Rect[] { f.job.dest }, area);
    }

    public synchronized void close() {
        closed = true;
        pending.clear();
        bytes = active == null ? 0 : active.body.length;
        notifyAll();
    }
}
