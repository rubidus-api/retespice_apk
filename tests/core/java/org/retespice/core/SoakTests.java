/* SPDX-License-Identifier: MIT */
package org.retespice.core;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.retespice.core.agent.VdAgent;
import org.retespice.core.display.DisplayBudget;
import org.retespice.core.display.DisplayState;
import org.retespice.core.proto.SpiceChannel;
import org.retespice.core.proto.SpiceProto;
import org.retespice.core.webdav.WebDavServer;

/**
 * Deterministic P6 soak and stress tests covering connection cycling, display LRU budget
 * enforcement & frame recovery, vdagent chunked streaming, and WebDAV slot recycling.
 */
final class SoakTests {

    private static final Charset UTF8 = Charset.forName("UTF-8");

    private SoakTests() {}

    static void runAll(DisplayCodecTests.Checker c) throws Exception {
        test100CycleConnectSoak(c);
        testDisplayBudgetAndRecoverySoak(c);
        testVdAgentStreamingSoak(c);
        testWebDavSlotRecyclingSoak(c);
    }

    private static void test100CycleConnectSoak(DisplayCodecTests.Checker c) throws Exception {
        MockSpiceServer srv = new MockSpiceServer();
        try {
            srv.expectedPassword = "soak-pw";
            srv.sendMiniHeader = true;
            srv.startAcceptSequential(100);

            int okCount = 0;
            SpiceChannel.MsgHeader hdr = new SpiceChannel.MsgHeader();
            for (int cycle = 0; cycle < 100; cycle++) {
                SpiceChannel ch = new SpiceChannel(
                        SpiceChannel.openTcp("127.0.0.1", srv.port(), 5000),
                        SpiceProto.defaultMaxMsgBytes(SpiceProto.CH_MAIN));
                try {
                    SpiceChannel.HandshakeOptions opts = new SpiceChannel.HandshakeOptions();
                    opts.connectionId = 0;
                    opts.channelType = SpiceProto.CH_MAIN;
                    opts.passwordChars = "soak-pw".toCharArray();
                    opts.useTls = false;
                    ch.handshake(opts);

                    final boolean[] gotInit = new boolean[1];
                    final boolean[] gotList = new boolean[1];
                    for (int step = 0; step < 6 && !(gotInit[0] && gotList[0]); step++) {
                        byte[] body = ch.readMsg(hdr);
                        ch.dispatchMsg(hdr, body, new SpiceChannel.SubMsgHandler() {
                            @Override public void onSubMsg(int type, byte[] subBody) throws IOException {
                                if (type == SpiceProto.MSG_MAIN_INIT) {
                                    SpiceChannel.parseMainInit(subBody);
                                    gotInit[0] = true;
                                    ch.sendAttachChannels();
                                } else if (type == SpiceProto.MSG_MAIN_CHANNELS_LIST) {
                                    SpiceChannel.ChannelId[] list = SpiceChannel.parseChannelsList(subBody);
                                    gotList[0] = (list.length == 3);
                                }
                            }
                        });
                    }
                    if (gotInit[0] && gotList[0]) okCount++;
                } finally {
                    ch.close();
                }
            }
            srv.join(10000);
            c.checkEq("soak 100-cycle connects OK", 100, okCount);
            c.check("soak 100-cycle srv no failure", srv.serverFailure == null);
        } finally {
            srv.close();
        }
    }

    private static void testDisplayBudgetAndRecoverySoak(DisplayCodecTests.Checker c) throws Exception {
        int maxCache = 32 * 1024;
        DisplayBudget budget = new DisplayBudget(4 * 1024 * 1024, maxCache, 32 * 1024, 16 * 1024, false);
        DisplayState st = new DisplayState(budget);

        byte[] sc = new byte[20];
        SpiceProto.putU32LE(sc, 4, 64);
        SpiceProto.putU32LE(sc, 8, 64);
        SpiceProto.putU32LE(sc, 12, SpiceProto.SURFACE_FMT_32_xRGB);
        SpiceProto.putU32LE(sc, 16, SpiceProto.SURFACE_FLAG_PRIMARY);
        st.handleMsg(SpiceProto.MSG_DISPLAY_SURFACE_CREATE, sc);

        boolean cacheBounded = true;
        int imgW = 16, imgH = 16, stride = 64;
        int pxBytes = stride * imgH;
        // Build reusable DRAW_COPY BITMAP message with unique cache ID per iteration
        byte[] dc = new byte[57 + 18 + 18 + pxBytes];
        SpiceProto.putI32LE(dc, 4, 0);
        SpiceProto.putI32LE(dc, 8, 0);
        SpiceProto.putI32LE(dc, 12, imgH);
        SpiceProto.putI32LE(dc, 16, imgW);
        dc[20] = SpiceProto.CLIP_NONE;
        SpiceProto.putU32LE(dc, 21, 57);
        SpiceProto.putI32LE(dc, 25, 0);
        SpiceProto.putI32LE(dc, 29, 0);
        SpiceProto.putI32LE(dc, 33, imgH);
        SpiceProto.putI32LE(dc, 37, imgW);
        SpiceProto.putU16LE(dc, 41, SpiceProto.ROPD_OP_PUT);
        dc[65] = SpiceProto.IMAGE_TYPE_BITMAP;
        dc[66] = SpiceProto.IMAGE_FLAG_CACHE_ME;
        SpiceProto.putU32LE(dc, 67, imgW);
        SpiceProto.putU32LE(dc, 71, imgH);
        dc[75] = SpiceProto.BITMAP_FMT_32BIT;
        dc[76] = SpiceProto.BITMAP_FLAG_TOP_DOWN;
        SpiceProto.putU32LE(dc, 77, imgW);
        SpiceProto.putU32LE(dc, 81, imgH);
        SpiceProto.putU32LE(dc, 85, stride);
        SpiceProto.putU32LE(dc, 89, 0); // palette_offset = 0

        byte[] fill = new byte[41];
        SpiceProto.putI32LE(fill, 4, 0);
        SpiceProto.putI32LE(fill, 8, 0);
        SpiceProto.putI32LE(fill, 12, 64);
        SpiceProto.putI32LE(fill, 16, 64);
        fill[20] = SpiceProto.CLIP_NONE;
        fill[21] = SpiceProto.BRUSH_SOLID;
        SpiceProto.putU16LE(fill, 26, SpiceProto.ROPD_OP_PUT);

        byte[] cb = new byte[29];
        SpiceProto.putI32LE(cb, 4, 4);
        SpiceProto.putI32LE(cb, 8, 4);
        SpiceProto.putI32LE(cb, 12, 60);
        SpiceProto.putI32LE(cb, 16, 60);
        cb[20] = SpiceProto.CLIP_NONE;
        SpiceProto.putI32LE(cb, 21, 0);
        SpiceProto.putI32LE(cb, 25, 0);

        for (int i = 0; i < 300; i++) {
            SpiceProto.putU32LE(fill, 22, 0x00102030 + i);
            st.handleMsg(SpiceProto.MSG_DISPLAY_DRAW_FILL, fill);
            SpiceProto.putU64LE(dc, 57, 1000L + i);
            dc[93] = (byte) (i & 0xFF);
            st.handleMsg(SpiceProto.MSG_DISPLAY_DRAW_COPY, dc);
            st.handleMsg(SpiceProto.MSG_DISPLAY_COPY_BITS, cb);
            if (st.cacheBytes() > maxCache) {
                cacheBounded = false;
                break;
            }
        }
        c.check("soak display LRU cache bounded", cacheBounded);
        c.check("soak display cache active", st.cacheBytes() > 0L);

        // 20 cycles of destroy + same-size primary recreate preserving keptPixels
        byte[] sd = new byte[4];
        boolean neverBlank = true;
        for (int i = 0; i < 20; i++) {
            st.handleMsg(SpiceProto.MSG_DISPLAY_SURFACE_DESTROY, sd);
            st.handleMsg(SpiceProto.MSG_DISPLAY_SURFACE_CREATE, sc);
            if (st.isPrimaryBlank()) neverBlank = false;
        }
        c.checkEq("soak display primaryKeeps == 20", 20, st.primaryKeeps());
        c.check("soak display never blank on keep", neverBlank);
    }

    private static void testVdAgentStreamingSoak(DisplayCodecTests.Checker c) {
        final List<byte[]> expected = new ArrayList<byte[]>(200);
        final List<byte[]> received = new ArrayList<byte[]>(200);
        VdAgent.RxStream rx = new VdAgent.RxStream();
        VdAgent.RxStream.MessageHandler h = new VdAgent.RxStream.MessageHandler() {
            @Override public void onMessage(int type, long opaque, byte[] payload) {
                received.add(payload);
            }
        };
        int[] primes = new int[] { 13, 37, 113 };
        for (int i = 0; i < 200; i++) {
            int sz = (i == 0) ? 0 : ((i * 83) % 16385);
            byte[] payload = new byte[sz];
            for (int j = 0; j < sz; j++) payload[j] = (byte) ((i * 17 + j * 31) & 0xFF);
            expected.add(payload);
            List<byte[]> chunks = VdAgent.packAndChunk(VdAgent.CLIPBOARD, i, payload);
            int step = primes[i % primes.length];
            for (int k = 0; k < chunks.size(); k++) {
                byte[] ch = chunks.get(k);
                int pos = 0;
                while (pos < ch.length) {
                    int n = Math.min(step, ch.length - pos);
                    rx.feed(ch, pos, n, h);
                    pos += n;
                }
            }
        }
        boolean allExact = (expected.size() == received.size());
        if (allExact) {
            for (int i = 0; i < expected.size(); i++) {
                if (!Arrays.equals(expected.get(i), received.get(i))) {
                    allExact = false;
                    break;
                }
            }
        }
        c.checkEq("soak vdagent msg count", 200, received.size());
        c.check("soak vdagent all payloads exact", allExact);
    }

    private static void testWebDavSlotRecyclingSoak(DisplayCodecTests.Checker c) throws Exception {
        File tmp = new File(System.getProperty("java.io.tmpdir"), "retespice-soak-dav-" + System.nanoTime());
        try {
            WebDavServer.LocalFileBackend be = new WebDavServer.LocalFileBackend(tmp);
            final ByteArrayOutputStream respBuf = new ByteArrayOutputStream();
            final WebDavServer.MuxDemux demux = new WebDavServer.MuxDemux();
            WebDavServer srv = new WebDavServer(be, false, new WebDavServer.TxCallback() {
                @Override public void onTxMuxFrame(byte[] frame) throws IOException {
                    demux.feed(frame, 0, frame.length, new WebDavServer.FrameCallback() {
                        @Override public void onFrame(long cid, byte[] pl, int len) {
                            if (len > 0) respBuf.write(pl, 0, len);
                        }
                    });
                }
            });
            boolean allOk = true;
            for (int i = 1; i <= 50; i++) {
                long cid = i;
                String body = "payload-" + i + "-retespice";
                String name = "f" + i + ".txt";

                respBuf.reset();
                byte[] put = ("PUT /" + name + " HTTP/1.1\r\nHost: localhost\r\nContent-Length: "
                        + body.length() + "\r\n\r\n" + body).getBytes(UTF8);
                srv.onFrame(cid, put, put.length);
                if (!new String(respBuf.toByteArray(), UTF8).startsWith("HTTP/1.1 201")) { allOk = false; break; }

                respBuf.reset();
                byte[] get = ("GET /" + name + " HTTP/1.1\r\nHost: localhost\r\n\r\n").getBytes(UTF8);
                srv.onFrame(cid + 100, get, get.length);
                String getResp = new String(respBuf.toByteArray(), UTF8);
                if (!getResp.startsWith("HTTP/1.1 200") || !getResp.endsWith("\r\n\r\n" + body)) {
                    allOk = false;
                    break;
                }

                respBuf.reset();
                byte[] pf = "PROPFIND / HTTP/1.1\r\nHost: localhost\r\nDepth: 1\r\n\r\n".getBytes(UTF8);
                srv.onFrame(cid + 200, pf, pf.length);
                if (!new String(respBuf.toByteArray(), UTF8).startsWith("HTTP/1.1 207")) { allOk = false; break; }

                respBuf.reset();
                byte[] del = ("DELETE /" + name + " HTTP/1.1\r\nHost: localhost\r\n\r\n").getBytes(UTF8);
                srv.onFrame(cid + 300, del, del.length);
                if (!new String(respBuf.toByteArray(), UTF8).startsWith("HTTP/1.1 204")) { allOk = false; break; }
            }
            c.check("soak WebDAV 50-client slot cycle", allOk);
            c.checkEq("soak WebDAV total requests", 200L, srv.requestCount());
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
}
