/* SPDX-License-Identifier: MIT */
package org.retespice.core.vault;

import java.net.InetAddress;

import org.retespice.core.config.Profile;

/** Which PINs and which connections the password vault accepts (R2.5, R2.7). */
public final class VaultPolicy {
    public static final int MIN_PIN = 6;
    public static final int MAX_PIN = 19;

    private VaultPolicy() {}

    /** ASCII digits only. The value is never parsed as a number: leading zeros count. */
    public static boolean isValidPin(char[] pin) {
        if (pin == null || pin.length < MIN_PIN || pin.length > MAX_PIN) return false;
        for (int i = 0; i < pin.length; i++) {
            if (pin[i] < '0' || pin[i] > '9') return false;
        }
        return true;
    }

    /** TLS to anywhere, or plaintext to a private address written as numbers. */
    public static boolean canStore(Profile p) {
        return p != null && (p.useTls || isPrivateAddress(p.host));
    }

    /** Names are refused: what they point to changes with the network. Never does a DNS lookup. */
    public static boolean isPrivateAddress(String host) {
        if (host == null) return false;
        if (host.indexOf(':') < 0) return isPrivateV4(host);
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if (c == '%' && i > 0) break; // interface scope, as in fe80::1%wlan0
            if (Character.digit(c, 16) < 0 && c != ':' && c != '.' || c > 0x7F) return false;
        }
        byte[] a;
        try {
            int scope = host.indexOf('%');
            a = InetAddress.getByName(scope < 0 ? host : host.substring(0, scope)).getAddress();
        } catch (Exception notAnAddress) {
            return false;
        }
        if (a.length == 4) return isPrivateV4(a[0] & 0xFF, a[1] & 0xFF);
        if ((a[0] & 0xFE) == 0xFC) return true;                          // fc00::/7
        if ((a[0] & 0xFF) == 0xFE && (a[1] & 0xC0) == 0x80) return true; // fe80::/10
        for (int i = 0; i < 15; i++) if (a[i] != 0) return false;
        return a[15] == 1;                                               // ::1
    }

    private static boolean isPrivateV4(String host) {
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) return false;
        int[] v = new int[4];
        for (int i = 0; i < 4; i++) {
            String s = parts[i];
            // "010" is octal to some resolvers, so it is not the address it looks like.
            if (s.length() == 0 || s.length() > 3 || s.length() > 1 && s.charAt(0) == '0') return false;
            for (int k = 0; k < s.length(); k++) {
                if (s.charAt(k) < '0' || s.charAt(k) > '9') return false;
                v[i] = v[i] * 10 + (s.charAt(k) - '0');
            }
            if (v[i] > 255) return false;
        }
        return isPrivateV4(v[0], v[1]);
    }

    private static boolean isPrivateV4(int a, int b) {
        return a == 10 || a == 127 || a == 192 && b == 168 || a == 172 && b >= 16 && b <= 31;
    }
}
