/* SPDX-License-Identifier: MIT */
package org.retespice.core.proto;

import java.io.Closeable;
import java.io.IOException;
import java.net.SocketTimeoutException;

import org.retespice.core.Quiet;

/** Closes a connection that is not set up in time, whatever its reads and writes are waiting for. */
public final class Watchdog implements Runnable {

    private final Closeable target;
    private final long limitMs;
    private final long startNanos = System.nanoTime();
    private boolean done;
    private boolean fired;

    public Watchdog(Closeable target, long limitMs) {
        this.target = target;
        this.limitMs = limitMs;
        Thread t = new Thread(this, "retespice-handshake-limit");
        t.setDaemon(true);
        t.start();
    }

    @Override
    public void run() {
        synchronized (this) {
            while (!done) {
                long left = limitMs - (System.nanoTime() - startNanos) / 1000000L;
                if (left <= 0L) break;
                try {
                    wait(left);
                } catch (InterruptedException early) {
                    /* nobody interrupts this thread; the limit still counts from the start */
                }
            }
            if (done) return;
            fired = true;
        }
        Quiet.close(target);
    }

    /** Call when the setup ended, in success or failure. Throws if the limit had already closed it. */
    public synchronized void finish() throws IOException {
        done = true;
        notifyAll();
        if (fired) throw new SocketTimeoutException("server did not finish the handshake in " + limitMs / 1000L + " s");
    }
}
