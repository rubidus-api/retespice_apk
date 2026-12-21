/* SPDX-License-Identifier: MIT */
package org.retespice.core.proto;

import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;

import org.reteget.core.tls.X509Cert;

/**
 * Pure-Java PEM certificate reader and Base64 decoder (API 9 safe, no java.util.Base64).
 */
public final class PemCerts {

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final String BEGIN_MARKER = "-----BEGIN CERTIFICATE-----";
    private static final String END_MARKER = "-----END CERTIFICATE-----";

    private PemCerts() {}

    public static List<X509Cert> parsePemCertificates(byte[] pemBytes) {
        if (pemBytes == null || pemBytes.length == 0) {
            return new ArrayList<X509Cert>();
        }
        return parsePemCertificates(new String(pemBytes, UTF8));
    }

    public static List<X509Cert> parsePemCertificates(String pemText) {
        List<X509Cert> certs = new ArrayList<X509Cert>();
        if (pemText == null || pemText.length() == 0) return certs;

        int pos = 0;
        while (true) {
            int start = pemText.indexOf(BEGIN_MARKER, pos);
            if (start < 0) break;
            int bodyStart = start + BEGIN_MARKER.length();
            int end = pemText.indexOf(END_MARKER, bodyStart);
            if (end < 0) {
                throw new IllegalArgumentException("unterminated PEM certificate block");
            }
            String b64 = pemText.substring(bodyStart, end);
            byte[] der = decodeBase64(b64);
            X509Cert cert = X509Cert.parse(der);
            if (cert == null) {
                throw new IllegalArgumentException("failed to parse X.509 certificate in PEM");
            }
            certs.add(cert);
            pos = end + END_MARKER.length();
        }
        return certs;
    }

    /** Decodes standard Base64 ignoring ASCII whitespace. */
    public static byte[] decodeBase64(String input) {
        if (input == null) throw new IllegalArgumentException("null base64");
        StringBuilder clean = new StringBuilder(input.length());
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c == ' ' || c == '\r' || c == '\n' || c == '\t') continue;
            clean.append(c);
        }
        int len = clean.length();
        if (len == 0) return new byte[0];
        if ((len & 3) != 0) throw new IllegalArgumentException("invalid base64 length");

        int pad = 0;
        if (clean.charAt(len - 1) == '=') pad++;
        if (clean.charAt(len - 2) == '=') pad++;
        int outLen = (len / 4) * 3 - pad;
        byte[] out = new byte[outLen];

        int o = 0;
        for (int i = 0; i < len; i += 4) {
            int c0 = b64Val(clean.charAt(i));
            int c1 = b64Val(clean.charAt(i + 1));
            char ch2 = clean.charAt(i + 2);
            char ch3 = clean.charAt(i + 3);
            if (c0 < 0 || c1 < 0) throw new IllegalArgumentException("invalid base64 character");
            int c2 = (ch2 == '=') ? 0 : b64Val(ch2);
            int c3 = (ch3 == '=') ? 0 : b64Val(ch3);
            if (c2 < 0 || c3 < 0) throw new IllegalArgumentException("invalid base64 character");
            if (ch2 == '=' && ch3 != '=') throw new IllegalArgumentException("invalid base64 padding");
            if ((ch2 == '=' || ch3 == '=') && i + 4 < len) {
                throw new IllegalArgumentException("unexpected base64 padding before end");
            }

            int triple = (c0 << 18) | (c1 << 12) | (c2 << 6) | c3;
            out[o++] = (byte) ((triple >>> 16) & 0xFF);
            if (ch2 != '=') out[o++] = (byte) ((triple >>> 8) & 0xFF);
            if (ch3 != '=') out[o++] = (byte) (triple & 0xFF);
        }
        return out;
    }

    private static int b64Val(char c) {
        if (c >= 'A' && c <= 'Z') return c - 'A';
        if (c >= 'a' && c <= 'z') return c - 'a' + 26;
        if (c >= '0' && c <= '9') return c - '0' + 52;
        if (c == '+') return 62;
        if (c == '/') return 63;
        return -1;
    }
}
