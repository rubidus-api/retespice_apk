/* SPDX-License-Identifier: MIT */
package org.retespice.core.codec;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Bounded LRU palette cache (256 slots) for SPICE BITMAP / LZ_PLT PAL_CACHE_ME & PAL_FROM_CACHE.
 * Matches rubraspice/src/codec/rs_img_bitmap.c.
 */
public final class PaletteCache {

    public static final int MAX_SLOTS = 256;

    public static final class Entry {
        public final long id;
        public final int[] ents;
        public final int numEnts;

        Entry(long id, int[] ents, int numEnts) {
            this.id = id;
            this.ents = ents;
            this.numEnts = numEnts;
        }
    }

    private final LinkedHashMap<Long, Entry> map = new LinkedHashMap<Long, Entry>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, PaletteCache.Entry> eldest) {
            return size() > MAX_SLOTS;
        }
    };

    public synchronized Entry find(long id) {
        return map.get(Long.valueOf(id));
    }

    public synchronized void put(long id, int[] ents, int numEnts) {
        if (ents == null || numEnts < 0 || numEnts > 256 || numEnts > ents.length) {
            return;
        }
        int[] copy = new int[numEnts];
        if (numEnts > 0) {
            System.arraycopy(ents, 0, copy, 0, numEnts);
        }
        map.put(Long.valueOf(id), new Entry(id, copy, numEnts));
    }

    public synchronized void remove(long id) {
        map.remove(Long.valueOf(id));
    }

    public synchronized void clear() {
        map.clear();
    }

    public synchronized int size() {
        return map.size();
    }
}
