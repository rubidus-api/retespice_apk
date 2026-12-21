/* SPDX-License-Identifier: MIT */
package org.retespice.core;

/**
 * Color palette tokens (ARGB hex) for light and dark themes.
 * Defaults to the neutral {@code document} palette (LIGHT / DARK);
 * {@code inanis} values remain available as secondary constants.
 * Zero android.* dependencies so core tests verify contrast/distinctness on JVM.
 */
public final class AppPalette {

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

    public static final AppPalette DOCUMENT_LIGHT = new AppPalette(
            0xFFFAFAF8, 0xFFF2F2F0, 0xFFE6E6E3,
            0xFF141414, 0xFF555555,
            0xFFC9C9C9, 0xFF8A8A8A,
            0xFF1A4F8A, 0xFFFFFFFF, 0xFF96530F,
            0xFFF2B04A, 0xFF2B1D00, 0xFF855400,
            0xFF9B1B30, 0xFF1D6E37);

    public static final AppPalette DOCUMENT_DARK = new AppPalette(
            0xFF121314, 0xFF1C1E20, 0xFF2A2C2F,
            0xFFE8E8E8, 0xFFA6A6A6,
            0xFF3A3D40, 0xFF75787C,
            0xFF8AB4E8, 0xFF121314, 0xFFD4883B,
            0xFFF2B04A, 0xFF121314, 0xFFF2B04A,
            0xFFF07A8C, 0xFF7BCB95);

    public static final AppPalette INANIS_LIGHT = new AppPalette(
            0xFFF8F6FB, 0xFFEEEAF4, 0xFFE0D8EC,
            0xFF221E2C, 0xFF595066,
            0xFFCEC5DB, 0xFF937FB0,
            0xFF584576, 0xFFFFFFFF, 0xFF96530F,
            0xFFF2B04A, 0xFF2B1D00, 0xFF855400,
            0xFF9B1B30, 0xFF1D6E37);

    public static final AppPalette INANIS_DARK = new AppPalette(
            0xFF1B1822, 0xFF231F2C, 0xFF332C40,
            0xFFE6E1EE, 0xFFAAA1B8,
            0xFF3E3650, 0xFF726393,
            0xFFC4B3E6, 0xFF1B1822, 0xFFD4883B,
            0xFFF2B04A, 0xFF1B1822, 0xFFF2B04A,
            0xFFF07A8C, 0xFF7BCB95);

    public static final AppPalette LIGHT = DOCUMENT_LIGHT;
    public static final AppPalette DARK = DOCUMENT_DARK;

    private AppPalette(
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

    public static AppPalette resolve(ThemeMode mode, boolean systemDark) {
        if (mode == ThemeMode.DARK) return DARK;
        if (mode == ThemeMode.LIGHT) return LIGHT;
        return systemDark ? DARK : LIGHT;
    }
}
