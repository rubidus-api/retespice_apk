/* SPDX-License-Identifier: MIT */
package org.retespice.core;

/** Theme selection mode (D11): follow system by default, or lock light/dark. */
public enum ThemeMode {
    SYSTEM("system"),
    LIGHT("light"),
    DARK("dark");

    private final String key;

    ThemeMode(String key) {
        this.key = key;
    }

    public String key() {
        return key;
    }

    public static ThemeMode parse(String raw) {
        if (raw == null) return SYSTEM;
        String s = raw.trim().toLowerCase(java.util.Locale.US);
        if ("light".equals(s)) return LIGHT;
        if ("dark".equals(s)) return DARK;
        return SYSTEM;
    }
}
