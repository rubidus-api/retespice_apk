/* SPDX-License-Identifier: MIT */
package org.retespice.core.diag;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Thread-safe bounded ring buffer for Messages & Log view. */
public final class LogRing {

    private final String[] entries;
    private int head;
    private int count;

    public LogRing(int capacity) {
        if (capacity < 1) throw new IllegalArgumentException("capacity must be >= 1");
        this.entries = new String[capacity];
    }

    public synchronized void append(String message) {
        String ts = new SimpleDateFormat("yy-MM-dd HH:mm:ss", Locale.US).format(new Date());
        String line = "[" + ts + "] " + (message == null ? "" : message);
        int idx = (head + count) % entries.length;
        if (count == entries.length) {
            entries[head] = line;
            head = (head + 1) % entries.length;
        } else {
            entries[idx] = line;
            count++;
        }
    }

    public synchronized int size() {
        return count;
    }

    public synchronized String snapshotText() {
        if (count == 0) return "(no log messages yet)";
        StringBuilder sb = new StringBuilder(count * 64);
        for (int i = 0; i < count; i++) {
            if (i > 0) sb.append('\n');
            sb.append(entries[(head + i) % entries.length]);
        }
        return sb.toString();
    }

    public synchronized void clear() {
        for (int i = 0; i < entries.length; i++) entries[i] = null;
        head = 0;
        count = 0;
    }
}
