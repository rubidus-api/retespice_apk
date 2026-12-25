/* SPDX-License-Identifier: MIT */
package org.retespice.core.config;

import java.nio.charset.Charset;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * SPICE connection profile compatible with RubraSpice INI sections.
 * WireGuard field wgConfSealed is preserved verbatim (D5) even though ReteSpice does not run WireGuard.
 */
public final class Profile {

    public static final int MAX_PROFILES = 32;
    public static final int MAX_NAME_BYTES = 63;
    public static final int MAX_HOST_BYTES = 127;
    public static final int MAX_CA_BYTES = 259;
    public static final int MAX_WG_BYTES = 2303;

    private static final Charset UTF8 = Charset.forName("UTF-8");

    public String name = "";
    public String host = "";
    public int port = 5900;
    public boolean useTls = true;
    public String caPath = "";
    public String wgConfSealed = "";

    public Profile() {}

    public Profile(String name, String host, int port, boolean useTls, String caPath, String wgConfSealed) {
        this.name = name == null ? "" : name;
        this.host = host == null ? "" : host;
        this.port = port;
        this.useTls = useTls;
        this.caPath = caPath == null ? "" : caPath;
        this.wgConfSealed = wgConfSealed == null ? "" : wgConfSealed;
    }

    public Profile copy() {
        return new Profile(name, host, port, useTls, caPath, wgConfSealed);
    }

    public boolean hasWireGuardTunnel() {
        return wgConfSealed != null && wgConfSealed.length() > 0;
    }

    /** Returns null if valid, or a short error message. */
    public String validate() {
        if (name == null) return "Profile name is required.";
        byte[] nBytes = name.getBytes(UTF8);
        if (nBytes.length == 0 || nBytes.length > MAX_NAME_BYTES) {
            return "Profile name must be 1.." + MAX_NAME_BYTES + " UTF-8 bytes.";
        }
        if (name.charAt(0) == ' ' || name.charAt(name.length() - 1) == ' ') {
            return "Profile name must not start or end with a space.";
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x20 || c == 0x7F || c == '[' || c == ']' || c == '=') {
                return "Profile name contains an invalid character.";
            }
        }
        if ("settings".equals(name.toLowerCase(Locale.US))) {
            return "Profile name 'settings' is reserved.";
        }

        if (host == null || host.length() == 0) return "Host is required.";
        byte[] hBytes = host.getBytes(UTF8);
        if (hBytes.length > MAX_HOST_BYTES) {
            return "Host exceeds " + MAX_HOST_BYTES + " UTF-8 bytes.";
        }
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if (c <= 0x20 || c == 0x7F) {
                return "Host must not contain whitespace or control characters.";
            }
            if (c == '=' || c == '#') return "Host contains an invalid character.";
        }

        if (port < 1 || port > 65535) {
            return "Port must be between 1 and 65535.";
        }

        String ca = caPath == null ? "" : caPath;
        byte[] cBytes = ca.getBytes(UTF8);
        if (cBytes.length > MAX_CA_BYTES) {
            return "CA path exceeds " + MAX_CA_BYTES + " UTF-8 bytes.";
        }
        if (ca.length() > 0 && (ca.charAt(0) == ' ' || ca.charAt(ca.length() - 1) == ' ')) {
            return "CA path must not start or end with a space.";
        }
        for (int i = 0; i < ca.length(); i++) {
            char c = ca.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                return "CA path contains control characters.";
            }
        }

        String wg = wgConfSealed == null ? "" : wgConfSealed;
        byte[] wBytes = wg.getBytes(UTF8);
        if (wBytes.length > MAX_WG_BYTES || !isValidSealedText(wg)) {
            return "Invalid wg_conf_sealed value.";
        }
        return null;
    }

    private static boolean isValidSealedText(String s) {
        if (s.length() == 0) return true;
        boolean dollar = s.charAt(0) == '$';
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '+' || c == '/' || c == '='
                    || (dollar && (c == '$' || c == ',' || c == '-' || c == '.' || c == '_'));
            if (!ok) return false;
        }
        return true;
    }

    /** Matches RubraSpice R3.15: "<src> (copy)", "(copy 2)" .. "(copy 99)", UTF-8 boundary safe. */
    public static String copyName(List<Profile> existing, Set<String> keptNames, String src) {
        if (src == null || src.length() == 0) return null;
        byte[] srcBytes = src.getBytes(UTF8);
        for (int n = 1; n <= 99; n++) {
            String suffix = (n == 1) ? " (copy)" : (" (copy " + n + ")");
            byte[] sufBytes = suffix.getBytes(UTF8);
            int maxBase = MAX_NAME_BYTES - sufBytes.length;
            if (maxBase <= 0) return null;
            int baseLen = Math.min(srcBytes.length, maxBase);
            while (baseLen > 0 && baseLen < srcBytes.length && (srcBytes[baseLen] & 0xC0) == 0x80) {
                baseLen--;
            }
            String base = new String(srcBytes, 0, baseLen, UTF8).replaceAll(" +$", "");
            if (base.length() == 0) return null;
            String candidate = base + suffix;
            if ("settings".equals(candidate.toLowerCase(Locale.US))) continue;
            if (!isNameTaken(existing, keptNames, candidate)) {
                return candidate;
            }
        }
        return null;
    }

    private static boolean isNameTaken(List<Profile> existing, Set<String> keptNames, String candidate) {
        String low = candidate.toLowerCase(Locale.US);
        if (existing != null) {
            for (int i = 0; i < existing.size(); i++) {
                if (low.equals(existing.get(i).name.toLowerCase(Locale.US))) return true;
            }
        }
        if (keptNames != null) {
            for (String k : keptNames) {
                if (k != null && low.equals(k.toLowerCase(Locale.US))) return true;
            }
        }
        return false;
    }
}
