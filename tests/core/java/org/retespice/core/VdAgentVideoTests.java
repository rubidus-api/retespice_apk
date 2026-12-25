/* SPDX-License-Identifier: MIT */
package org.retespice.core;

import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.retespice.core.agent.VdAgent;
import org.retespice.core.proto.SpiceChannel;
import org.retespice.core.proto.SpiceProto;
import org.retespice.core.video.VideoNegotiator;

/**
 * Pure-Java unit & loopback mock tests for P4 vdagent and VideoNegotiator.
 */
final class VdAgentVideoTests {

    private static final Charset UTF8 = Charset.forName("UTF-8");

    private VdAgentVideoTests() {}

    static void runAll(DisplayCodecTests.Checker c) throws Exception {
        testRxReassemblyAndChunking(c);
        testRxCorruptionGuards(c);
        testCapsAndMaxClipboard(c);
        testMonitorsConfigWireOrderAndDex(c);
        testClipboardCodecsAndLineEndings(c);
        testSanitizeFilename(c);
        testFileXferCodecs(c);
        testVideoNegotiator(c);
        VideoPipelineTests.run(c);
        OverlayRegionTests.run(c);
        testMockVdAgentAndVideoLoopback(c);
    }

    private static void testRxReassemblyAndChunking(DisplayCodecTests.Checker c) {
        // 1. Single message in one chunk
        byte[] p1 = new byte[] { 1, 2, 3, 4 };
        byte[] wire1 = VdAgent.packMessage(VdAgent.MONITORS_CONFIG, 42L, p1);
        final List<Integer> types = new ArrayList<Integer>();
        final List<byte[]> payloads = new ArrayList<byte[]>();
        final long[] lastOpaque = new long[1];
        VdAgent.RxStream.MessageHandler h = new VdAgent.RxStream.MessageHandler() {
            @Override public void onMessage(int type, long opaque, byte[] payload) {
                types.add(Integer.valueOf(type));
                lastOpaque[0] = opaque;
                payloads.add(payload);
            }
        };
        VdAgent.RxStream rx = new VdAgent.RxStream();
        int n = rx.feed(wire1, 0, wire1.length, h);
        c.checkEq("vdagent single feed count", 1, n);
        c.checkEq("vdagent single type", VdAgent.MONITORS_CONFIG, types.get(0).intValue());
        c.checkEq("vdagent single opaque", 42L, lastOpaque[0]);
        c.check("vdagent single payload", Arrays.equals(p1, payloads.get(0)));

        // 2. Fragmented 1 byte at a time
        types.clear();
        payloads.clear();
        int total = 0;
        for (int i = 0; i < wire1.length; i++) {
            total += rx.feed(wire1, i, 1, h);
        }
        c.checkEq("vdagent 1B feed count", 1, total);
        c.check("vdagent 1B payload", Arrays.equals(p1, payloads.get(0)));

        // 3. Two messages concatenated in one buffer
        byte[] p2 = new byte[0];
        byte[] wire2 = VdAgent.packMessage(VdAgent.CLIPBOARD_RELEASE, 99L, p2);
        byte[] concat = new byte[wire1.length + wire2.length];
        System.arraycopy(wire1, 0, concat, 0, wire1.length);
        System.arraycopy(wire2, 0, concat, wire1.length, wire2.length);
        types.clear();
        payloads.clear();
        c.checkEq("vdagent concat count", 2, rx.feed(concat, 0, concat.length, h));
        c.checkEq("vdagent concat second type", VdAgent.CLIPBOARD_RELEASE, types.get(1).intValue());
        c.checkEq("vdagent concat empty payload", 0, payloads.get(1).length);

        // 4. Large 6000B payload packed & chunked <= 2048B
        byte[] big = new byte[6000];
        for (int i = 0; i < big.length; i++) big[i] = (byte) (i * 31 + 7);
        List<byte[]> chunks = VdAgent.packAndChunk(VdAgent.FILE_XFER_DATA, 7L, big);
        c.check("vdagent chunk count >= 3", chunks.size() >= 3);
        boolean allBounded = true;
        payloads.clear();
        for (int i = 0; i < chunks.size(); i++) {
            byte[] ch = chunks.get(i);
            if (ch.length > VdAgent.MAX_CHUNK) allBounded = false;
            rx.feed(ch, 0, ch.length, h);
        }
        c.check("vdagent chunks <= MAX_CHUNK", allBounded);
        c.checkEq("vdagent big payload count", 1, payloads.size());
        c.check("vdagent big payload exact", Arrays.equals(big, payloads.get(0)));
    }

    private static void testRxCorruptionGuards(DisplayCodecTests.Checker c) {
        VdAgent.RxStream rx = new VdAgent.RxStream();
        byte[] badProto = new byte[20];
        SpiceProto.putU32LE(badProto, 0, 99);
        boolean threw = false;
        try { rx.feed(badProto, 0, badProto.length, null); }
        catch (IllegalArgumentException ex) { threw = true; }
        c.check("vdagent rejects bad protocol", threw);

        byte[] tooBig = new byte[20];
        SpiceProto.putU32LE(tooBig, 0, VdAgent.PROTOCOL);
        SpiceProto.putU32LE(tooBig, 16, VdAgent.MAX_MSG_BYTES + 1L);
        threw = false;
        try { rx.feed(tooBig, 0, tooBig.length, null); }
        catch (IllegalArgumentException ex) { threw = true; }
        c.check("vdagent rejects oversized msg", threw);

        // Recovery after reset: valid message parses cleanly
        byte[] good = VdAgent.packMessage(VdAgent.MAX_CLIPBOARD, 0L, VdAgent.encodeMaxClipboard(1024));
        c.checkEq("vdagent recovers after reject", 1, rx.feed(good, 0, good.length, null));
    }

    private static void testCapsAndMaxClipboard(DisplayCodecTests.Checker c) {
        int enabled = VdAgent.clientCapsWord(true);
        int disabled = VdAgent.clientCapsWord(false);
        c.check("caps monitors_config", VdAgent.hasCap(new int[] { enabled }, VdAgent.CAP_MONITORS_CONFIG));
        c.check("caps clipboard_selection", VdAgent.hasCap(new int[] { enabled }, VdAgent.CAP_CLIPBOARD_SELECTION));
        c.check("caps file_xfer enabled", !VdAgent.hasCap(new int[] { enabled }, VdAgent.CAP_FILE_XFER_DISABLED));
        c.check("caps file_xfer disabled", VdAgent.hasCap(new int[] { disabled }, VdAgent.CAP_FILE_XFER_DISABLED));

        byte[] enc = VdAgent.encodeAnnounceCaps(true, new int[] { enabled, 0x05 });
        VdAgent.AnnounceCaps ac = VdAgent.parseAnnounceCaps(enc);
        c.check("announce req true", ac.request);
        c.checkEq("announce words", 2, ac.caps.length);
        c.checkEq("announce word0", enabled, ac.caps[0]);
        c.check("announce bit34", VdAgent.hasCap(ac.caps, 34));

        byte[] maxC = VdAgent.encodeMaxClipboard(VdAgent.DEFAULT_MAX_CLIPBOARD);
        c.checkEq("max clipboard bytes", VdAgent.DEFAULT_MAX_CLIPBOARD, SpiceProto.getI32LE(maxC, 0));
    }

    private static void testMonitorsConfigWireOrderAndDex(DisplayCodecTests.Checker c) {
        ViewportMath.BarGuardConfig dexCfg = new ViewportMath.BarGuardConfig(
                true, true, new ViewportMath.Insets(0, 40, 0, 52));
        ViewportMath.SizeI target = ViewportMath.computeAutoResizeTarget(
                1920, 1080, ViewportMath.Insets.ZERO, dexCfg);
        byte[] single = VdAgent.encodeSingleMonitor(target.width, target.height);
        // Critical SPICE wire invariant: height comes BEFORE width!
        c.checkEq("MONITORS_CONFIG num", 1, (int) SpiceProto.getU32LE(single, 0));
        c.checkEq("MONITORS_CONFIG flags", 0, SpiceProto.getI32LE(single, 4));
        c.checkEq("MONITORS_CONFIG wire height@8", 988, (int) SpiceProto.getU32LE(single, 8));
        c.checkEq("MONITORS_CONFIG wire width@12", 1920, (int) SpiceProto.getU32LE(single, 12));
        c.checkEq("MONITORS_CONFIG wire depth@16", 32, (int) SpiceProto.getU32LE(single, 16));

        VdAgent.MonitorConfig[] parsed = VdAgent.parseMonitorsConfig(single);
        c.checkEq("MONITORS_CONFIG parsed count", 1, parsed.length);
        c.checkEq("MONITORS_CONFIG parsed w", 1920, parsed[0].width);
        c.checkEq("MONITORS_CONFIG parsed h", 988, parsed[0].height);

        VdAgent.MonitorConfig[] multi = new VdAgent.MonitorConfig[] {
            new VdAgent.MonitorConfig(1280, 720, 32, 0, 0),
            new VdAgent.MonitorConfig(1920, 1080, 32, 1280, -120)
        };
        VdAgent.MonitorConfig[] mp = VdAgent.parseMonitorsConfig(VdAgent.encodeMonitorsConfig(1, multi));
        c.checkEq("multi count", 2, mp.length);
        c.checkEq("multi[1].x", 1280, mp[1].x);
        c.checkEq("multi[1].y", -120, mp[1].y);
        c.checkEq("multi[1].w", 1920, mp[1].width);
        c.checkEq("multi[1].h", 1080, mp[1].height);
    }

    private static void testClipboardCodecsAndLineEndings(DisplayCodecTests.Checker c) {
        for (int m = 0; m < 2; m++) {
            boolean sel = (m == 1);
            int s = sel ? VdAgent.CLIPBOARD_SELECTION_PRIMARY : VdAgent.CLIPBOARD_SELECTION_CLIPBOARD;
            String tag = sel ? "sel" : "nosel";

            VdAgent.ClipboardGrab grab = VdAgent.parseClipboardGrab(
                    sel, VdAgent.encodeClipboardGrab(sel, s, new int[] { VdAgent.CLIPBOARD_UTF8_TEXT, 9 }));
            c.checkEq("grab " + tag + " sel", s, grab.selection);
            c.check("grab " + tag + " has text", grab.hasType(VdAgent.CLIPBOARD_UTF8_TEXT));

            VdAgent.ClipboardRequest req = VdAgent.parseClipboardRequest(
                    sel, VdAgent.encodeClipboardRequest(sel, s, VdAgent.CLIPBOARD_UTF8_TEXT));
            c.checkEq("req " + tag + " sel", s, req.selection);
            c.checkEq("req " + tag + " type", VdAgent.CLIPBOARD_UTF8_TEXT, req.type);

            int relSel = VdAgent.parseClipboardRelease(sel, VdAgent.encodeClipboardRelease(sel, s));
            c.checkEq("rel " + tag + " sel", s, relSel);

            byte[] txt = "한글 테스트\n줄2\0".getBytes(UTF8);
            VdAgent.ClipboardData cd = VdAgent.parseClipboardData(
                    sel, VdAgent.encodeClipboardData(sel, s, VdAgent.CLIPBOARD_UTF8_TEXT, txt));
            c.checkEq("data " + tag + " sel", s, cd.selection);
            c.checkEq("data " + tag + " decoded", "한글 테스트\n줄2", VdAgent.decodeUtf8Clipboard(cd.data));
        }

        c.checkEq("norm to CRLF", "a\r\nb\r\nc", VdAgent.normalizeLineEndings("a\nb\r\nc\0", true));
        c.checkEq("norm to LF", "a\nb\nc", VdAgent.normalizeLineEndings("a\r\nb\rc\0", false));
    }

    private static void testSanitizeFilename(DisplayCodecTests.Checker c) {
        c.checkEq("sanitize unix path", "passwd", VdAgent.sanitizeFilename("../../etc/passwd"));
        c.checkEq("sanitize win path", "cmd.exe", VdAgent.sanitizeFilename("C:\\Windows\\System32\\cmd.exe"));
        c.checkEq("sanitize bidi rlo", "photogpj.exe", VdAgent.sanitizeFilename("photo\u202Egpj.exe"));
        c.checkEq("sanitize bidi rlm", "report.pdf", VdAgent.sanitizeFilename("\u200Freport.pdf"));
        c.checkEq("sanitize reserved CON", "_CON", VdAgent.sanitizeFilename("CON"));
        c.checkEq("sanitize reserved con.txt", "_con.txt", VdAgent.sanitizeFilename("con.txt"));
        c.checkEq("sanitize reserved COM1.log", "_COM1.log", VdAgent.sanitizeFilename("COM1.log"));
        c.checkEq("sanitize reserved LPT9", "_LPT9", VdAgent.sanitizeFilename("LPT9"));
        c.checkEq("sanitize trailing dots", "note.txt", VdAgent.sanitizeFilename("  note.txt. . "));
        c.checkEq("sanitize dot", "download.bin", VdAgent.sanitizeFilename("."));
        c.checkEq("sanitize dotdot", "download.bin", VdAgent.sanitizeFilename(".."));
        c.checkEq("sanitize empty", "download.bin", VdAgent.sanitizeFilename(""));
        c.checkEq("sanitize korean utf8", "보고서_최종.pdf", VdAgent.sanitizeFilename("보고서_최종.pdf"));
    }

    private static void testFileXferCodecs(DisplayCodecTests.Checker c) {
        byte[] startWire = VdAgent.encodeFileXferStart(7, "../보고서.txt", 12345L);
        VdAgent.FileXferStart fs = VdAgent.parseFileXferStart(startWire);
        c.check("xfer start not null", fs != null);
        c.checkEq("xfer start id", 7, fs.id);
        c.checkEq("xfer start safeName", "보고서.txt", fs.safeName);
        c.checkEq("xfer start size", 12345L, fs.sizeBytes);

        byte[] stWire = VdAgent.encodeFileXferStatus(7, VdAgent.FILE_XFER_STATUS_CAN_SEND_DATA);
        VdAgent.FileXferStatus st = VdAgent.parseFileXferStatus(stWire);
        c.checkEq("xfer status id", 7, st.id);
        c.checkEq("xfer status code", VdAgent.FILE_XFER_STATUS_CAN_SEND_DATA, st.result);

        byte[] content = "hello-retespice".getBytes(UTF8);
        byte[] dataWire = VdAgent.encodeFileXferData(7, content, 0, content.length);
        VdAgent.FileXferData fd = VdAgent.parseFileXferData(dataWire);
        c.checkEq("xfer data id", 7, fd.id);
        c.check("xfer data bytes", Arrays.equals(content, fd.data));
    }

    private static void testVideoNegotiator(DisplayCodecTests.Checker c) {
        int baseCaps = VideoNegotiator.displayCaps(0);
        c.check("caps MULTI_CODEC", (baseCaps & (1 << SpiceProto.DISPLAY_CAP_MULTI_CODEC)) != 0);
        c.check("caps PREF_VIDEO", (baseCaps & (1 << SpiceProto.DISPLAY_CAP_PREF_VIDEO_CODEC_TYPE)) != 0);
        c.check("caps MJPEG", (baseCaps & (1 << SpiceProto.DISPLAY_CAP_CODEC_MJPEG)) != 0);
        c.check("caps no H264", (baseCaps & (1 << SpiceProto.DISPLAY_CAP_CODEC_H264)) == 0);

        int hwMask = VideoNegotiator.bit(SpiceProto.VIDEO_CODEC_H264)
                | VideoNegotiator.bit(SpiceProto.VIDEO_CODEC_VP9);
        int hwCaps = VideoNegotiator.displayCaps(hwMask);
        c.check("caps H264", (hwCaps & (1 << SpiceProto.DISPLAY_CAP_CODEC_H264)) != 0);
        c.check("caps VP9", (hwCaps & (1 << SpiceProto.DISPLAY_CAP_CODEC_VP9)) != 0);
        c.check("caps no VP8", (hwCaps & (1 << SpiceProto.DISPLAY_CAP_CODEC_VP8)) == 0);

        int allMask = hwMask | VideoNegotiator.bit(SpiceProto.VIDEO_CODEC_VP8)
                | VideoNegotiator.bit(SpiceProto.VIDEO_CODEC_H265);
        byte[] prefAll = VideoNegotiator.preferenceOrder(allMask, 0);
        c.check("pref full order", Arrays.equals(new byte[] {
            SpiceProto.VIDEO_CODEC_H264, SpiceProto.VIDEO_CODEC_VP9,
            SpiceProto.VIDEO_CODEC_VP8, SpiceProto.VIDEO_CODEC_H265,
            SpiceProto.VIDEO_CODEC_MJPEG
        }, prefAll));

        byte[] prefDrop = VideoNegotiator.preferenceOrder(allMask, VideoNegotiator.bit(SpiceProto.VIDEO_CODEC_H264));
        c.check("pref dropped H264", Arrays.equals(new byte[] {
            SpiceProto.VIDEO_CODEC_VP9, SpiceProto.VIDEO_CODEC_VP8,
            SpiceProto.VIDEO_CODEC_H265, SpiceProto.VIDEO_CODEC_MJPEG
        }, prefDrop));

        byte[] prefKeepMjpeg = VideoNegotiator.preferenceOrder(0, VideoNegotiator.bit(SpiceProto.VIDEO_CODEC_MJPEG));
        c.check("MJPEG never dropped", Arrays.equals(new byte[] { SpiceProto.VIDEO_CODEC_MJPEG }, prefKeepMjpeg));

        c.checkEq("verdict GST", VideoNegotiator.Verdict.SERVER_GST,
                VideoNegotiator.judgeStream(SpiceProto.VIDEO_CODEC_H264, SpiceProto.VIDEO_CODEC_H264));
        c.checkEq("verdict SERVER_MJPEG", VideoNegotiator.Verdict.SERVER_MJPEG,
                VideoNegotiator.judgeStream(SpiceProto.VIDEO_CODEC_MJPEG, SpiceProto.VIDEO_CODEC_H264));
        c.checkEq("verdict MJPEG_ONLY", VideoNegotiator.Verdict.MJPEG_ONLY,
                VideoNegotiator.judgeStream(SpiceProto.VIDEO_CODEC_MJPEG, SpiceProto.VIDEO_CODEC_MJPEG));

        c.check("drop 2 errors false", !VideoNegotiator.shouldDrop(SpiceProto.VIDEO_CODEC_H264, 2, 0, 3));
        c.check("drop 3 errors true", VideoNegotiator.shouldDrop(SpiceProto.VIDEO_CODEC_H264, 3, 0, 3));
        c.check("drop with frames false", !VideoNegotiator.shouldDrop(SpiceProto.VIDEO_CODEC_H264, 10, 1, 3));
        c.check("drop MJPEG false", !VideoNegotiator.shouldDrop(SpiceProto.VIDEO_CODEC_MJPEG, 100, 0, 3));
        c.checkEq("codecName H264", "H264", VideoNegotiator.codecName(SpiceProto.VIDEO_CODEC_H264));
    }

    private static void testMockVdAgentAndVideoLoopback(DisplayCodecTests.Checker c) throws Exception {
        MockSpiceServer srv = new MockSpiceServer();
        try {
            srv.expectedPassword = "pw";
            srv.enableDisplayChannel = true;
            srv.expectPrefVideoCodecs = true;
            srv.enableVdAgent = true;
            srv.startSession();

            final byte[] filePayload = "mock-upload-123".getBytes(UTF8);
            final SpiceChannel main = new SpiceChannel(
                    SpiceChannel.openTcp("127.0.0.1", srv.port(), 5000),
                    SpiceProto.defaultMaxMsgBytes(SpiceProto.CH_MAIN));
            try {
                SpiceChannel.HandshakeOptions mo = new SpiceChannel.HandshakeOptions();
                mo.channelType = SpiceProto.CH_MAIN;
                mo.channelCaps = (1 << SpiceProto.MAIN_CAP_AGENT_CONNECTED_TOKENS);
                mo.passwordChars = "pw".toCharArray();
                mo.useTls = false;
                main.handshake(mo);

                final SpiceChannel.MainInit[] initH = new SpiceChannel.MainInit[1];
                final boolean[] gotConnTok = new boolean[1];
                final boolean[] gotUploadOk = new boolean[1];
                final VdAgent.RxStream rx = new VdAgent.RxStream();

                SpiceChannel.MsgHeader hdr = new SpiceChannel.MsgHeader();
                for (int i = 0; i < 12 && !gotUploadOk[0]; i++) {
                    byte[] body = main.readMsg(hdr);
                    main.dispatchMsg(hdr, body, new SpiceChannel.SubMsgHandler() {
                        @Override public void onSubMsg(int type, byte[] subBody) throws java.io.IOException {
                            if (type == SpiceProto.MSG_MAIN_INIT) {
                                initH[0] = SpiceChannel.parseMainInit(subBody);
                                main.sendAttachChannels();
                            } else if (type == SpiceProto.MSG_MAIN_AGENT_CONNECTED_TOKENS) {
                                gotConnTok[0] = true;
                                main.sendAgentStart(VdAgent.DEFAULT_RX_TOKENS);
                                main.sendAgentData(VdAgent.packMessage(
                                        VdAgent.ANNOUNCE_CAPABILITIES, 0L,
                                        VdAgent.encodeAnnounceCaps(false, new int[] { VdAgent.clientCapsWord(true) })));
                                main.sendAgentData(VdAgent.packMessage(
                                        VdAgent.MONITORS_CONFIG, 0L,
                                        VdAgent.encodeSingleMonitor(1920, 988)));
                                main.sendAgentData(VdAgent.packMessage(
                                        VdAgent.CLIPBOARD_GRAB, 0L,
                                        VdAgent.encodeClipboardGrab(true,
                                                VdAgent.CLIPBOARD_SELECTION_CLIPBOARD,
                                                new int[] { VdAgent.CLIPBOARD_UTF8_TEXT })));
                                main.sendAgentData(VdAgent.packMessage(
                                        VdAgent.FILE_XFER_START, 0L,
                                        VdAgent.encodeFileXferStart(1, "note.txt", filePayload.length)));
                            } else if (type == SpiceProto.MSG_MAIN_AGENT_DATA) {
                                rx.feed(subBody, 0, subBody.length, new VdAgent.RxStream.MessageHandler() {
                                    @Override public void onMessage(int at, long op, byte[] pl) {
                                        try {
                                            if (at == VdAgent.CLIPBOARD_REQUEST) {
                                                byte[] data = "클립보드-OK".getBytes(UTF8);
                                                main.sendAgentData(VdAgent.packMessage(
                                                        VdAgent.CLIPBOARD, 0L,
                                                        VdAgent.encodeClipboardData(true,
                                                                VdAgent.CLIPBOARD_SELECTION_CLIPBOARD,
                                                                VdAgent.CLIPBOARD_UTF8_TEXT, data)));
                                            } else if (at == VdAgent.FILE_XFER_STATUS) {
                                                VdAgent.FileXferStatus fs = VdAgent.parseFileXferStatus(pl);
                                                if (fs.result == VdAgent.FILE_XFER_STATUS_CAN_SEND_DATA) {
                                                    main.sendAgentData(VdAgent.packMessage(
                                                            VdAgent.FILE_XFER_DATA, 0L,
                                                            VdAgent.encodeFileXferData(1, filePayload, 0, filePayload.length)));
                                                } else if (fs.result == VdAgent.FILE_XFER_STATUS_SUCCESS) {
                                                    gotUploadOk[0] = true;
                                                }
                                            }
                                        } catch (java.io.IOException ex) {
                                            throw new RuntimeException(ex);
                                        }
                                    }
                                });
                            }
                        }
                    });
                }
                c.check("loopback agent connected tokens", gotConnTok[0]);
                c.check("loopback upload success", gotUploadOk[0]);
            } finally {
                main.close();
            }

            // Second connection: Display channel holds PREFERRED_VIDEO_CODEC_TYPE back until SURFACE_CREATE
            int hwMask = VideoNegotiator.bit(SpiceProto.VIDEO_CODEC_H264);
            SpiceChannel disp = new SpiceChannel(
                    SpiceChannel.openTcp("127.0.0.1", srv.port(), 5000),
                    SpiceProto.defaultMaxMsgBytes(SpiceProto.CH_DISPLAY));
            try {
                SpiceChannel.HandshakeOptions dopt = new SpiceChannel.HandshakeOptions();
                dopt.connectionId = 4242;
                dopt.channelType = SpiceProto.CH_DISPLAY;
                dopt.channelCaps = VideoNegotiator.displayCaps(hwMask);
                dopt.passwordChars = "pw".toCharArray();
                dopt.useTls = false;
                disp.handshake(dopt);
                disp.sendPreferredVideoCodecs(VideoNegotiator.preferenceOrder(hwMask, 0));
                disp.sendDisplayInit(1, 1024 * 1024, 1, 1024 * 1024);
                SpiceChannel.MsgHeader dh = new SpiceChannel.MsgHeader();
                for (int k = 0; k < 8; k++) {
                    disp.readMsg(dh);
                    if (dh.type == SpiceProto.MSG_DISPLAY_MARK) break;
                }
            } finally {
                disp.close();
            }

            srv.join(4000);
            if (srv.serverFailure != null) {
                System.err.println("mock serverFailure: " + srv.serverFailure);
            }
            c.check("mock srv no failure", srv.serverFailure == null);
            c.check("mock srv got AGENT_START", srv.gotAgentStart);
            c.check("mock srv got agent caps", srv.gotAgentCaps);
            c.checkEq("mock srv resize W", 1920, srv.lastAgentResizeW);
            c.checkEq("mock srv resize H", 988, srv.lastAgentResizeH);
            c.checkEq("mock srv clipboard text", "클립보드-OK", srv.lastAgentClipboardText);
            c.check("mock srv uploaded file", Arrays.equals(filePayload, srv.lastAgentUploadedFile));
            c.check("mock srv got DISPLAY_INIT", srv.gotDisplayInit);
            c.check("mock srv pref codecs", Arrays.equals(
                    new byte[] { SpiceProto.VIDEO_CODEC_H264, SpiceProto.VIDEO_CODEC_MJPEG },
                    srv.lastPrefVideoCodecs));
        } finally {
            srv.close();
        }
    }
}
