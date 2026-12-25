/* SPDX-License-Identifier: MIT */
package org.retespice.core.proto;

import java.io.Closeable;
import java.io.IOException;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;

/** Every socket one connection attempt has opened, so that another thread can end the attempt at once. */
public final class OpenSockets implements Closeable {

    private final List<Closeable> open = new ArrayList<Closeable>();
    private boolean closed;

    /** Below API 19 a Socket is not a Closeable. */
    static Closeable of(final Socket s) {
        return new Closeable() {
            @Override public void close() throws IOException { s.close(); }
        };
    }

    /** Call before connecting: a socket that is added too late is closed right here. */
    public void add(Closeable c) throws IOException {
        synchronized (this) {
            if (!closed) {
                open.add(c);
                return;
            }
        }
        try { c.close(); } catch (IOException ignored) {}
        throw new IOException("connection attempt ended");
    }

    /** Forgets the sockets without closing them. */
    public synchronized void release() { open.clear(); }

    public synchronized boolean isClosed() { return closed; }

    @Override public void close() {
        List<Closeable> all;
        synchronized (this) {
            closed = true;
            all = new ArrayList<Closeable>(open);
            open.clear();
        }
        for (Closeable c : all) {
            try { c.close(); } catch (IOException ignored) {}
        }
    }
}
