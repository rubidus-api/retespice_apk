/* SPDX-License-Identifier: MIT */
package org.retespice.core.config;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.retespice.core.ThemeMode;

/**
 * Line-preserving in-place INI parser and updater (ReteSpice D5 & D9; RubraSpice D18).
 * Preserves comments, blank lines, unknown keys, secret-looking lines, section order,
 * line endings, and WireGuard keys verbatim. Only modified keys are rewritten.
 */
public final class ConfigStore {

    public static final int MAX_FILE_BYTES = 1024 * 1024;

    public static final class ParseResult {
        public final List<Profile> profiles = new ArrayList<Profile>();
        public final GlobalSettings settings = new GlobalSettings();
        public final List<String> keptUnreadableSections = new ArrayList<String>();
        public final String originalText;
        /** The file names a renderer; an import takes over this one setting (D23). */
        boolean hasRenderer;

        public ParseResult(String originalText) {
            this.originalText = originalText;
        }
    }

    private static final class LineEntry {
        final String content; /* without EOL */
        final String eol;     /* "\r\n", "\n", or "" */
        String sectionLower;
        String sectionRaw;
        boolean isHeader;
        boolean isKeyVal;
        String keyRaw;
        String keyLower;
        String valStartSep;   /* text from line start through '=' plus leading spaces */
        String valRaw;

        LineEntry(String content, String eol) {
            this.content = content;
            this.eol = eol;
        }
    }

    private ConfigStore() {}

    /** Windows editors put it in front; it stays in the file. */
    private static final char BOM = '\uFEFF';

    private static boolean hasBom(String text) { return text.length() > 0 && text.charAt(0) == BOM; }

    /** An older name of a key is read and rewritten like the key itself, or the two could disagree. */
    private static String currentName(String key) { return "use_tls".equals(key) ? "tls" : key; }

    public static ParseResult parseKeep(String text) {
        if (text == null) text = "";
        if (text.length() > MAX_FILE_BYTES) {
            throw new IllegalArgumentException("config file exceeds 1 MiB limit");
        }
        if (text.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("config file contains NUL byte");
        }

        ParseResult res = new ParseResult(text);
        if (hasBom(text)) text = text.substring(1);
        List<LineEntry> lines = splitLines(text);

        Map<String, Profile> bySection = new LinkedHashMap<String, Profile>();
        List<String> sectionOrder = new ArrayList<String>();
        Map<String, String> sectionRawName = new HashMap<String, String>();
        Map<String, Boolean> sectionHasInvalid = new HashMap<String, Boolean>();

        String curSecRaw = null;
        String curSecLow = null;

        for (int i = 0; i < lines.size(); i++) {
            LineEntry le = lines.get(i);
            String trimmed = le.content.trim();
            if (trimmed.length() == 0 || trimmed.startsWith("#") || trimmed.startsWith(";")) {
                le.sectionLower = curSecLow;
                le.sectionRaw = curSecRaw;
                continue;
            }
            if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                String name = trimmed.substring(1, trimmed.length() - 1);
                curSecRaw = name;
                curSecLow = name.toLowerCase(Locale.US);
                le.isHeader = true;
                le.sectionRaw = curSecRaw;
                le.sectionLower = curSecLow;
                if (!"settings".equals(curSecLow) && !bySection.containsKey(curSecLow)) {
                    Profile p = new Profile();
                    p.name = name;
                    bySection.put(curSecLow, p);
                    sectionOrder.add(curSecLow);
                    sectionRawName.put(curSecLow, name);
                    sectionHasInvalid.put(curSecLow, Boolean.FALSE);
                }
                continue;
            }

            int eq = le.content.indexOf('=');
            if (eq > 0 && curSecLow != null) {
                String key = le.content.substring(0, eq).trim();
                String keyLow = currentName(key.toLowerCase(Locale.US));
                String val = le.content.substring(eq + 1).trim();
                le.isKeyVal = true;
                le.sectionRaw = curSecRaw;
                le.sectionLower = curSecLow;
                le.keyRaw = key;
                le.keyLower = keyLow;
                le.valRaw = val;

                if (isSecretLikeKey(keyLow)) {
                    continue; /* Never read secret-looking keys; preserve line on save. */
                }
                if ("settings".equals(curSecLow)) {
                    applySetting(res.settings, keyLow, val);
                    if ("renderer".equals(keyLow)) res.hasRenderer = true;
                } else {
                    Profile p = bySection.get(curSecLow);
                    if (p != null) {
                        if (!applyProfileKey(p, keyLow, val)) {
                            sectionHasInvalid.put(curSecLow, Boolean.TRUE);
                        }
                    }
                }
            }
        }

        res.settings.normalize();

        for (int i = 0; i < sectionOrder.size(); i++) {
            String key = sectionOrder.get(i);
            Profile p = bySection.get(key);
            boolean bad = Boolean.TRUE.equals(sectionHasInvalid.get(key));
            if (!bad && res.profiles.size() < Profile.MAX_PROFILES && p.validate() == null) {
                res.profiles.add(p);
            } else {
                res.keptUnreadableSections.add(sectionRawName.get(key));
            }
        }
        return res;
    }

    public static String formatNew(List<Profile> profiles, GlobalSettings settings) {
        GlobalSettings s = settings == null ? new GlobalSettings() : settings;
        s.normalize();
        StringBuilder sb = new StringBuilder();
        sb.append("[settings]\n");
        for (Map.Entry<String, String> e : ownedSettingsMap(s).entrySet()) {
            sb.append(e.getKey()).append('=').append(e.getValue()).append('\n');
        }
        if (profiles != null) {
            for (int i = 0; i < profiles.size(); i++) {
                Profile p = profiles.get(i);
                if (p.validate() != null) continue;
                sb.append('\n');
                appendProfileSection(sb, p, "\n");
            }
        }
        return sb.toString();
    }

    /**
     * Rewrites ONLY lines whose value changed relative to originalText.
     * Unowned keys (including wg_* / unknown / secret-looking lines), comments, blanks,
     * and original line endings remain byte-for-byte intact.
     */
    public static String updateInPlace(
            String originalText,
            List<Profile> profiles,
            GlobalSettings settings,
            Set<String> droppedKeptSections) {
        if (originalText == null || originalText.length() == 0) {
            return formatNew(profiles, settings);
        }
        if (hasBom(originalText)) {
            return BOM + updateInPlace(originalText.substring(1), profiles, settings, droppedKeptSections);
        }
        GlobalSettings s = settings == null ? new GlobalSettings() : settings;
        s.normalize();
        Map<String, String> wantSettings = ownedSettingsMap(s);

        Map<String, Profile> wantProfiles = new LinkedHashMap<String, Profile>();
        if (profiles != null) {
            for (int i = 0; i < profiles.size(); i++) {
                Profile p = profiles.get(i);
                if (p.validate() == null) {
                    wantProfiles.put(p.name.toLowerCase(Locale.US), p);
                }
            }
        }

        ParseResult parsedOrig = parseKeep(originalText);
        Map<String, Profile> origProfiles = new HashMap<String, Profile>();
        for (int i = 0; i < parsedOrig.profiles.size(); i++) {
            Profile op = parsedOrig.profiles.get(i);
            origProfiles.put(op.name.toLowerCase(Locale.US), op);
        }
        Set<String> keptOrig = new java.util.HashSet<String>();
        for (int i = 0; i < parsedOrig.keptUnreadableSections.size(); i++) {
            keptOrig.add(parsedOrig.keptUnreadableSections.get(i).toLowerCase(Locale.US));
        }
        Set<String> droppedLower = new java.util.HashSet<String>();
        if (droppedKeptSections != null) {
            for (String d : droppedKeptSections) {
                if (d != null) droppedLower.add(d.toLowerCase(Locale.US));
            }
        }

        String defaultEol = detectEol(originalText);
        List<LineEntry> lines = splitLines(originalText);

        /* Assign section membership and parse key/value offsets for rewriting */
        String curSecLow = null;
        for (int i = 0; i < lines.size(); i++) {
            LineEntry le = lines.get(i);
            String trimmed = le.content.trim();
            if (trimmed.length() == 0 || trimmed.startsWith("#") || trimmed.startsWith(";")) {
                le.sectionLower = curSecLow;
                continue;
            }
            if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                curSecLow = trimmed.substring(1, trimmed.length() - 1).toLowerCase(Locale.US);
                le.isHeader = true;
                le.sectionLower = curSecLow;
                continue;
            }
            int eq = le.content.indexOf('=');
            if (eq > 0 && curSecLow != null) {
                le.isKeyVal = true;
                le.sectionLower = curSecLow;
                le.keyRaw = le.content.substring(0, eq).trim();
                le.keyLower = currentName(le.keyRaw.toLowerCase(Locale.US));
                int valStart = eq + 1;
                while (valStart < le.content.length() && (le.content.charAt(valStart) == ' ' || le.content.charAt(valStart) == '\t')) {
                    valStart++;
                }
                le.valStartSep = le.content.substring(0, valStart);
                le.valRaw = le.content.substring(valStart).trim();
            } else {
                le.sectionLower = curSecLow;
            }
        }

        /* Build output section by section */
        StringBuilder out = new StringBuilder(originalText.length() + 128);
        boolean sawSettings = false;
        Set<String> emittedProfiles = new java.util.HashSet<String>();

        int i = 0;
        while (i < lines.size()) {
            LineEntry head = lines.get(i);
            if (!head.isHeader) {
                out.append(head.content).append(head.eol);
                i++;
                continue;
            }
            String secLow = head.sectionLower;
            int end = i + 1;
            while (end < lines.size() && !lines.get(end).isHeader) {
                end++;
            }

            if ("settings".equals(secLow)) {
                sawSettings = true;
                emitUpdatedSection(out, lines, i, end, wantSettings, defaultEol, false);
            } else if (keptOrig.contains(secLow)) {
                if (!droppedLower.contains(secLow)) {
                    for (int k = i; k < end; k++) {
                        out.append(lines.get(k).content).append(lines.get(k).eol);
                    }
                }
            } else {
                Profile wp = wantProfiles.get(secLow);
                if (wp != null) {
                    emittedProfiles.add(secLow);
                    Map<String, String> origMap = origProfiles.containsKey(secLow)
                            ? ownedProfileMap(origProfiles.get(secLow))
                            : new LinkedHashMap<String, String>();
                    Map<String, String> wantMap = ownedProfileMap(wp);
                    Map<String, String> diffMap = changedOnly(origMap, wantMap);
                    emitUpdatedSection(out, lines, i, end, diffMap, defaultEol, true);
                }
                /* Deleted profile: skip its lines completely. */
            }
            i = end;
        }

        if (!sawSettings) {
            if (out.length() > 0 && out.charAt(out.length() - 1) != '\n') out.append(defaultEol);
            if (out.length() > 0) out.append(defaultEol);
            out.append("[settings]").append(defaultEol);
            for (Map.Entry<String, String> e : wantSettings.entrySet()) {
                out.append(e.getKey()).append('=').append(e.getValue()).append(defaultEol);
            }
        }

        for (Map.Entry<String, Profile> e : wantProfiles.entrySet()) {
            if (emittedProfiles.contains(e.getKey())) continue;
            if (out.length() > 0 && out.charAt(out.length() - 1) != '\n') out.append(defaultEol);
            if (out.length() > 0) out.append(defaultEol);
            appendProfileSection(out, e.getValue(), defaultEol);
        }

        return out.toString();
    }

    /**
     * Moves a readable profile one place up (dir &lt; 0) or down (dir &gt; 0) in the list parseKeep returns.
     * Its section trades places with the neighbour's, each with the comment lines right above its header.
     * Unreadable sections, [settings], blank separators and all other bytes stay where they are.
     * Returns text unchanged when the profile is unknown or already at that end.
     */
    public static String moveProfile(String text, String name, int dir) {
        if (text == null || name == null || dir == 0) return text;
        if (hasBom(text)) return BOM + moveProfile(text.substring(1), name, dir);
        List<Profile> order = parseKeep(text).profiles;
        int idx = -1;
        for (int i = 0; i < order.size(); i++) {
            if (order.get(i).name.equalsIgnoreCase(name)) idx = i;
        }
        int to = idx + (dir < 0 ? -1 : 1);
        if (idx < 0 || to < 0 || to >= order.size()) return text;
        String upper = order.get(Math.min(idx, to)).name.toLowerCase(Locale.US);
        String lower = order.get(Math.max(idx, to)).name.toLowerCase(Locale.US);

        List<LineEntry> lines = splitLines(text);
        int n = lines.size();
        /* Every piece of the upper section before the lower one, then the lower one: {start, end} */
        List<int[]> slots = new ArrayList<int[]>();
        for (int i = 0; i < n; i++) {
            String sec = headerName(lines.get(i));
            if (!upper.equals(sec) && !lower.equals(sec)) continue;
            int end = i + 1;
            while (end < n && headerName(lines.get(end)) == null) end++;
            if (end < n) end = commentStart(lines, end);
            while (lines.get(end - 1).content.trim().length() == 0) end--;
            slots.add(new int[] { commentStart(lines, i), end });
            if (lower.equals(sec)) break;
        }

        int last = slots.size() - 1;
        int[] lowerSlot = slots.get(last);
        /* A file without a final line ending keeps ending that way. */
        boolean openEnd = lines.get(lowerSlot[1] - 1).eol.length() == 0;
        String joinEol = lines.get(slots.get(last - 1)[1] - 1).eol;

        StringBuilder out = new StringBuilder(text.length());
        int pos = 0;
        for (int k = 0; k <= last; k++) {
            int[] slot = slots.get(k);
            appendLines(out, lines, pos, slot[0]);
            int[] src = k == 0 ? lowerSlot : slots.get(k - 1);
            LineEntry tail = lines.get(src[1] - 1);
            appendLines(out, lines, src[0], src[1] - 1);
            out.append(tail.content);
            if (!openEnd) out.append(tail.eol);
            else if (k < last) out.append(k == 0 ? joinEol : tail.eol);
            pos = slot[1];
        }
        appendLines(out, lines, pos, n);
        return out.toString();
    }

    private static void appendLines(StringBuilder out, List<LineEntry> lines, int from, int to) {
        for (int i = from; i < to; i++) out.append(lines.get(i).content).append(lines.get(i).eol);
    }

    /** Lower-case section name of a header line, or null for any other line. */
    private static String headerName(LineEntry le) {
        String t = le.content.trim();
        if (!t.startsWith("[") || !t.endsWith("]")) return null;
        return t.substring(1, t.length() - 1).toLowerCase(Locale.US);
    }

    private static int commentStart(List<LineEntry> lines, int header) {
        int start = header;
        while (start > 0) {
            String t = lines.get(start - 1).content.trim();
            if (!t.startsWith("#") && !t.startsWith(";")) break;
            start--;
        }
        return start;
    }

    private static Map<String, String> changedOnly(Map<String, String> origMap, Map<String, String> wantMap) {
        Map<String, String> diff = new LinkedHashMap<String, String>();
        for (Map.Entry<String, String> e : wantMap.entrySet()) {
            String k = e.getKey();
            String ov = origMap.get(k);
            String wv = e.getValue();
            if (ov == null ? wv != null : !ov.equals(wv)) {
                diff.put(k, wv);
            }
        }
        return diff;
    }

    private static void emitUpdatedSection(
            StringBuilder out,
            List<LineEntry> lines,
            int start,
            int end,
            Map<String, String> targetValues,
            String defaultEol,
            boolean isProfileDiff) {
        Set<String> handled = new java.util.HashSet<String>();
        int lastKeyIdx = start;
        for (int k = start + 1; k < end; k++) {
            if (lines.get(k).isKeyVal) lastKeyIdx = k;
        }

        /* Emit header */
        out.append(lines.get(start).content).append(lines.get(start).eol);
        if (lastKeyIdx == start) appendNewKeys(out, targetValues, handled, lines.get(start).eol, defaultEol);

        for (int k = start + 1; k < end; k++) {
            LineEntry le = lines.get(k);
            if (le.isKeyVal && !isSecretLikeKey(le.keyLower) && targetValues.containsKey(le.keyLower)) {
                String wantVal = targetValues.get(le.keyLower);
                handled.add(le.keyLower);
                if (wantVal == null) {
                    /* removed key */
                } else if (isProfileDiff || !le.valRaw.equals(wantVal)) {
                    out.append(le.valStartSep).append(wantVal).append(le.eol);
                } else {
                    out.append(le.content).append(le.eol);
                }
            } else {
                out.append(le.content).append(le.eol);
            }

            if (k == lastKeyIdx) {
                appendNewKeys(out, targetValues, handled, le.eol, defaultEol);
            }
        }
    }

    /** Below the last key line of a section, or below its header when it has none. */
    private static void appendNewKeys(
            StringBuilder out, Map<String, String> values, Set<String> handled, String lineEol, String defaultEol) {
        String eol = lineEol.length() > 0 ? lineEol : defaultEol;
        for (Map.Entry<String, String> e : values.entrySet()) {
            if (handled.contains(e.getKey()) || e.getValue() == null) continue;
            if (out.length() > 0 && out.charAt(out.length() - 1) != '\n') out.append(defaultEol);
            out.append(e.getKey()).append('=').append(e.getValue()).append(eol);
            handled.add(e.getKey());
        }
    }

    private static void appendProfileSection(StringBuilder sb, Profile p, String eol) {
        sb.append('[').append(p.name).append(']').append(eol);
        sb.append("host=").append(p.host).append(eol);
        sb.append("port=").append(p.port).append(eol);
        sb.append("tls=").append(p.useTls ? "1" : "0").append(eol);
        sb.append("ca_path=").append(p.caPath == null ? "" : p.caPath).append(eol);
        if (p.hasWireGuardTunnel()) {
            sb.append("wg_conf_sealed=").append(p.wgConfSealed).append(eol);
        }
    }

    private static Map<String, String> ownedProfileMap(Profile p) {
        Map<String, String> m = new LinkedHashMap<String, String>();
        m.put("host", p.host);
        m.put("port", String.valueOf(p.port));
        m.put("tls", p.useTls ? "1" : "0");
        m.put("ca_path", p.caPath == null ? "" : p.caPath);
        if (p.hasWireGuardTunnel()) {
            m.put("wg_conf_sealed", p.wgConfSealed);
        }
        return m;
    }

    private static Map<String, String> ownedSettingsMap(GlobalSettings s) {
        Map<String, String> m = new LinkedHashMap<String, String>();
        m.put("default_tls", s.defaultTls ? "1" : "0");
        m.put("image_compression", s.preferredCompression);
        m.put("scale_mode", s.scaleMode);
        m.put("renderer", s.renderer);
        m.put("force_resolution", s.forceResolution ? "1" : "0");
        m.put("forced_width", String.valueOf(s.forcedWidth));
        m.put("forced_height", String.valueOf(s.forcedHeight));
        m.put("clipboard_mode", s.clipboardMode);
        m.put("file_xfer_enabled", s.fileXferEnabled ? "1" : "0");
        m.put("download_policy", s.downloadPolicy);
        m.put("audio_playback_enabled", s.audioPlaybackEnabled ? "1" : "0");
        m.put("audio_record_enabled", s.audioRecordEnabled ? "1" : "0");
        m.put("webdav_enabled", s.webdavEnabled ? "1" : "0");
        m.put("webdav_readonly", s.webdavReadonly ? "1" : "0");
        m.put("webdav_dir", s.webdavDir == null ? "" : s.webdavDir);
        m.put("log_verbose", s.logVerbose ? "1" : "0");
        m.put("theme_mode", s.themeMode.key());
        m.put("input_mode", s.inputMode);
        m.put("keyboard_mode", s.keyboardMode);
        m.put("pan_button_visible", s.panButtonVisible);
        m.put("local_crosshair_cursor", s.localCrosshairCursor ? "1" : "0");
        m.put("stream_report", s.streamReport ? "1" : "0");
        for (int i = 0; i < GlobalSettings.FORM_FACTORS.length; i++) {
            String ff = GlobalSettings.FORM_FACTORS[i];
            GlobalSettings.FormFactorLayout fl = s.layoutFor(ff);
            m.put(ff + "_auto_insets", fl.autoInsets ? "1" : "0");
            m.put(ff + "_immersive", fl.immersive ? "1" : "0");
            m.put(ff + "_guard_top", String.valueOf(fl.guardTop));
            m.put(ff + "_guard_bottom", String.valueOf(fl.guardBottom));
            m.put(ff + "_guard_left", String.valueOf(fl.guardLeft));
            m.put(ff + "_guard_right", String.valueOf(fl.guardRight));
            m.put(ff + "_floating_edge", fl.floatingEdge);
            m.put(ff + "_floating_pos", String.valueOf(fl.floatingPos));
            m.put(ff + "_pan_x", String.valueOf(fl.panX));
            m.put(ff + "_pan_y", String.valueOf(fl.panY));
        }
        return m;
    }

    private static boolean applyProfileKey(Profile p, String key, String val) {
        if ("host".equals(key)) {
            p.host = val;
            return true;
        }
        if ("port".equals(key)) {
            try {
                p.port = Integer.parseInt(val);
                return p.port >= 1 && p.port <= 65535;
            } catch (NumberFormatException e) {
                return false;
            }
        }
        if ("tls".equals(key)) {
            p.useTls = parseBool(val, true);
            return true;
        }
        if ("ca_path".equals(key)) {
            p.caPath = val;
            return true;
        }
        if ("wg_conf_sealed".equals(key)) {
            p.wgConfSealed = val;
            return true;
        }
        return true; /* Preserve unknown profile keys untouched without failing the profile. */
    }

    private static void applySetting(GlobalSettings s, String key, String val) {
        if ("default_tls".equals(key)) s.defaultTls = parseBool(val, true);
        else if ("image_compression".equals(key)) s.preferredCompression = val;
        else if ("preferred_compression".equals(key)) {
            // Up to 0.2.0 every file had this key, with "lz" when nobody had chosen anything.
            if (!"lz".equals(val)) s.preferredCompression = val;
        }
        else if ("scale_mode".equals(key)) s.scaleMode = val;
        else if ("renderer".equals(key)) s.renderer = val;
        else if ("force_resolution".equals(key)) s.forceResolution = parseBool(val, false);
        else if ("forced_width".equals(key)) s.forcedWidth = parseInt(val, s.forcedWidth);
        else if ("forced_height".equals(key)) s.forcedHeight = parseInt(val, s.forcedHeight);
        else if ("clipboard_mode".equals(key)) s.clipboardMode = val;
        else if ("file_xfer_enabled".equals(key)) s.fileXferEnabled = parseBool(val, true);
        else if ("download_policy".equals(key)) s.downloadPolicy = val;
        else if ("audio_playback_enabled".equals(key)) s.audioPlaybackEnabled = parseBool(val, true);
        else if ("audio_record_enabled".equals(key)) s.audioRecordEnabled = parseBool(val, false);
        else if ("webdav_enabled".equals(key)) s.webdavEnabled = parseBool(val, false);
        else if ("webdav_readonly".equals(key)) s.webdavReadonly = parseBool(val, true);
        else if ("webdav_dir".equals(key)) s.webdavDir = val == null ? "" : val.trim();
        else if ("log_verbose".equals(key)) s.logVerbose = parseBool(val, false);
        else if ("theme_mode".equals(key)) s.themeMode = ThemeMode.parse(val);
        else if ("input_mode".equals(key)) s.inputMode = val;
        else if ("keyboard_mode".equals(key)) s.keyboardMode = val;
        else if ("pan_button_visible".equals(key)) s.panButtonVisible = val;
        else if ("local_crosshair_cursor".equals(key)) s.localCrosshairCursor = parseBool(val, false);
        else if ("stream_report".equals(key)) s.streamReport = parseBool(val, false);
        else {
            for (int i = 0; i < GlobalSettings.FORM_FACTORS.length; i++) {
                String ff = GlobalSettings.FORM_FACTORS[i];
                if (!key.startsWith(ff + "_")) continue;
                String sub = key.substring(ff.length() + 1);
                GlobalSettings.FormFactorLayout fl = s.layoutFor(ff);
                if ("auto_insets".equals(sub)) fl.autoInsets = parseBool(val, true);
                else if ("immersive".equals(sub)) fl.immersive = parseBool(val, true);
                else if ("guard_top".equals(sub)) fl.guardTop = parseInt(val, fl.guardTop);
                else if ("guard_bottom".equals(sub)) fl.guardBottom = parseInt(val, fl.guardBottom);
                else if ("guard_left".equals(sub)) fl.guardLeft = parseInt(val, fl.guardLeft);
                else if ("guard_right".equals(sub)) fl.guardRight = parseInt(val, fl.guardRight);
                else if ("floating_edge".equals(sub)) fl.floatingEdge = val;
                else if ("floating_pos".equals(sub)) fl.floatingPos = parseInt(val, fl.floatingPos);
                else if ("pan_x".equals(sub)) fl.panX = parseInt(val, fl.panX);
                else if ("pan_y".equals(sub)) fl.panY = parseInt(val, fl.panY);
                break;
            }
        }
    }

    private static boolean parseBool(String v, boolean def) {
        if (v == null) return def;
        String s = v.trim().toLowerCase(Locale.US);
        if ("1".equals(s) || "true".equals(s) || "yes".equals(s) || "on".equals(s)) return true;
        if ("0".equals(s) || "false".equals(s) || "no".equals(s) || "off".equals(s)) return false;
        return def;
    }

    private static int parseInt(String v, int def) {
        try {
            return Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    /** True when the text has a password-like value or a sealed WireGuard tunnel: not for every eye. */
    public static boolean hasSecrets(String text) {
        for (LineEntry le : splitLines(text)) {
            int eq = le.content.indexOf('=');
            if (eq <= 0 || le.content.substring(eq + 1).trim().length() == 0) continue;
            String key = le.content.substring(0, eq).trim().toLowerCase(Locale.US);
            if (isSecretLikeKey(key) || "wg_conf_sealed".equals(key)) return true;
        }
        return false;
    }

    private static boolean isSecretLikeKey(String k) {
        return "password".equals(k) || "passwd".equals(k) || "pass".equals(k)
                || "pwd".equals(k) || "ticket".equals(k) || "secret".equals(k)
                || "token".equals(k);
    }

    private static String detectEol(String text) {
        int idx = text.indexOf('\n');
        if (idx > 0 && text.charAt(idx - 1) == '\r') return "\r\n";
        return "\n";
    }

    private static List<LineEntry> splitLines(String text) {
        List<LineEntry> out = new ArrayList<LineEntry>();
        int n = text.length();
        int start = 0;
        while (start < n) {
            int nl = text.indexOf('\n', start);
            if (nl < 0) {
                out.add(new LineEntry(text.substring(start), ""));
                break;
            }
            if (nl > start && text.charAt(nl - 1) == '\r') {
                out.add(new LineEntry(text.substring(start, nl - 1), "\r\n"));
            } else {
                out.add(new LineEntry(text.substring(start, nl), "\n"));
            }
            start = nl + 1;
        }
        return out;
    }
}
