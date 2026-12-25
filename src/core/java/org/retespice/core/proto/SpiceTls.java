/* SPDX-License-Identifier: MIT */
package org.retespice.core.proto;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.IDN;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import javax.net.ssl.X509TrustManager;

import org.reteget.core.tls.CertificatePolicy;
import org.reteget.core.tls.HostnameChecker;
import org.reteget.core.tls.PathValidator;
import org.reteget.core.tls.Tls12Socket;
import org.reteget.core.tls.Tls13Socket;
import org.reteget.core.tls.TlsConnection;
import org.reteget.core.tls.TlsVersionException;
import org.reteget.core.tls.X509Cert;

/**
 * Pure-Java SPICE TLS connector wrapping the read-only vendored org.reteget.core.tls engine.
 * Supports custom CA PEM anchors, bundled roots, optional platform trust manager, and
 * per-server SHA-256 certificate pinning without modifying vendor/reteget_tls/.
 */
public final class SpiceTls {

    /** Thrown when certificate verification fails and the user may confirm or reject the pin. */
    public static final class PinRequiredException extends CertificateException {
        public final boolean changed;
        public final String fingerprint;
        public final String reason;

        public PinRequiredException(boolean changed, String fingerprint, String reason) {
            super(changed ? ("certificate fingerprint changed: " + fingerprint)
                          : ("untrusted certificate (" + reason + "): " + fingerprint));
            this.changed = changed;
            this.fingerprint = fingerprint;
            this.reason = reason;
        }
    }

    /** Walks cause chain to unwrap PinRequiredException from TlsException. */
    public static PinRequiredException findPinException(Throwable t) {
        Throwable cur = t;
        for (int i = 0; i < 8 && cur != null; i++) {
            if (cur instanceof PinRequiredException) return (PinRequiredException) cur;
            cur = cur.getCause();
        }
        return null;
    }

    /** One server certificate that every channel of a connection must show. */
    public static final class CertBinding {
        private String fingerprint;

        /** @param expected the certificate a saved password belongs to, or null to take the first one seen. */
        public CertBinding(String expected) { fingerprint = expected; }

        public synchronized String fingerprint() { return fingerprint; }

        private synchronized boolean accept(String seen) {
            if (fingerprint == null) fingerprint = seen;
            return fingerprint.equals(seen);
        }
    }

    public static final class CertBindingException extends CertificateException {
        CertBindingException() { super("the server certificate is not the one this password was saved for"); }
    }

    /** Adds the binding to a policy. The base check comes first, so a binding never makes a certificate acceptable. */
    public static CertificatePolicy bind(final CertificatePolicy base, final CertBinding binding) {
        if (binding == null) return base;
        return new CertificatePolicy() {
            @Override
            public void check(String host, X509Cert[] chain, X509Certificate[] platformChain)
                    throws CertificateException {
                base.check(host, chain, platformChain);
                if (!binding.accept(CertificatePolicy.fingerprint(chain[0].der))) throw new CertBindingException();
            }
        };
    }

    public static boolean isCertBindingFailure(Throwable t) {
        for (int i = 0; i < 8 && t != null; i++, t = t.getCause()) {
            if (t instanceof CertBindingException) return true;
        }
        return false;
    }

    private SpiceTls() {}

    public static CertificatePolicy createPolicy(
            final List<X509Cert> trustAnchors,
            final X509TrustManager platformTrustManager,
            final String recordedPin,
            final boolean allowPinPrompt) {
        final List<X509Cert> anchors = trustAnchors == null
                ? Collections.<X509Cert>emptyList() : trustAnchors;
        final String pin = (recordedPin != null && recordedPin.trim().length() > 0)
                ? recordedPin.trim().toUpperCase(Locale.US) : null;

        return new CertificatePolicy() {
            @Override
            public void check(String host, X509Cert[] chain, X509Certificate[] platformChain)
                    throws CertificateException {
                if (chain == null || chain.length == 0 || chain[0] == null) {
                    throw new CertificateException("empty server certificate chain");
                }
                String fp = CertificatePolicy.fingerprint(chain[0].der);
                if (pin != null) {
                    if (!pin.equals(fp)) {
                        throw new PinRequiredException(true, fp, "certificate fingerprint changed");
                    }
                    return;
                }

                String reason = validateStandard(host, chain, platformChain, anchors, platformTrustManager);
                if (reason == null) {
                    return;
                }
                if (allowPinPrompt) {
                    throw new PinRequiredException(false, fp, reason);
                }
                throw new CertificateException(reason);
            }
        };
    }

    private static String validateStandard(
            String host,
            X509Cert[] chain,
            X509Certificate[] platformChain,
            List<X509Cert> anchors,
            X509TrustManager platformTrustManager) {
        if (!HostnameChecker.matches(host, chain[0])) {
            return "certificate does not match host " + host;
        }
        String pathReason = "no trust anchors configured";
        if (!anchors.isEmpty()) {
            pathReason = PathValidator.validate(chain, anchors, System.currentTimeMillis());
            if (pathReason == null) {
                return null;
            }
        }
        if (platformTrustManager != null && platformChain != null) {
            String authType = chain[0].publicKey.isRsa() ? "ECDHE_RSA" : "ECDHE_ECDSA";
            try {
                platformTrustManager.checkServerTrusted(platformChain, authType);
                return null;
            } catch (CertificateException e) {
                return pathReason + " (platform: " + e.getMessage() + ")";
            } catch (RuntimeException e) {
                return pathReason + " (platform: " + e + ")";
            }
        }
        return pathReason;
    }

    /**
     * Tries TLS 1.3 first (ALPN disabled for SPICE); retries TLS 1.2 ONLY when the server
     * indicates it does not speak TLS 1.3 (TlsVersionException). Certificate/pin/signature
     * failures are never downgraded. Returns a SpiceTransport supporting setReadTimeout().
     */
    public static SpiceChannel.SpiceTransport connectTransport(
            String host, int port, int timeoutMs, CertificatePolicy policy) throws IOException {
        return connectTransport(host, port, timeoutMs, SpiceProto.HANDSHAKE_LIMIT_MS, policy);
    }

    /** @param totalMs limit for all TLS handshakes together; timeoutMs limits the connect and each read */
    public static SpiceChannel.SpiceTransport connectTransport(
            String host, int port, int timeoutMs, int totalMs, CertificatePolicy policy) throws IOException {
        return connectTransport(host, port, timeoutMs, totalMs, policy, new OpenSockets());
    }

    static SpiceChannel.SpiceTransport connectTransport(
            String host, int port, int timeoutMs, int totalMs, CertificatePolicy policy, OpenSockets sockets)
            throws IOException {
        if (host == null || host.trim().length() == 0) {
            throw new IllegalArgumentException("host is required");
        }
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("invalid port: " + port);
        }
        if (policy == null) {
            throw new IllegalArgumentException("CertificatePolicy is required");
        }
        String asciiHost = IDN.toASCII(host.trim()).toLowerCase(Locale.US);
        int ms = timeoutMs > 0 ? timeoutMs : 8000;
        long startNanos = System.nanoTime();
        Socket chosenSock = openRawSocket(asciiHost, port, ms, sockets);
        TlsConnection chosenTls = null;
        Watchdog limit = new Watchdog(chosenSock, totalMs);
        try {
            chosenTls = Tls13Socket.over(chosenSock, asciiHost, policy, null, false, false);
        } catch (TlsVersionException e) {
            /* second attempt below */
        } finally {
            limit.finish();
        }
        if (chosenTls == null) {
            chosenSock = openRawSocket(asciiHost, port, ms, sockets);
            limit = new Watchdog(chosenSock, totalMs - (System.nanoTime() - startNanos) / 1000000L);
            try {
                chosenTls = Tls12Socket.over(chosenSock, asciiHost, policy, null, false);
            } finally {
                limit.finish();
            }
        }
        final Socket activeSock = chosenSock;
        final TlsConnection tls = chosenTls;
        final InputStream sin = tls.getInputStream();
        final OutputStream sout = tls.getOutputStream();
        final String summary = tls.getSummary();
        return new SpiceChannel.SpiceTransport() {
            @Override public InputStream in() { return sin; }
            @Override public OutputStream out() { return sout; }
            @Override public String tlsSummary() { return summary; }
            @Override public void setReadTimeout(int tMs) throws IOException {
                activeSock.setSoTimeout(tMs > 0 ? tMs : 0);
            }
            @Override public void close() throws IOException {
                // The socket goes first and there is no close_notify: sending one waits for the write
                // lock, which a writer keeps for as long as the server does not read.
                activeSock.close();
            }
        };
    }

    private static Socket openRawSocket(String host, int port, int timeoutMs, OpenSockets sockets)
            throws IOException {
        Socket s = new Socket();
        sockets.add(OpenSockets.of(s));
        try {
            s.connect(new InetSocketAddress(host, port), timeoutMs);
            s.setTcpNoDelay(true);
            try { s.setKeepAlive(true); } catch (IOException ignored) {}
            try { s.setReceiveBufferSize(512 * 1024); } catch (IOException ignored) {}
            try { s.setSendBufferSize(128 * 1024); } catch (IOException ignored) {}
            s.setSoTimeout(timeoutMs);
            return s;
        } catch (IOException e) {
            try { s.close(); } catch (IOException ignored) {}
            throw e;
        }
    }

    /**
     * Tries TLS 1.3 first; retries TLS 1.2 ONLY when the server indicates it does not speak
     * TLS 1.3 (TlsVersionException). Certificate/pin/signature failures are never downgraded.
     */
    public static TlsConnection connect(String host, int port, int timeoutMs, CertificatePolicy policy)
            throws IOException {
        if (host == null || host.trim().length() == 0) {
            throw new IllegalArgumentException("host is required");
        }
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("invalid port: " + port);
        }
        if (policy == null) {
            throw new IllegalArgumentException("CertificatePolicy is required");
        }
        String asciiHost = IDN.toASCII(host.trim()).toLowerCase(Locale.US);
        try {
            return Tls13Socket.connect(asciiHost, port, timeoutMs, policy);
        } catch (TlsVersionException e) {
            return Tls12Socket.connect(asciiHost, port, timeoutMs, policy);
        }
    }
}
