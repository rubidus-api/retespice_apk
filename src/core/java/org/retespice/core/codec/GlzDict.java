/* SPDX-License-Identifier: MIT */
package org.retespice.core.codec;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Bounded cross-image history dictionary for SPICE GLZ_RGB / ZLIB_GLZ_RGB back-references.
 * Stores wire-scanline-order ARGB int[] copies bounded by maxBytes and max 4096 entries.
 */
public final class GlzDict {

    public static final int MAX_SLOTS = 16384;

    public static final class Entry {
        public final long id;
        public final int[] argb;
        public final int width;
        public final int height;
        public final int bytes;

        Entry(long id, int[] argb, int width, int height) {
            this.id = id;
            this.argb = argb;
            this.width = width;
            this.height = height;
            this.bytes = argb.length * 4;
        }
    }

    private final long maxBytes;
    private final LinkedHashMap<Long, Entry> entries = new LinkedHashMap<Long, Entry>(64, 0.75f, false);
    private long totalBytes;

    public GlzDict(long maxBytes) {
        this.maxBytes = maxBytes > 0L ? maxBytes : (16L * 1024L * 1024L);
    }

    public long maxBytes() {
        return maxBytes;
    }

    public long totalBytes() {
        return totalBytes;
    }

    public int size() {
        return entries.size();
    }

    public Entry find(long id) {
        return entries.get(Long.valueOf(id));
    }

    public void put(long id, int[] argbCopy, int width, int height) {
        if (argbCopy == null || argbCopy.length == 0) {
            return;
        }
        Long key = Long.valueOf(id);
        Entry prev = entries.remove(key); // also when the new one is not kept: the old one is not this image
        if (prev != null) {
            totalBytes -= prev.bytes;
        }
        long entryBytes = ((long) argbCopy.length) * 4L;
        if (entryBytes > maxBytes) {
            return;
        }
        while (!entries.isEmpty() && (totalBytes + entryBytes > maxBytes || entries.size() >= MAX_SLOTS)) {
            Iterator<Map.Entry<Long, Entry>> it = entries.entrySet().iterator();
            Entry oldest = findSmallestUnsignedId();
            if (oldest != null) {
                entries.remove(Long.valueOf(oldest.id));
                totalBytes -= oldest.bytes;
            } else if (it.hasNext()) {
                Map.Entry<Long, Entry> e = it.next();
                totalBytes -= e.getValue().bytes;
                it.remove();
            } else {
                break;
            }
        }
        Entry ent = new Entry(id, argbCopy, width, height);
        entries.put(key, ent);
        totalBytes += entryBytes;
    }

    public void evictOlderThan(long minKeepId) {
        if (entries.isEmpty()) {
            return;
        }
        Iterator<Map.Entry<Long, Entry>> it = entries.entrySet().iterator();
        while (it.hasNext()) {
            Entry e = it.next().getValue();
            if (unsignedLessThan(e.id, minKeepId)) {
                totalBytes -= e.bytes;
                it.remove();
            }
        }
    }

    public void reset() {
        entries.clear();
        totalBytes = 0L;
    }

    private Entry findSmallestUnsignedId() {
        Entry best = null;
        for (Entry e : entries.values()) {
            if (best == null || unsignedLessThan(e.id, best.id)) {
                best = e;
            }
        }
        return best;
    }

    static boolean unsignedLessThan(long a, long b) {
        return (a + Long.MIN_VALUE) < (b + Long.MIN_VALUE);
    }
}
