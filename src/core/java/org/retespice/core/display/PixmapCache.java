/* SPDX-License-Identifier: MIT */
package org.retespice.core.display;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Images the server refers to by number, least recently used first out. Only the display thread
 * changes it; bytes() and count() may be read by any thread. Never empty it on low memory: the
 * server believes that the images are here.
 */
final class PixmapCache {

    static final class Entry {
        final int width;
        final int height;
        final int[] pixels;
        final int bytes;
        final boolean hasAlpha;

        Entry(int width, int height, int[] pixels, boolean hasAlpha) {
            this.width = width;
            this.height = height;
            this.pixels = pixels;
            this.bytes = pixels.length * 4;
            this.hasAlpha = hasAlpha;
        }
    }

    private final long maxBytes;
    private final LinkedHashMap<Long, Entry> entries = new LinkedHashMap<Long, Entry>(128, 0.75f, true);
    private long total;
    private volatile int countSnap;
    private volatile long bytesSnap;

    PixmapCache(long maxBytes) { this.maxBytes = maxBytes; }

    int count() { return countSnap; }
    long bytes() { return bytesSnap; }

    Entry get(long id) { return entries.get(Long.valueOf(id)); }

    /** Stores a copy; argb can be a longer scratch array. */
    void put(long id, int w, int h, int[] argb, boolean hasAlpha) {
        int n = w * h;
        long bytes = n * 4L;
        if (n == 0 || bytes > maxBytes) return;

        Long key = Long.valueOf(id);
        Entry prev = entries.remove(key);
        if (prev != null) total -= prev.bytes;
        Iterator<Map.Entry<Long, Entry>> it = entries.entrySet().iterator();
        while (it.hasNext() && (total + bytes > maxBytes || entries.size() >= DisplayState.MAX_CACHE_ITEMS)) {
            total -= it.next().getValue().bytes;
            it.remove();
        }
        int[] copy = new int[n];
        System.arraycopy(argb, 0, copy, 0, n);
        entries.put(key, new Entry(w, h, copy, hasAlpha));
        total += bytes;
        publish();
    }

    void remove(long id) {
        Entry prev = entries.remove(Long.valueOf(id));
        if (prev == null) return;
        total -= prev.bytes;
        publish();
    }

    void clear() {
        entries.clear();
        total = 0L;
        publish();
    }

    private void publish() {
        countSnap = entries.size();
        bytesSnap = total;
    }
}
