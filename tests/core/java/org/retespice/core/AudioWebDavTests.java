/* SPDX-License-Identifier: MIT */
package org.retespice.core;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.util.Arrays;

import org.retespice.core.audio.AudioState;
import org.retespice.core.proto.SpiceChannel;
import org.retespice.core.proto.SpiceProto;
import org.retespice.core.webdav.WebDavServer;

/**
 * Pure-Java unit, HTTP/DAV integration, and loopback mock tests for P5 Audio & WebDAV.
 */
final class AudioWebDavTests {

    private static final Charset UTF8 = Charset.forName("UTF-8");

    private AudioWebDavTests() {}

    static void runAll(DisplayCodecTests.Checker c) throws Exception {
        testAudioPlaybackAndRecord(c);
        testAudioPcmHelpers(c);
        testWebDavHelpersAndSecurity(c);
        testWebDavHttpMethods(c);
        testMockAudioAndWebDavLoopback(c);
    }

    private static void testAudioPlaybackAndRecord(DisplayCodecTests.Checker c) {
        AudioState.PlaybackState pb = new AudioState.PlaybackState();
        final boolean[] sawStart = new boolean[1];
        final boolean[] sawStop = new boolean[1];
        final boolean[] sawMute = new boolean[1];
        final int[] sawDataLen = new int[1];
        AudioState.PlaybackCallbacks cbs = new AudioState.PlaybackCallbacks() {
            @Override public void onStart(int ch, int freq, int mode) { sawStart[0] = (ch == 2 && freq == 48000); }
            @Override public void onStop() { sawStop[0] = true; }
            @Override public void onMode(int mode) {}
            @Override public void onData(long ts, int mode, byte[] d, int off, int len) { sawDataLen[0] = len; }
            @Override public void onVolume(int nch, int[] vol) {}
            @Override public void onMute(boolean muted) { sawMute[0] = muted; }
        };

        byte[] modeRaw = new byte[6];
        SpiceProto.putU16LE(modeRaw, 4, SpiceProto.AUDIO_DATA_MODE_RAW);
        pb.handleMsg(SpiceProto.MSG_PLAYBACK_MODE, modeRaw, cbs);
        c.checkEq("pb mode RAW", SpiceProto.AUDIO_DATA_MODE_RAW, pb.mode);

        byte[] modeCelt = new byte[6];
        SpiceProto.putU16LE(modeCelt, 4, SpiceProto.AUDIO_DATA_MODE_CELT_0_5_1);
        boolean threwUnsup = false;
        try { pb.handleMsg(SpiceProto.MSG_PLAYBACK_MODE, modeCelt, cbs); }
        catch (UnsupportedOperationException ex) { threwUnsup = true; }
        c.check("pb rejects CELT", threwUnsup);

        byte[] start = new byte[10];
        SpiceProto.putU32LE(start, 0, 2);
        SpiceProto.putU16LE(start, 4, SpiceProto.AUDIO_FMT_S16);
        SpiceProto.putU32LE(start, 6, 48000);
        pb.handleMsg(SpiceProto.MSG_PLAYBACK_START, start, cbs);
        c.check("pb started cb", sawStart[0] && pb.started);

        byte[] badStart = new byte[10];
        SpiceProto.putU32LE(badStart, 0, 3); // invalid channels
        SpiceProto.putU16LE(badStart, 4, SpiceProto.AUDIO_FMT_S16);
        SpiceProto.putU32LE(badStart, 6, 48000);
        boolean threwBad = false;
        try { pb.handleMsg(SpiceProto.MSG_PLAYBACK_START, badStart, cbs); }
        catch (IllegalArgumentException ex) { threwBad = true; }
        c.check("pb rejects 3ch", threwBad);

        byte[] data = new byte[4 + 16];
        SpiceProto.putU32LE(data, 0, 500);
        pb.handleMsg(SpiceProto.MSG_PLAYBACK_DATA, data, cbs);
        c.checkEq("pb data len", 16, sawDataLen[0]);
        c.checkEq("pb packetsRx", 1L, pb.packetsRx);
        c.checkEq("pb framesRx", 4L, pb.framesRx); // 16 / (2*2)

        byte[] vol = new byte[5];
        vol[0] = 2;
        SpiceProto.putU16LE(vol, 1, 32768);
        SpiceProto.putU16LE(vol, 3, 65535);
        pb.handleMsg(SpiceProto.MSG_PLAYBACK_VOLUME, vol, cbs);
        c.checkEq("pb nvolume", 2, pb.nvolume);

        pb.handleMsg(SpiceProto.MSG_PLAYBACK_MUTE, new byte[] { 1 }, cbs);
        c.check("pb muted", sawMute[0] && pb.muted);

        byte[] lat = new byte[4];
        SpiceProto.putU32LE(lat, 0, 42);
        pb.handleMsg(SpiceProto.MSG_PLAYBACK_LATENCY, lat, cbs);
        c.checkEq("pb latency", 42L, pb.latencyMs);

        pb.handleMsg(SpiceProto.MSG_PLAYBACK_STOP, new byte[0], cbs);
        c.check("pb stopped", sawStop[0] && !pb.started);

        // Record
        AudioState.RecordState rec = new AudioState.RecordState();
        final boolean[] recStarted = new boolean[1];
        rec.handleMsg(SpiceProto.MSG_RECORD_START, start, new AudioState.RecordCallbacks() {
            @Override public void onStart(int ch, int freq) { recStarted[0] = true; }
            @Override public void onStop() {}
            @Override public void onVolume(int nch, int[] v) {}
            @Override public void onMute(boolean m) {}
        });
        c.check("rec started", recStarted[0] && rec.started);
        c.checkEq("rec mode len", 6, AudioState.encodeRecordMode(10, SpiceProto.AUDIO_DATA_MODE_RAW).length);
        c.checkEq("rec start mark len", 4, AudioState.encodeRecordStartMark(10).length);
        byte[] rd = AudioState.encodeRecordData(77, new byte[] { 1, 2, 3 }, 0, 3);
        c.checkEq("rec data len", 7, rd.length);
        c.checkEq("rec data ts", 77L, SpiceProto.getU32LE(rd, 0));
    }

    private static void testAudioPcmHelpers(DisplayCodecTests.Checker c) {
        c.check("vol empty=1.0", Math.abs(AudioState.volumeToFloat(0, null) - 1.0f) < 0.001f);
        float half = AudioState.volumeToFloat(2, new int[] { 32768, 32767 });
        c.check("vol half~0.5", Math.abs(half - 0.5f) < 0.01f);

        byte[] src = new byte[4];
        src[0] = (byte) 0xE8; src[1] = 0x03; // +1000
        src[2] = (byte) 0x18; src[3] = (byte) 0xFC; // -1000
        byte[] dst = new byte[4];

        AudioState.scalePcmS16Le(src, 0, 4, 1.0f, true, dst);
        c.check("pcm muted zeroes", Arrays.equals(new byte[4], dst));

        AudioState.scalePcmS16Le(src, 0, 4, 1.0f, false, dst);
        c.check("pcm identity", Arrays.equals(src, dst));

        AudioState.scalePcmS16Le(src, 0, 4, 0.5f, false, dst);
        short s0 = (short) ((dst[0] & 0xFF) | ((dst[1] & 0xFF) << 8));
        short s1 = (short) ((dst[2] & 0xFF) | ((dst[3] & 0xFF) << 8));
        c.checkEq("pcm half +500", 500, (int) s0);
        c.checkEq("pcm half -500", -500, (int) s1);
    }

    private static void testWebDavHelpersAndSecurity(DisplayCodecTests.Checker c) throws Exception {
        byte[] nm = (WebDavServer.PORT_NAME + "\0").getBytes(UTF8);
        byte[] piBytes = new byte[9 + nm.length];
        SpiceProto.putU32LE(piBytes, 0, nm.length);
        SpiceProto.putU32LE(piBytes, 4, 9);
        piBytes[8] = 1;
        System.arraycopy(nm, 0, piBytes, 9, nm.length);
        WebDavServer.PortInit pi = WebDavServer.parsePortInit(piBytes);
        c.checkEq("port init name", WebDavServer.PORT_NAME, pi.name);
        c.check("port init opened", pi.opened);

        // MuxDemux 1-byte split + EOF frame
        byte[] f1 = WebDavServer.encodeMuxFrame(55L, "abc".getBytes(UTF8), 0, 3);
        byte[] f2 = WebDavServer.encodeMuxFrame(55L, null, 0, 0);
        byte[] both = new byte[f1.length + f2.length];
        System.arraycopy(f1, 0, both, 0, f1.length);
        System.arraycopy(f2, 0, both, f1.length, f2.length);
        final StringBuilder got = new StringBuilder();
        final boolean[] sawEof = new boolean[1];
        WebDavServer.MuxDemux demux = new WebDavServer.MuxDemux();
        for (int i = 0; i < both.length; i++) {
            demux.feed(both, i, 1, new WebDavServer.FrameCallback() {
                @Override public void onFrame(long cid, byte[] pl, int len) {
                    if (len == 0) sawEof[0] = true;
                    else got.append(new String(pl, 0, len, UTF8));
                }
            });
        }
        c.checkEq("mux 1B payload", "abc", got.toString());
        c.check("mux 1B EOF", sawEof[0]);

        c.checkEq("norm root", "", WebDavServer.normalizePath("/"));
        c.checkEq("norm korean", "문서/보고서.txt",
                WebDavServer.normalizePath("/%EB%AC%B8%EC%84%9C/%EB%B3%B4%EA%B3%A0%EC%84%9C.txt"));
        c.checkEq("extract dest", "sub/a.txt",
                WebDavServer.extractDestPath("http://localhost:9843/sub/a.txt"));

        String[] badPaths = {
            "/../etc/passwd", "/%2e%2e/secret", "/a\\b", "/CON", "/COM1.txt", "/NUL", "/bad.", "/bad "
        };
        for (int i = 0; i < badPaths.length; i++) {
            boolean rejected = false;
            try { WebDavServer.normalizePath(badPaths[i]); }
            catch (SecurityException ex) { rejected = true; }
            c.check("reject bad path " + badPaths[i], rejected);
        }
        c.checkEq("xmlEscape", "&lt;a&amp;b&gt;", WebDavServer.xmlEscape("<a&b>"));
        c.checkEq("shareState WAITING", WebDavServer.ShareState.WAITING,
                WebDavServer.shareState(true, "/tmp", false, true));
        c.checkEq("shareState ACTIVE_RO", WebDavServer.ShareState.ACTIVE_RO,
                WebDavServer.shareState(true, "/tmp", true, true));
    }

    private static String runDavReq(WebDavServer.LocalFileBackend be, boolean ro, String rawReq) throws IOException {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final WebDavServer.MuxDemux demux = new WebDavServer.MuxDemux();
        WebDavServer srv = new WebDavServer(be, ro, new WebDavServer.TxCallback() {
            @Override public void onTxMuxFrame(byte[] frame) throws IOException {
                demux.feed(frame, 0, frame.length, new WebDavServer.FrameCallback() {
                    @Override public void onFrame(long cid, byte[] pl, int len) {
                        if (len > 0) out.write(pl, 0, len);
                    }
                });
            }
        });
        byte[] b = rawReq.getBytes(UTF8);
        srv.onFrame(1L, b, b.length);
        return new String(out.toByteArray(), UTF8);
    }

    private static void testWebDavHttpMethods(DisplayCodecTests.Checker c) throws Exception {
        File tmp = new File(System.getProperty("java.io.tmpdir"), "retespice-dav-test-" + System.nanoTime());
        try {
            WebDavServer.LocalFileBackend be = new WebDavServer.LocalFileBackend(tmp);

            String optRo = runDavReq(be, true, "OPTIONS / HTTP/1.1\r\nHost: localhost\r\n\r\n");
            c.check("DAV OPTIONS RO 200", optRo.startsWith("HTTP/1.1 200 OK") && optRo.indexOf("PUT") < 0);

            String putRo = runDavReq(be, true,
                    "PUT /nope.txt HTTP/1.1\r\nHost: localhost\r\nContent-Length: 2\r\n\r\nhi");
            c.check("DAV RO rejects PUT 403", putRo.startsWith("HTTP/1.1 403 Forbidden"));

            String mk = runDavReq(be, false, "MKCOL /sub HTTP/1.1\r\nHost: localhost\r\n\r\n");
            c.check("DAV MKCOL 201", mk.startsWith("HTTP/1.1 201 Created"));

            String put1 = runDavReq(be, false,
                    "PUT /sub/a.txt HTTP/1.1\r\nHost: localhost\r\nContent-Length: 10\r\n\r\n0123456789");
            c.check("DAV PUT new 201", put1.startsWith("HTTP/1.1 201 Created"));

            String put2 = runDavReq(be, false,
                    "PUT /sub/a.txt HTTP/1.1\r\nHost: localhost\r\nContent-Length: 10\r\n\r\nABCDEFGHIJ");
            c.check("DAV PUT overwrite 204", put2.startsWith("HTTP/1.1 204 No Content"));

            String putCh = runDavReq(be, false,
                    "PUT /sub/c.txt HTTP/1.1\r\nHost: localhost\r\nTransfer-Encoding: chunked\r\n\r\n"
                    + "5\r\nhello\r\n1\r\n-\r\n5\r\nworld\r\n0\r\n\r\n");
            c.check("DAV PUT chunked 201", putCh.startsWith("HTTP/1.1 201 Created"));
            String getCh = runDavReq(be, true, "GET /sub/c.txt HTTP/1.1\r\nHost: localhost\r\n\r\n");
            c.check("DAV GET chunked body", getCh.endsWith("\r\n\r\nhello-world"));

            String rng = runDavReq(be, true,
                    "GET /sub/a.txt HTTP/1.1\r\nHost: localhost\r\nRange: bytes=2-5\r\n\r\n");
            c.check("DAV Range 206", rng.startsWith("HTTP/1.1 206 Partial Content") && rng.endsWith("\r\n\r\nCDEF"));

            String rngBad = runDavReq(be, true,
                    "GET /sub/a.txt HTTP/1.1\r\nHost: localhost\r\nRange: bytes=99-100\r\n\r\n");
            c.check("DAV Range 416", rngBad.startsWith("HTTP/1.1 416"));

            String pf = runDavReq(be, true,
                    "PROPFIND /sub HTTP/1.1\r\nHost: localhost\r\nDepth: 1\r\n\r\n");
            c.check("DAV PROPFIND 207", pf.startsWith("HTTP/1.1 207 Multi-Status") && pf.indexOf("a.txt") > 0);

            String pfInf = runDavReq(be, true,
                    "PROPFIND /sub HTTP/1.1\r\nHost: localhost\r\nDepth: infinity\r\n\r\n");
            c.check("DAV PROPFIND inf 403", pfInf.startsWith("HTTP/1.1 403"));

            String cp = runDavReq(be, false,
                    "COPY /sub/a.txt HTTP/1.1\r\nHost: localhost\r\nDestination: http://localhost/sub/b.txt\r\n\r\n");
            c.check("DAV COPY 201", cp.startsWith("HTTP/1.1 201 Created"));

            String mvFail = runDavReq(be, false,
                    "MOVE /sub/a.txt HTTP/1.1\r\nHost: localhost\r\nDestination: /sub/b.txt\r\nOverwrite: F\r\n\r\n");
            c.check("DAV MOVE no-overwrite 412", mvFail.startsWith("HTTP/1.1 412"));

            String mvOk = runDavReq(be, false,
                    "MOVE /sub/a.txt HTTP/1.1\r\nHost: localhost\r\nDestination: /sub/d.txt\r\n\r\n");
            c.check("DAV MOVE 201", mvOk.startsWith("HTTP/1.1 201 Created"));

            String lk = runDavReq(be, false, "LOCK /sub/d.txt HTTP/1.1\r\nHost: localhost\r\n\r\n");
            c.check("DAV LOCK 200", lk.startsWith("HTTP/1.1 200 OK") && lk.indexOf("Lock-Token:") > 0);

            String ul = runDavReq(be, false, "UNLOCK /sub/d.txt HTTP/1.1\r\nHost: localhost\r\n\r\n");
            c.check("DAV UNLOCK 204", ul.startsWith("HTTP/1.1 204 No Content"));

            String delRoot = runDavReq(be, false, "DELETE / HTTP/1.1\r\nHost: localhost\r\n\r\n");
            c.check("DAV DELETE root 403", delRoot.startsWith("HTTP/1.1 403"));

            String del = runDavReq(be, false, "DELETE /sub HTTP/1.1\r\nHost: localhost\r\n\r\n");
            c.check("DAV DELETE dir 204", del.startsWith("HTTP/1.1 204 No Content"));
        } finally {
            deleteTree(tmp);
        }
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (int i = 0; i < kids.length; i++) deleteTree(kids[i]);
            }
        }
        f.delete();
    }

    private static void testMockAudioAndWebDavLoopback(DisplayCodecTests.Checker c) throws Exception {
        MockSpiceServer srv = new MockSpiceServer();
        File tmp = new File(System.getProperty("java.io.tmpdir"), "retespice-wd-loop-" + System.nanoTime());
        try {
            srv.expectedPassword = "pw";
            srv.enableAudioAndWebDav = true;
            srv.startAudioWebDavSession();

            // 1. Playback channel
            final AudioState.PlaybackState pb = new AudioState.PlaybackState();
            SpiceChannel pbCh = new SpiceChannel(
                    SpiceChannel.openTcp("127.0.0.1", srv.port(), 5000),
                    SpiceProto.defaultMaxMsgBytes(SpiceProto.CH_PLAYBACK));
            try {
                SpiceChannel.HandshakeOptions po = new SpiceChannel.HandshakeOptions();
                po.connectionId = 4242;
                po.channelType = SpiceProto.CH_PLAYBACK;
                po.channelCaps = (1 << SpiceProto.PLAYBACK_CAP_VOLUME);
                po.passwordChars = "pw".toCharArray();
                po.useTls = false;
                pbCh.handshake(po);
                SpiceChannel.MsgHeader hdr = new SpiceChannel.MsgHeader();
                for (int i = 0; i < 8; i++) {
                    byte[] body = pbCh.readMsg(hdr);
                    pbCh.dispatchMsg(hdr, body, new SpiceChannel.SubMsgHandler() {
                        @Override public void onSubMsg(int t, byte[] b) { pb.handleMsg(t, b, null); }
                    });
                    if (hdr.type == SpiceProto.MSG_PLAYBACK_STOP) break;
                }
            } finally {
                pbCh.close();
            }

            // 2. Record channel
            final AudioState.RecordState rec = new AudioState.RecordState();
            SpiceChannel rcCh = new SpiceChannel(
                    SpiceChannel.openTcp("127.0.0.1", srv.port(), 5000),
                    SpiceProto.defaultMaxMsgBytes(SpiceProto.CH_RECORD));
            try {
                SpiceChannel.HandshakeOptions ro = new SpiceChannel.HandshakeOptions();
                ro.connectionId = 4242;
                ro.channelType = SpiceProto.CH_RECORD;
                ro.passwordChars = "pw".toCharArray();
                ro.useTls = false;
                rcCh.handshake(ro);
                SpiceChannel.MsgHeader hdr = new SpiceChannel.MsgHeader();
                byte[] body = rcCh.readMsg(hdr);
                rcCh.dispatchMsg(hdr, body, new SpiceChannel.SubMsgHandler() {
                    @Override public void onSubMsg(int t, byte[] b) { rec.handleMsg(t, b, null); }
                });
                rcCh.sendRecordMode(0, SpiceProto.AUDIO_DATA_MODE_RAW);
                rcCh.sendRecordStartMark(0);
                rcCh.sendRecordData(20, new byte[16], 0, 16);
            } finally {
                rcCh.close();
            }

            // 3. WebDAV channel
            final SpiceChannel wdCh = new SpiceChannel(
                    SpiceChannel.openTcp("127.0.0.1", srv.port(), 5000),
                    SpiceProto.defaultMaxMsgBytes(SpiceProto.CH_WEBDAV));
            try {
                SpiceChannel.HandshakeOptions wo = new SpiceChannel.HandshakeOptions();
                wo.connectionId = 4242;
                wo.channelType = SpiceProto.CH_WEBDAV;
                wo.passwordChars = "pw".toCharArray();
                wo.useTls = false;
                wdCh.handshake(wo);

                WebDavServer.LocalFileBackend be = new WebDavServer.LocalFileBackend(tmp);
                final WebDavServer wdSrv = new WebDavServer(be, true, new WebDavServer.TxCallback() {
                    @Override public void onTxMuxFrame(byte[] frame) throws IOException {
                        wdCh.sendSpiceVmcData(frame, 0, frame.length);
                    }
                });
                final WebDavServer.MuxDemux demux = new WebDavServer.MuxDemux();
                SpiceChannel.MsgHeader hdr = new SpiceChannel.MsgHeader();
                for (int i = 0; i < 4; i++) {
                    byte[] body = wdCh.readMsg(hdr);
                    wdCh.dispatchMsg(hdr, body, new SpiceChannel.SubMsgHandler() {
                        @Override public void onSubMsg(int t, byte[] b) throws IOException {
                            if (t == SpiceProto.MSG_PORT_INIT) {
                                wdCh.sendPortEvent(SpiceProto.PORT_EVENT_OPENED);
                            } else if (t == SpiceProto.MSG_SPICEVMC_DATA) {
                                demux.feed(b, 0, b.length, new WebDavServer.FrameCallback() {
                                    @Override public void onFrame(long cid, byte[] pl, int len) throws IOException {
                                        wdSrv.onFrame(cid, pl, len);
                                    }
                                });
                            }
                        }
                    });
                    if (wdSrv.requestCount() > 0) break;
                }
            } finally {
                wdCh.close();
            }

            srv.join(4000);
            if (srv.serverFailure != null) {
                System.err.println("mock audio/webdav failure: " + srv.serverFailure);
            }
            c.check("audio/webdav srv no failure", srv.serverFailure == null);
            c.checkEq("pb loopback packets", 1L, pb.packetsRx);
            c.checkEq("pb loopback freq", 48000, pb.frequency);
            c.check("rec loopback started", rec.started);
            c.check("mock got rec mode", srv.gotRecordMode);
            c.check("mock got rec mark", srv.gotRecordStartMark);
            c.check("mock got rec data", srv.gotRecordData);
            c.check("mock got webdav OPENED", srv.gotWebDavPortOpened);
            c.check("mock webdav OPTIONS 200",
                    srv.lastWebDavResponse != null
                    && srv.lastWebDavResponse.startsWith("HTTP/1.1 200 OK")
                    && srv.lastWebDavResponse.indexOf("DAV: 1, 2") > 0);
        } finally {
            srv.close();
            deleteTree(tmp);
        }
    }
}
