/* SPDX-License-Identifier: MIT */
package org.retespice.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.security.KeyStore;
import java.util.Arrays;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;

import org.reteget.core.tls.CertificatePolicy;
import org.retespice.core.codec.CodecException;
import org.retespice.core.display.DisplayBudget;
import org.retespice.core.display.DisplayState;
import org.retespice.core.proto.SpiceChannel;
import org.retespice.core.proto.SpiceProto;
import org.retespice.core.proto.SpiceTls;

/** Closing, memory limits and slow or broken servers: RFC 0005, stage 2 (T062, T071, T072). */
final class LifecycleTests {

    private LifecycleTests() {}

    static void runAll(DisplayCodecTests.Checker c) throws Exception {
        testStalledClose(c, null);
        SSLContext tls = serverContext();
        testStalledClose(c, tls);
        testOldTlsServer(c, tls);
        testSlowHandshakes(c);
        testBadServerKey(c);
        testBodyGrowsWithData(c);
        testDecoderOutOfMemory(c);
        testSurfaceBudget(c);
    }

    // ------------------------------------------------------------------ T062: closing

    private static SSLContext serverContext() throws Exception {
        File dir = Files.createTempDirectory("retespice-tls").toFile();
        File store = new File(dir, "k.p12");
        try {
            Process p = new ProcessBuilder(System.getProperty("java.home") + "/bin/keytool", "-genkeypair",
                    "-alias", "k", "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=localhost",
                    "-storetype", "PKCS12", "-keystore", store.getPath(), "-storepass", "changeit")
                    .redirectErrorStream(true).redirectOutput(new File(dir, "log")).start();
            if (p.waitFor() != 0) throw new IOException("keytool failed");
            KeyStore ks = KeyStore.getInstance("PKCS12");
            FileInputStream in = new FileInputStream(store);
            try { ks.load(in, "changeit".toCharArray()); } finally { in.close(); }
            KeyManagerFactory k = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            k.init(ks, "changeit".toCharArray());
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(k.getKeyManagers(), null, null);
            return ctx;
        } finally {
            store.delete();
            new File(dir, "log").delete();
            dir.delete();
        }
    }

    /** A server that answers the handshake and then never reads again. */
    private static void testStalledClose(DisplayCodecTests.Checker c, final SSLContext tls) throws Exception {
        String kind = tls == null ? "plaintext" : "TLS";
        final InetAddress lo = InetAddress.getByName("127.0.0.1");
        final ServerSocket ss = tls == null ? new ServerSocket(0, 1, lo)
                : tls.getServerSocketFactory().createServerSocket(0, 1, lo);
        final Socket[] peer = new Socket[1];
        Thread server = daemon(new Runnable() {
            @Override public void run() {
                try {
                    peer[0] = ss.accept();
                    if (tls != null) ((SSLSocket) peer[0]).startHandshake();
                } catch (IOException ignored) {}
            }
        });
        final SpiceChannel.SpiceTransport tr = tls == null
                ? SpiceChannel.openTcp("127.0.0.1", ss.getLocalPort(), 5000)
                : SpiceTls.connectTransport("127.0.0.1", ss.getLocalPort(), 5000, CertificatePolicy.insecure());
        server.join(5000);
        final SpiceChannel ch = new SpiceChannel(tr, 0);
        final long[] lastWrite = { System.nanoTime() };
        Thread writer = daemon(new Runnable() {
            @Override public void run() {
                byte[] b = new byte[16384];
                try {
                    while (true) {
                        ch.writeMsg(1, b);
                        lastWrite[0] = System.nanoTime();
                    }
                } catch (IOException ignored) {}
            }
        });
        long limit = System.nanoTime() + 20000000000L;
        while (System.nanoTime() - lastWrite[0] < 500000000L && System.nanoTime() < limit) Thread.sleep(50);
        c.check(kind + ": the writer is stalled before the close", writer.isAlive());
        Thread closer = daemon(new Runnable() {
            @Override public void run() {
                try { ch.close(); } catch (IOException ignored) {}
            }
        });
        closer.join(1000);
        c.check(kind + ": close returns within 1 s while a writer is stalled", !closer.isAlive());
        writer.join(1000);
        c.check(kind + ": close ends the stalled writer", !writer.isAlive());
        ss.close();
        if (peer[0] != null && tls == null) peer[0].close();
    }

    /** The first attempt speaks TLS 1.3; the second one gets its own socket and the rest of the time. */
    private static void testOldTlsServer(DisplayCodecTests.Checker c, SSLContext tls) throws Exception {
        final javax.net.ssl.SSLServerSocket ss = (javax.net.ssl.SSLServerSocket) tls.getServerSocketFactory()
                .createServerSocket(0, 2, InetAddress.getByName("127.0.0.1"));
        ss.setEnabledProtocols(new String[] { "TLSv1.2" });
        daemon(new Runnable() {
            @Override public void run() {
                for (int i = 0; i < 2; i++) {
                    try {
                        Socket s = ss.accept();
                        s.getOutputStream().write(s.getInputStream().read());
                    } catch (IOException ignored) {}
                }
            }
        });
        SpiceChannel.SpiceTransport tr = SpiceTls.connectTransport(
                "127.0.0.1", ss.getLocalPort(), 5000, CertificatePolicy.insecure());
        tr.out().write(42);
        tr.out().flush();
        c.check("a TLS 1.2 server still connects: " + tr.tlsSummary(),
                tr.tlsSummary().contains("1.2") && tr.in().read() == 42);
        tr.close();
        ss.close();
    }

    // ------------------------------------------------------------------ T071: slow and broken servers

    /** Sends one byte every 100 ms, so no single read ever times out. */
    private static ServerSocket trickle(final byte[] data) throws IOException {
        final ServerSocket ss = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        daemon(new Runnable() {
            @Override public void run() {
                try {
                    OutputStream out = ss.accept().getOutputStream();
                    for (int i = 0; i < data.length; i++) {
                        out.write(data[i]);
                        Thread.sleep(100);
                    }
                } catch (Exception ignored) {}
            }
        });
        return ss;
    }

    private static void testSlowHandshakes(DisplayCodecTests.Checker c) throws Exception {
        byte[] link = linkReply(new byte[SpiceProto.TICKET_PUBKEY_BYTES]);
        ServerSocket ss = trickle(link);
        SpiceChannel ch = new SpiceChannel(SpiceChannel.openTcp("127.0.0.1", ss.getLocalPort(), 5000), 0);
        SpiceChannel.HandshakeOptions o = new SpiceChannel.HandshakeOptions();
        o.totalTimeoutMs = 700;
        long t0 = System.nanoTime();
        String err = "none";
        try { ch.handshake(o); } catch (IOException ex) { err = ex.getClass().getSimpleName(); }
        long ms = (System.nanoTime() - t0) / 1000000L;
        c.checkEq("a slow link ends with a timeout", "SocketTimeoutException", err);
        c.check("a slow link ends at the limit, took " + ms, ms >= 600 && ms < 3000);
        ch.close();
        ss.close();

        byte[] record = new byte[16005]; // one TLS handshake record that never completes
        record[0] = 22; record[1] = 3; record[2] = 3; record[3] = 0x3e; record[4] = (byte) 0x80;
        ss = trickle(record);
        t0 = System.nanoTime();
        err = "none";
        try {
            SpiceTls.connectTransport("127.0.0.1", ss.getLocalPort(), 5000, 700, CertificatePolicy.insecure()).close();
        } catch (IOException ex) { err = ex.getClass().getSimpleName(); }
        ms = (System.nanoTime() - t0) / 1000000L;
        c.checkEq("a slow TLS handshake ends with a timeout", "SocketTimeoutException", err);
        c.check("a slow TLS handshake ends at the limit, took " + ms, ms >= 600 && ms < 3000);
        ss.close();
    }

    private static byte[] linkReply(byte[] key) {
        byte[] r = new byte[16 + 178 + 4];
        SpiceProto.putU32LE(r, 0, SpiceProto.MAGIC);
        SpiceProto.putU32LE(r, 4, SpiceProto.VERSION_MAJOR);
        SpiceProto.putU32LE(r, 8, SpiceProto.VERSION_MINOR);
        SpiceProto.putU32LE(r, 12, 178 + 4);
        System.arraycopy(key, 0, r, 20, key.length);
        SpiceProto.putU32LE(r, 182, 1);
        SpiceProto.putU32LE(r, 190, 178);
        SpiceProto.putU32LE(r, 194, (1L << SpiceProto.COMMON_CAP_AUTH_SELECTION)
                | (1L << SpiceProto.COMMON_CAP_AUTH_SPICE) | (1L << SpiceProto.COMMON_CAP_MINI_HEADER));
        return r;
    }

    private static SpiceChannel fakeChannel(final InputStream in, int maxMsg) {
        return new SpiceChannel(new SpiceChannel.SpiceTransport() {
            @Override public InputStream in() { return in; }
            @Override public OutputStream out() { return new ByteArrayOutputStream(); }
            @Override public String tlsSummary() { return ""; }
            @Override public void setReadTimeout(int ms) {}
            @Override public void close() {}
        }, maxMsg);
    }

    private static void testBadServerKey(DisplayCodecTests.Checker c) {
        byte[] junk = new byte[SpiceProto.TICKET_PUBKEY_BYTES];
        Arrays.fill(junk, (byte) 0x41);
        String got = "no error";
        try {
            fakeChannel(new ByteArrayInputStream(linkReply(junk)), 0).handshake(new SpiceChannel.HandshakeOptions());
        } catch (Exception ex) {
            got = ex.getClass().getSimpleName();
        }
        c.checkEq("a broken server key is an I/O error", "LinkException", got);
    }

    // ------------------------------------------------------------------ T072: memory

    private static byte[] message(int declared, int sent) {
        byte[] m = new byte[SpiceProto.FULL_HEADER_SIZE + sent];
        SpiceProto.putU16LE(m, 8, 300);
        SpiceProto.putU32LE(m, 10, declared);
        for (int i = 0; i < sent; i++) m[SpiceProto.FULL_HEADER_SIZE + i] = (byte) (i * 31 + (i >> 8));
        return m;
    }

    private static void testBodyGrowsWithData(DisplayCodecTests.Checker c) throws Exception {
        final int[] largest = new int[1];
        final byte[] small = message(60 << 20, 1000);
        SpiceChannel ch = fakeChannel(new ByteArrayInputStream(small) {
            @Override public synchronized int read(byte[] b, int off, int len) {
                largest[0] = Math.max(largest[0], b.length);
                return super.read(b, off, len);
            }
        }, 64 << 20);
        String err = "none";
        try { ch.readMsg(new SpiceChannel.MsgHeader()); } catch (EOFException ex) { err = "EOF"; }
        c.checkEq("a declared but unsent body is an EOF", "EOF", err);
        c.check("the body is not allocated before its data comes, buffer " + largest[0], largest[0] <= 65536);

        int[] sizes = { 0, 1, 65535, 65536, 65537, 262144, 262145, 3000001 };
        boolean same = true;
        for (int n : sizes) {
            byte[] m = message(n, n);
            SpiceChannel.MsgHeader h = new SpiceChannel.MsgHeader();
            byte[] body = fakeChannel(new ByteArrayInputStream(m), 64 << 20).readMsg(h);
            same &= body.length == n && h.size == n
                    && Arrays.equals(body, Arrays.copyOfRange(m, SpiceProto.FULL_HEADER_SIZE, m.length));
        }
        c.check("bodies of every size arrive complete", same);
    }

    private static byte[] create(int sid, int w, int h, boolean primary) {
        byte[] m = new byte[20];
        SpiceProto.putU32LE(m, 0, sid);
        SpiceProto.putU32LE(m, 4, w);
        SpiceProto.putU32LE(m, 8, h);
        SpiceProto.putU32LE(m, 12, SpiceProto.SURFACE_FMT_32_xRGB);
        SpiceProto.putU32LE(m, 16, primary ? SpiceProto.SURFACE_FLAG_PRIMARY : 0);
        return m;
    }

    private static int code(DisplayState st, int type, byte[] msg) {
        try {
            st.handleMsgAsyncDecode(type, msg);
            return 0;
        } catch (CodecException ex) {
            return ex.code;
        } catch (Throwable t) {
            return -1;
        }
    }

    private static void testDecoderOutOfMemory(DisplayCodecTests.Checker c) {
        DisplayState st = new DisplayState(DisplayBudget.forHeapMb(256));
        st.jpegDecoder = new DisplayState.JpegDecoder() {
            @Override public boolean decode(byte[] d, int off, int len, int w, int h, int[] out) {
                throw new OutOfMemoryError("test");
            }
        };
        code(st, SpiceProto.MSG_DISPLAY_SURFACE_CREATE, create(0, 64, 64, true));
        byte[] m = new byte[57 + 18 + 4 + 8];
        for (int at : new int[] { 4, 25 }) {
            SpiceProto.putI32LE(m, at + 8, 16);
            SpiceProto.putI32LE(m, at + 12, 16);
        }
        SpiceProto.putU32LE(m, 21, 57);
        SpiceProto.putU16LE(m, 41, SpiceProto.ROPD_OP_PUT);
        m[65] = (byte) SpiceProto.IMAGE_TYPE_JPEG;
        SpiceProto.putU32LE(m, 67, 16);
        SpiceProto.putU32LE(m, 71, 16);
        SpiceProto.putU32LE(m, 75, 8);
        c.checkEq("no memory while drawing fails that drawing only", CodecException.NOMEM,
                code(st, SpiceProto.MSG_DISPLAY_DRAW_COPY, m));
        c.check("the screen survives a failed drawing", st.primarySurface() != null);
    }

    private static void testSurfaceBudget(DisplayCodecTests.Checker c) {
        int mb = 1024 * 1024;
        // One surface may take 4 MiB, all of them together twice that.
        DisplayState st = new DisplayState(new DisplayBudget(4 * mb, mb, mb, mb / 4, false));
        int type = SpiceProto.MSG_DISPLAY_SURFACE_CREATE;
        c.checkEq("the primary fits", 0, code(st, type, create(0, 1024, 512, true)));
        c.checkEq("an offscreen surface fits", 0, code(st, type, create(1, 1024, 1024, false)));
        c.checkEq("the last one fits", 0, code(st, type, create(2, 1024, 512, false)));
        c.checkEq("surfaces together stay in the budget", CodecException.NOMEM,
                code(st, type, create(3, 16, 16, false)));
        c.checkEq("a surface can be replaced by one of its size", 0, code(st, type, create(2, 512, 1024, false)));
        DisplayState.Surface before = st.findSurface(2);
        c.checkEq("a too large replacement is refused", CodecException.NOMEM,
                code(st, type, create(2, 1024, 1024, false)));
        c.check("a refused replacement keeps the old surface", before != null && st.findSurface(2) == before);
        code(st, SpiceProto.MSG_DISPLAY_SURFACE_DESTROY, new byte[] { 1, 0, 0, 0 });
        c.checkEq("destroyed surfaces return their memory", 0, code(st, type, create(3, 1024, 1024, false)));
        c.check("the primary was never lost", st.primarySurface() != null && st.primarySurface().width == 1024);
    }

    private static Thread daemon(Runnable r) {
        Thread t = new Thread(r, "lifecycle-test");
        t.setDaemon(true);
        t.start();
        return t;
    }
}
