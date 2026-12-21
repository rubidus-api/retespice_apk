/* SPDX-License-Identifier: MIT */
package org.retespice.core;

/**
 * Inanis palette tokens (ARGB hex) for light and dark themes.
 * Zero android.* dependencies so core tests verify contrast/distinctness on JVM.
 */
public final class InanisPalette {

    public static final int VIEWER_CANVAS = 0xFF121418;

    public final int bg;
    public final int bg2;
    public final int bg3;
    public final int fg;
    public final int muted;
    public final int line;
    public final int lineStrong;
    public final int accent;
    public final int accentFg;
    public final int accent2;
    public final int honey;
    public final int honeyFg;
    public final int honeyText;
    public final int danger;
    public final int ok;

    public static final InanisPalette LIGHT = new InanisPalette(
            0xFFF8F6FB, 0xFFEEEAF4, 0xFFE0D8EC,
            0xFF221E2C, 0xFF595066,
            0xFFCEC5DB, 0xFF937FB0,
            0xFF584576, 0xFFFFFFFF, 0xFF96530F,
            0xFFF2B04A, 0xFF2B1D00, 0xFF855400,
            0xFF9B1B30, 0xFF1D6E37);

    public static final InanisPalette DARK = new InanisPalette(
            0xFF1B1822, 0xFF231F2C, 0xFF332C40,
            0xFFE6E1EE, 0xFFAAA1B8,
            0xFF3E3650, 0xFF726393,
            0xFFC4B3E6, 0xFF1B1822, 0xFFD4883B,
            0xFFF2B04A, 0xFF1B1822, 0xFFF2B04A,
            0xFFF07A8C, 0xFF7BCB95);

    private InanisPalette(
            int bg, int bg2, int bg3,
            int fg, int muted,
            int line, int lineStrong,
            int accent, int accentFg, int accent2,
            int honey, int honeyFg, int honeyText,
            int danger, int ok) {
        this.bg = bg;
        this.bg2 = bg2;
        this.bg3 = bg3;
        this.fg = fg;
        this.muted = muted;
        this.line = line;
        this.lineStrong = lineStrong;
        this.accent = accent;
        this.accentFg = accentFg;
        this.accent2 = accent2;
        this.honey = honey;
        this.honeyFg = honeyFg;
        this.honeyText = honeyText;
        this.danger = danger;
        this.ok = ok;
    }

    public static InanisPalette resolve(ThemeMode mode, boolean systemDark) {
        if (mode == ThemeMode.DARK) return DARK;
        if (mode == ThemeMode.LIGHT) return LIGHT;
        return systemDark ? DARK : LIGHT;
    }
}
