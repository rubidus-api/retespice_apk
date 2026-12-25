/* SPDX-License-Identifier: MIT */
package org.retespice.core;

import java.io.Closeable;
import java.io.IOException;
import java.net.Socket;

/**
 * Clean-up whose failure changes nothing: what is closed here is not used again, and no data is lost.
 * A file that was written must not be closed here, because closing it can be what fails.
 */
public final class Quiet {

    private Quiet() {}

    public static void close(Closeable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (IOException gone) {
            /* see above */
        }
    }

    /** Below API 19 a Socket is not a Closeable. */
    public static void close(Socket s) {
        if (s == null) return;
        try {
            s.close();
        } catch (IOException gone) {
            /* see above */
        }
    }

    /** For speed and early notice of a dead server only; a connection works without any of it. */
    public static void tune(Socket s) {
        try {
            s.setKeepAlive(true);
        } catch (IOException unsupported) {
            /* see above */
        }
        try {
            // No fixed receive buffer: it switches off the growing window of the system.
            s.setSendBufferSize(128 * 1024);
        } catch (IOException unsupported) {
            /* see above */
        }
    }
}
