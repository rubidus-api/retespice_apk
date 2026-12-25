/* SPDX-License-Identifier: MIT */
package org.retespice.core.config;

import org.retespice.core.ThemeMode;
import org.retespice.core.ViewportMath;

/**
 * Global settings compatible with RubraSpice [settings] plus ReteSpice mobile/DeX options.
 */
public final class GlobalSettings {

    public static final String FF_PHONE_PORTRAIT = "phone_portrait";
    public static final String FF_PHONE_LANDSCAPE = "phone_landscape";
    public static final String FF_TABLET = "tablet";
    public static final String FF_DEX_EXTERNAL = "dex_external";

    public static final int FORCED_W_MIN = 320;
    public static final int FORCED_W_MAX = 7680;
    public static final int FORCED_H_MIN = 200;
    public static final int FORCED_H_MAX = 4320;

    public static final String[] FORM_FACTORS = new String[] {
        FF_PHONE_PORTRAIT, FF_PHONE_LANDSCAPE, FF_TABLET, FF_DEX_EXTERNAL
    };

    /** Independent composable bar-guard & floating-box placement per form factor (D8). */
    public static final class FormFactorLayout {
        public boolean autoInsets = true;
        public boolean immersive = true;
        public int guardTop;
        public int guardBottom;
        public int guardLeft;
        public int guardRight;
        public String floatingEdge = "top";
        public int floatingPos = 900; /* 0..1000 per mille along edge */
        /* Pan button, 0..1000 per mille of the free area; -1 is the default place. */
        public int panX = -1;
        public int panY = -1;

        public FormFactorLayout() {}

        public FormFactorLayout(
                boolean autoInsets, boolean immersive,
                int guardTop, int guardBottom, int guardLeft, int guardRight,
                String floatingEdge, int floatingPos) {
            this.autoInsets = autoInsets;
            this.immersive = immersive;
            this.guardTop = guardTop;
            this.guardBottom = guardBottom;
            this.guardLeft = guardLeft;
            this.guardRight = guardRight;
            this.floatingEdge = floatingEdge;
            this.floatingPos = floatingPos;
        }

        public FormFactorLayout copy() {
            FormFactorLayout c = new FormFactorLayout();
            c.set(this);
            return c;
        }

        void set(FormFactorLayout o) {
            autoInsets = o.autoInsets;
            immersive = o.immersive;
            guardTop = o.guardTop;
            guardBottom = o.guardBottom;
            guardLeft = o.guardLeft;
            guardRight = o.guardRight;
            floatingEdge = o.floatingEdge;
            floatingPos = o.floatingPos;
            panX = o.panX;
            panY = o.panY;
        }

        public ViewportMath.BarGuardConfig toBarGuardConfig() {
            return new ViewportMath.BarGuardConfig(
                    autoInsets,
                    immersive,
                    new ViewportMath.Insets(guardLeft, guardTop, guardRight, guardBottom));
        }
    }

    /* RubraSpice-compatible fields */
    public boolean defaultTls = true;
    public String preferredCompression = "auto_glz";
    public String scaleMode = "fit";
    public boolean forceResolution = false;
    public int forcedWidth = 1920;
    public int forcedHeight = 1080;
    public String clipboardMode = "bidirectional";
    public boolean fileXferEnabled = true;
    public String downloadPolicy = "ask";
    public boolean audioPlaybackEnabled = true;
    public boolean audioRecordEnabled = false;
    public boolean webdavEnabled = false;
    public boolean webdavReadonly = true;
    public String webdavDir = "";
    public boolean logVerbose = false;
    public boolean localCrosshairCursor = false;
    public boolean streamReport = false;

    /* ReteSpice mobile / DeX fields */
    public ThemeMode themeMode = ThemeMode.SYSTEM;
    public String inputMode = "touchpad";     /* "touchpad" | "direct" */
    public String keyboardMode = "auto";      /* "auto" | "direct" */
    public String panButtonVisible = "auto";  /* "auto" | "always" | "never" */

    public final FormFactorLayout phonePortrait = new FormFactorLayout(true, true, 0, 0, 0, 0, "top", 900);
    public final FormFactorLayout phoneLandscape = new FormFactorLayout(true, true, 0, 0, 0, 0, "right", 200);
    public final FormFactorLayout tablet = new FormFactorLayout(true, true, 0, 0, 0, 0, "top", 900);
    public final FormFactorLayout dexExternal = new FormFactorLayout(true, true, 40, 52, 0, 0, "top", 900);

    /** For another thread, which must not see later changes half done. */
    public GlobalSettings copy() {
        GlobalSettings c = new GlobalSettings();
        c.defaultTls = defaultTls;
        c.preferredCompression = preferredCompression;
        c.scaleMode = scaleMode;
        c.forceResolution = forceResolution;
        c.forcedWidth = forcedWidth;
        c.forcedHeight = forcedHeight;
        c.clipboardMode = clipboardMode;
        c.fileXferEnabled = fileXferEnabled;
        c.downloadPolicy = downloadPolicy;
        c.audioPlaybackEnabled = audioPlaybackEnabled;
        c.audioRecordEnabled = audioRecordEnabled;
        c.webdavEnabled = webdavEnabled;
        c.webdavReadonly = webdavReadonly;
        c.webdavDir = webdavDir;
        c.logVerbose = logVerbose;
        c.localCrosshairCursor = localCrosshairCursor;
        c.streamReport = streamReport;
        c.themeMode = themeMode;
        c.inputMode = inputMode;
        c.keyboardMode = keyboardMode;
        c.panButtonVisible = panButtonVisible;
        for (int i = 0; i < FORM_FACTORS.length; i++) c.layoutFor(FORM_FACTORS[i]).set(layoutFor(FORM_FACTORS[i]));
        return c;
    }

    public FormFactorLayout layoutFor(String ff) {
        if (FF_PHONE_LANDSCAPE.equals(ff)) return phoneLandscape;
        if (FF_TABLET.equals(ff)) return tablet;
        if (FF_DEX_EXTERNAL.equals(ff)) return dexExternal;
        return phonePortrait;
    }

    public void normalize() {
        preferredCompression = oneOf(preferredCompression, "auto_glz",
                "off", "auto_glz", "auto_lz", "quic", "glz", "lz", "lz4");
        scaleMode = oneOf(scaleMode, "fit",
                "fit", "1:1", "one_to_one", "stretch", "integer", "auto_resize");
        if ("one_to_one".equals(scaleMode)) scaleMode = "1:1";
        if (forcedWidth <= 0) forcedWidth = 1920;
        if (forcedHeight <= 0) forcedHeight = 1080;
        forcedWidth = clamp(forcedWidth, FORCED_W_MIN, FORCED_W_MAX);
        forcedHeight = clamp(forcedHeight, FORCED_H_MIN, FORCED_H_MAX);
        clipboardMode = oneOf(clipboardMode, "bidirectional",
                "bidirectional", "host_to_guest", "guest_to_host", "off");
        downloadPolicy = oneOf(downloadPolicy, "ask", "off", "ask", "auto");
        webdavDir = webdavDir == null ? "" : webdavDir.trim();
        for (int i = 0; i < webdavDir.length(); i++) {
            char ch = webdavDir.charAt(i);
            if (ch < 0x20 || ch == 0x7F) { // a line break would become a setting of its own
                webdavDir = "";
                break;
            }
        }
        if (themeMode == null) themeMode = ThemeMode.SYSTEM;
        inputMode = oneOf(inputMode, "touchpad", "touchpad", "direct");
        keyboardMode = oneOf(keyboardMode, "auto", "auto", "direct");
        panButtonVisible = oneOf(panButtonVisible, "auto", "auto", "always", "never");
        for (int i = 0; i < FORM_FACTORS.length; i++) {
            FormFactorLayout fl = layoutFor(FORM_FACTORS[i]);
            fl.guardTop = clamp(fl.guardTop, 0, 500);
            fl.guardBottom = clamp(fl.guardBottom, 0, 500);
            fl.guardLeft = clamp(fl.guardLeft, 0, 500);
            fl.guardRight = clamp(fl.guardRight, 0, 500);
            fl.floatingEdge = oneOf(fl.floatingEdge, "top", "top", "right", "bottom", "left");
            fl.floatingPos = clamp(fl.floatingPos, 0, 1000);
            fl.panX = clamp(fl.panX, -1, 1000);
            fl.panY = clamp(fl.panY, -1, 1000);
        }
    }

    public static int parseResolutionDim(String text, int min, int max) {
        if (text == null) return -1;
        String s = text.trim();
        if (s.length() == 0 || s.length() > 6) return -1;
        try {
            int v = Integer.parseInt(s);
            return (v >= min && v <= max) ? v : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String oneOf(String val, String fallback, String... allowed) {
        if (val == null) return fallback;
        String t = val.trim().toLowerCase(java.util.Locale.US);
        for (int i = 0; i < allowed.length; i++) {
            if (allowed[i].equals(t)) return t;
        }
        return fallback;
    }

    private static int clamp(int v, int lo, int hi) {
        if (v < lo) return lo;
        if (v > hi) return hi;
        return v;
    }
}
