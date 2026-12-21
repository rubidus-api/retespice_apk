/* SPDX-License-Identifier: MIT */
package org.retespice.core.config;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** Persistent SHA-256 certificate pin store keyed by lowercase "host:port". */
public final class TlsPinStore {

    private final Map<String, String> pins = new LinkedHashMap<String, String>();

    public static String key(String host, int port) {
        return (host == null ? "" : host.trim().toLowerCase(Locale.US)) + ":" + port;
    }

    public String get(String host, int port) {
        return pins.get(key(host, port));
    }

    public void put(String host, int port, String fingerprint) {
        if (host == null || fingerprint == null) return;
        pins.put(key(host, port), fingerprint.trim().toUpperCase(Locale.US));
    }

    public void remove(String host, int port) {
        pins.remove(key(host, port));
    }

    public int size() {
        return pins.size();
    }

    public static TlsPinStore parse(String text) {
        TlsPinStore store = new TlsPinStore();
        if (text == null || text.length() == 0) return store;
        String[] lines = text.split("\\r?\\n");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.length() == 0 || line.startsWith("#")) continue;
            int eq = line.indexOf('=');
            if (eq <= 0 || eq == line.length() - 1) continue;
            String k = line.substring(0, eq).trim().toLowerCase(Locale.US);
            String fp = line.substring(eq + 1).trim().toUpperCase(Locale.US);
            if (fp.length() == 95 && fp.indexOf(':') == 2) {
                store.pins.put(k, fp);
            }
        }
        return store;
    }

    public String format() {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : pins.entrySet()) {
            sb.append(e.getKey()).append('=').append(e.getValue()).append('\n');
        }
        return sb.toString();
    }
}
