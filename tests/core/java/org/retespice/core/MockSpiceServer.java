/* SPDX-License-Identifier: MIT */
package org.retespice.core;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.Charset;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.interfaces.RSAPrivateKey;
import java.util.Arrays;

import org.retespice.core.agent.VdAgent;
import org.retespice.core.proto.SpiceProto;
import org.retespice.core.webdav.WebDavServer;

/**
 * In-process loopback SPICE v2.2 mock server for deterministic JVM protocol testing.
 * Supports AUTH_SPICE (real 1024-bit RSA-OAEP-SHA1 decryption), AUTH_SASL PLAIN,
 * SET_ACK/ACK_SYNC/ACK, PING/PONG, MAIN_INIT, MAIN_CHANNELS_LIST, and MSG_LIST.
 */
final class MockSpiceServer implements AutoCloseable {

    private static final Charset UTF8 = Charset.forName("UTF-8");

    final ServerSocket server;
    final KeyPair keyPair;
    final byte[] spki162;
    String expectedPassword = "";
    String expectedSaslUser = "";
    boolean offerSasl = false;
    boolean sendMiniHeader = true;
    boolean testCommonMsgs = false;
    boolean enableDisplayChannel = false;
    boolean enableInputsAndCursor = false;
    boolean enableVdAgent = false;
    boolean expectPrefVideoCodecs = false;
    boolean enableAudioAndWebDav = false;

    volatile boolean gotAckSync;
    volatile boolean gotAck;
    volatile boolean gotPongExact;
    volatile boolean gotDisplayInit;
    volatile byte[] lastPrefVideoCodecs;
    volatile boolean gotAgentStart;
    volatile boolean gotAgentCaps;
    volatile int lastAgentResizeW;
    volatile int lastAgentResizeH;
    volatile String lastAgentClipboardText;
    volatile byte[] lastAgentUploadedFile;
    volatile boolean gotRecordMode;
    volatile boolean gotRecordStartMark;
    volatile boolean gotRecordData;
    volatile boolean gotWebDavPortOpened;
    volatile String lastWebDavResponse;
    volatile int lastKeyDown;
    volatile int lastKeyUp;
    volatile boolean gotMousePos;
    volatile boolean gotMousePress;
    volatile boolean gotMouseRelease;
    volatile String lastAuthError;
    volatile Throwable serverFailure;

    private Thread thread;

    MockSpiceServer() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(1024);
        this.keyPair = kpg.generateKeyPair();
        byte[] enc = keyPair.getPublic().getEncoded();
        if (enc.length != SpiceProto.TICKET_PUBKEY_BYTES) {
            throw new IllegalStateException("expected 162-byte RSA-1024 SPKI, got " + enc.length);
        }
        this.spki162 = enc;
        this.server = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"));
    }

    int port() {
        return server.getLocalPort();
    }

    void startOnce() {
        thread = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    Socket s = server.accept();
                    try {
                        handleClient(s);
                    } finally {
                        s.close();
                    }
                } catch (Throwable t) {
                    serverFailure = t;
                }
            }
        });
        thread.start();
    }

    void startSession() {
        thread = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    for (int i = 0; i < 2; i++) {
                        Socket s = server.accept();
                        try {
                            handleClient(s);
                        } finally {
                            s.close();
                        }
                    }
                } catch (Throwable t) {
                    serverFailure = t;
                }
            }
        });
        thread.start();
    }

    void startFourChannelSession() {
        startNChannels(4);
    }

    void startAudioWebDavSession() {
        startNChannels(3);
    }

    void startAcceptSequential(final int count) {
        thread = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    for (int i = 0; i < count; i++) {
                        Socket s = server.accept();
                        try {
                            handleClient(s);
                        } finally {
                            s.close();
                        }
                    }
                } catch (Throwable t) {
                    serverFailure = t;
                }
            }
        });
        thread.start();
    }

    private void startNChannels(final int count) {
        thread = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    Thread[] workers = new Thread[count];
                    for (int i = 0; i < count; i++) {
                        final Socket s = server.accept();
                        workers[i] = new Thread(new Runnable() {
                            @Override public void run() {
                                try { handleClient(s); }
                                catch (Throwable t) { serverFailure = t; }
                                finally { try { s.close(); } catch (IOException ignored) {} }
                            }
                        });
                        workers[i].setDaemon(true);
                        workers[i].start();
                    }
                    for (int i = 0; i < count; i++) {
                        workers[i].join(4000);
                    }
                } catch (Throwable t) {
                    serverFailure = t;
                }
            }
        });
        thread.start();
    }

    void join(long ms) throws InterruptedException {
        if (thread != null) thread.join(ms);
    }

    private void handleClient(Socket s) throws Exception {
        InputStream in = s.getInputStream();
        OutputStream out = s.getOutputStream();

        byte[] linkHdr = readExact(in, 16);
        int magic = SpiceProto.getI32LE(linkHdr, 0);
        if (magic != SpiceProto.MAGIC) throw new IOException("bad magic");
        int bodySize = (int) SpiceProto.getU32LE(linkHdr, 12);
        byte[] linkBody = readExact(in, bodySize);
        int chType = linkBody[4] & 0xFF;

        long srvCommonCaps = (1L << SpiceProto.COMMON_CAP_AUTH_SELECTION)
                | (offerSasl ? (1L << SpiceProto.COMMON_CAP_AUTH_SASL) : (1L << SpiceProto.COMMON_CAP_AUTH_SPICE))
                | (sendMiniHeader ? (1L << SpiceProto.COMMON_CAP_MINI_HEADER) : 0L);

        byte[] reply = new byte[16 + 178 + 4];
        SpiceProto.putU32LE(reply, 0, SpiceProto.MAGIC);
        SpiceProto.putU32LE(reply, 4, SpiceProto.VERSION_MAJOR);
        SpiceProto.putU32LE(reply, 8, SpiceProto.VERSION_MINOR);
        SpiceProto.putU32LE(reply, 12, 178 + 4);
        SpiceProto.putU32LE(reply, 16, SpiceProto.LINK_ERR_OK);
        System.arraycopy(spki162, 0, reply, 20, 162);
        SpiceProto.putU32LE(reply, 182, 1); /* num_common_caps */
        SpiceProto.putU32LE(reply, 186, 0); /* num_channel_caps */
        SpiceProto.putU32LE(reply, 190, 178); /* caps_offset */
        SpiceProto.putU32LE(reply, 194, srvCommonCaps);
        out.write(reply);
        out.flush();

        int mech = SpiceProto.getI32LE(readExact(in, 4), 0);
        if (mech == SpiceProto.COMMON_CAP_AUTH_SPICE) {
            byte[] cipher = readExact(in, 128);
            byte[] plain = oaepDecrypt(keyPair, cipher);
            String got = new String(plain, 0, plain.length - 1, UTF8);
            int res = (plain[plain.length - 1] == 0 && expectedPassword.equals(got))
                    ? SpiceProto.LINK_ERR_OK
                    : SpiceProto.LINK_ERR_PERMISSION_DENIED;
            writeU32(out, res);
            if (res != SpiceProto.LINK_ERR_OK) return;
        } else if (mech == SpiceProto.COMMON_CAP_AUTH_SASL) {
            byte[] ml = "PLAIN".getBytes(UTF8);
            writeU32(out, ml.length);
            out.write(ml);
            out.flush();
            int mlen = (int) SpiceProto.getU32LE(readExact(in, 4), 0);
            String chosen = new String(readExact(in, mlen), UTF8);
            int clen = (int) SpiceProto.getU32LE(readExact(in, 4), 0);
            byte[] tok = readExact(in, clen);
            byte[] expected = ("\0" + expectedSaslUser + "\0" + expectedPassword + "\0").getBytes(UTF8);
            boolean ok = "PLAIN".equals(chosen) && Arrays.equals(expected, tok);
            writeU32(out, 0);
            out.write(1); /* complete = 1 */
            writeU32(out, ok ? SpiceProto.LINK_ERR_OK : SpiceProto.LINK_ERR_PERMISSION_DENIED);
            if (!ok) return;
        } else {
            throw new IOException("unexpected mech " + mech);
        }

        if (chType == SpiceProto.CH_DISPLAY && enableDisplayChannel) {
            handleDisplayClient(in, out);
            return;
        }
        if (chType == SpiceProto.CH_INPUTS && enableInputsAndCursor) {
            handleInputsClient(in, out);
            return;
        }
        if (chType == SpiceProto.CH_CURSOR && enableInputsAndCursor) {
            handleCursorClient(in, out);
            return;
        }
        if (chType == SpiceProto.CH_PLAYBACK && enableAudioAndWebDav) {
            handlePlaybackClient(out);
            return;
        }
        if (chType == SpiceProto.CH_RECORD && enableAudioAndWebDav) {
            handleRecordClient(in, out);
            return;
        }
        if (chType == SpiceProto.CH_WEBDAV && enableAudioAndWebDav) {
            handleWebDavClient(in, out);
            return;
        }

        if (testCommonMsgs) {
            byte[] setAck = new byte[8];
            SpiceProto.putU32LE(setAck, 0, 77); /* generation */
            SpiceProto.putU32LE(setAck, 4, 2);  /* window */
            writeMsg(out, sendMiniHeader, SpiceProto.MSG_SET_ACK, setAck);
            int[] ackSync = readMsg(in, sendMiniHeader);
            gotAckSync = (ackSync[0] == SpiceProto.MSGC_ACK_SYNC);

            byte[] ping = new byte[12];
            for (int i = 0; i < 12; i++) ping[i] = (byte) (i + 10);
            writeMsg(out, sendMiniHeader, SpiceProto.MSG_PING, ping);
            byte[] pongBody = readMsgBody(in, sendMiniHeader, SpiceProto.MSGC_PONG);
            gotPongExact = Arrays.equals(ping, pongBody);
        }

        byte[] init = new byte[32];
        SpiceProto.putU32LE(init, 0, 4242); /* session_id */
        SpiceProto.putU32LE(init, 4, 1);    /* display hint */
        SpiceProto.putU32LE(init, 8, SpiceProto.MOUSE_MODE_SERVER | SpiceProto.MOUSE_MODE_CLIENT);
        SpiceProto.putU32LE(init, 12, SpiceProto.MOUSE_MODE_CLIENT);
        SpiceProto.putU32LE(init, 16, 1);    /* agent connected */
        SpiceProto.putU32LE(init, 20, 4);    /* agent tokens */
        writeMsg(out, sendMiniHeader, SpiceProto.MSG_MAIN_INIT, init);

        if (testCommonMsgs) {
            int[] ack = readMsg(in, sendMiniHeader); /* window=2 reached after PING + MAIN_INIT */
            gotAck = (ack[0] == SpiceProto.MSGC_ACK);
        }

        /* Wait for MSGC_MAIN_ATTACH_CHANNELS */
        int[] req = readMsg(in, sendMiniHeader);
        if (req[0] != SpiceProto.MSGC_MAIN_ATTACH_CHANNELS) {
            throw new IOException("expected ATTACH_CHANNELS, got " + req[0]);
        }

        /* Pack MAIN_CHANNELS_LIST inside a MSG_LIST to verify unwrap end-to-end */
        byte[] chList = new byte[4 + 6];
        SpiceProto.putU32LE(chList, 0, 3);
        chList[4] = SpiceProto.CH_MAIN;    chList[5] = 0;
        chList[6] = SpiceProto.CH_DISPLAY; chList[7] = 0;
        chList[8] = SpiceProto.CH_INPUTS;  chList[9] = 0;
        byte[] listMsg = packMsgList(SpiceProto.MSG_MAIN_CHANNELS_LIST, chList);
        writeMsg(out, sendMiniHeader, SpiceProto.MSG_LIST, listMsg);

        if (enableVdAgent) {
            handleVdAgentMain(in, out);
        }
    }

    private void handleVdAgentMain(InputStream in, OutputStream out) throws Exception {
        byte[] tok = new byte[4];
        SpiceProto.putU32LE(tok, 0, 10);
        writeMsg(out, sendMiniHeader, SpiceProto.MSG_MAIN_AGENT_CONNECTED_TOKENS, tok);

        byte[] startBody = readMsgBody(in, sendMiniHeader, SpiceProto.MSGC_MAIN_AGENT_START);
        gotAgentStart = (startBody.length == 4 && SpiceProto.getU32LE(startBody, 0) >= 1L);

        final VdAgent.RxStream rx = new VdAgent.RxStream();
        final boolean[] done = new boolean[1];
        final OutputStream fOut = out;
        final boolean fMini = sendMiniHeader;

        // Send guest ANNOUNCE_CAPABILITIES (with CLIPBOARD_SELECTION & LF)
        int gCaps = (1 << VdAgent.CAP_CLIPBOARD_SELECTION) | (1 << VdAgent.CAP_GUEST_LINEEND_LF);
        byte[] gCapsMsg = VdAgent.packMessage(
                VdAgent.ANNOUNCE_CAPABILITIES, 0L,
                VdAgent.encodeAnnounceCaps(true, new int[] { gCaps }));
        writeMsg(fOut, fMini, SpiceProto.MSG_MAIN_AGENT_DATA, gCapsMsg);

        final VdAgent.RxStream.MessageHandler handler = new VdAgent.RxStream.MessageHandler() {
            @Override
            public void onMessage(int type, long opaque, byte[] payload) {
                try {
                    if (type == VdAgent.ANNOUNCE_CAPABILITIES) {
                        gotAgentCaps = true;
                    } else if (type == VdAgent.MONITORS_CONFIG) {
                        VdAgent.MonitorConfig[] mcs = VdAgent.parseMonitorsConfig(payload);
                        if (mcs.length > 0) {
                            lastAgentResizeW = mcs[0].width;
                            lastAgentResizeH = mcs[0].height;
                        }
                    } else if (type == VdAgent.CLIPBOARD_GRAB) {
                        byte[] req = VdAgent.packMessage(
                                VdAgent.CLIPBOARD_REQUEST, 0L,
                                VdAgent.encodeClipboardRequest(true,
                                        VdAgent.CLIPBOARD_SELECTION_CLIPBOARD,
                                        VdAgent.CLIPBOARD_UTF8_TEXT));
                        writeMsg(fOut, fMini, SpiceProto.MSG_MAIN_AGENT_DATA, req);
                    } else if (type == VdAgent.CLIPBOARD) {
                        VdAgent.ClipboardData cd = VdAgent.parseClipboardData(true, payload);
                        lastAgentClipboardText = VdAgent.decodeUtf8Clipboard(cd.data);
                    } else if (type == VdAgent.FILE_XFER_START) {
                        VdAgent.FileXferStart fs = VdAgent.parseFileXferStart(payload);
                        byte[] can = VdAgent.packMessage(
                                VdAgent.FILE_XFER_STATUS, 0L,
                                VdAgent.encodeFileXferStatus(fs.id, VdAgent.FILE_XFER_STATUS_CAN_SEND_DATA));
                        writeMsg(fOut, fMini, SpiceProto.MSG_MAIN_AGENT_DATA, can);
                    } else if (type == VdAgent.FILE_XFER_DATA) {
                        VdAgent.FileXferData fd = VdAgent.parseFileXferData(payload);
                        lastAgentUploadedFile = fd.data;
                        byte[] ok = VdAgent.packMessage(
                                VdAgent.FILE_XFER_STATUS, 0L,
                                VdAgent.encodeFileXferStatus(fd.id, VdAgent.FILE_XFER_STATUS_SUCCESS));
                        writeMsg(fOut, fMini, SpiceProto.MSG_MAIN_AGENT_DATA, ok);
                        done[0] = true;
                    }
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            }
        };

        for (int i = 0; i < 20 && !done[0]; i++) {
            byte[] hdr = readExact(in, sendMiniHeader ? 6 : 18);
            int type = sendMiniHeader ? SpiceProto.getU16LE(hdr, 0) : SpiceProto.getU16LE(hdr, 8);
            int size = (int) (sendMiniHeader ? SpiceProto.getU32LE(hdr, 2) : SpiceProto.getU32LE(hdr, 10));
            byte[] body = size > 0 ? readExact(in, size) : new byte[0];
            if (type == SpiceProto.MSGC_MAIN_AGENT_DATA) {
                rx.feed(body, 0, body.length, handler);
            }
        }
    }

    private void handleDisplayClient(InputStream in, OutputStream out) throws Exception {
        int[] initMsg = readMsg(in, sendMiniHeader);
        gotDisplayInit = (initMsg[0] == SpiceProto.MSGC_DISPLAY_INIT);
        if (expectPrefVideoCodecs) {
            // spice-server can crash on a codec preference that comes before it has set up the
            // display. A message common to all channels does not mean that it has.
            byte[] ack = new byte[8];
            SpiceProto.putU32LE(ack, 0, 1);
            SpiceProto.putU32LE(ack, 4, 1000);
            writeMsg(out, sendMiniHeader, SpiceProto.MSG_SET_ACK, ack);
            for (int i = 0; i < 20; i++) {
                Thread.sleep(10L);
                if (in.available() > 0) throw new IOException("client message before the display was set up");
            }
        }

        // SURFACE_CREATE primary 16x12
        byte[] sc = new byte[20];
        SpiceProto.putU32LE(sc, 4, 16);
        SpiceProto.putU32LE(sc, 8, 12);
        SpiceProto.putU32LE(sc, 12, SpiceProto.SURFACE_FMT_32_xRGB);
        SpiceProto.putU32LE(sc, 16, SpiceProto.SURFACE_FLAG_PRIMARY);
        writeMsg(out, sendMiniHeader, SpiceProto.MSG_DISPLAY_SURFACE_CREATE, sc);
        if (expectPrefVideoCodecs) {
            byte[] pref = readMsgBody(in, sendMiniHeader, SpiceProto.MSGC_DISPLAY_PREFERRED_VIDEO_CODEC_TYPE);
            if (pref.length >= 1) {
                int cnt = pref[0] & 0xFF;
                lastPrefVideoCodecs = Arrays.copyOfRange(pref, 1, Math.min(pref.length, 1 + cnt));
            }
        }

        // DRAW_FILL 0x00123456 across 16x12
        byte[] fill = new byte[41];
        SpiceProto.putI32LE(fill, 4, 0);
        SpiceProto.putI32LE(fill, 8, 0);
        SpiceProto.putI32LE(fill, 12, 12);
        SpiceProto.putI32LE(fill, 16, 16);
        fill[20] = SpiceProto.CLIP_NONE;
        fill[21] = SpiceProto.BRUSH_SOLID;
        SpiceProto.putU32LE(fill, 22, 0x00123456);
        SpiceProto.putU16LE(fill, 26, SpiceProto.ROPD_OP_PUT);
        writeMsg(out, sendMiniHeader, SpiceProto.MSG_DISPLAY_DRAW_FILL, fill);

        // DRAW_COPY 2x1 LZ_RGB at (2,2)-(4,3)
        byte[] dc = new byte[57 + 18 + 4 + 28 + 7];
        SpiceProto.putI32LE(dc, 4, 2);
        SpiceProto.putI32LE(dc, 8, 2);
        SpiceProto.putI32LE(dc, 12, 3);
        SpiceProto.putI32LE(dc, 16, 4);
        dc[20] = SpiceProto.CLIP_NONE;
        SpiceProto.putU32LE(dc, 21, 57);
        SpiceProto.putI32LE(dc, 25, 0);
        SpiceProto.putI32LE(dc, 29, 0);
        SpiceProto.putI32LE(dc, 33, 1);
        SpiceProto.putI32LE(dc, 37, 2);
        SpiceProto.putU16LE(dc, 41, SpiceProto.ROPD_OP_PUT);
        SpiceProto.putU64LE(dc, 57, 7L);
        dc[65] = SpiceProto.IMAGE_TYPE_LZ_RGB;
        SpiceProto.putU32LE(dc, 67, 2);
        SpiceProto.putU32LE(dc, 71, 1);
        SpiceProto.putU32LE(dc, 75, 35); // blob size
        SpiceProto.putU32LE(dc, 79, 0x4C5A2020);
        dc[83] = 0; dc[84] = 1; dc[85] = 0; dc[86] = 1; // ver 1.1 BE
        dc[90] = 8; // RGB32 BE
        dc[94] = 2; // w=2 BE
        dc[98] = 1; // h=1 BE
        dc[102] = 8; // stride=8 BE
        dc[106] = 1; // top_down=1 BE
        dc[107] = 1; // 2 literal px
        dc[108] = (byte) 0xAA; dc[109] = (byte) 0xBB; dc[110] = (byte) 0xCC;
        dc[111] = (byte) 0x11; dc[112] = (byte) 0x22; dc[113] = (byte) 0x33;
        writeMsg(out, sendMiniHeader, SpiceProto.MSG_DISPLAY_DRAW_COPY, dc);

        writeMsg(out, sendMiniHeader, SpiceProto.MSG_DISPLAY_MARK, new byte[0]);
    }

    private void handleInputsClient(InputStream in, OutputStream out) throws Exception {
        byte[] init = new byte[4];
        SpiceProto.putU32LE(init, 0, SpiceProto.MOD_NUM_LOCK);
        writeMsg(out, sendMiniHeader, SpiceProto.MSG_INPUTS_INIT, init);

        for (int i = 0; i < 5; i++) {
            byte[] hdr = readExact(in, sendMiniHeader ? 6 : 18);
            int type = sendMiniHeader ? SpiceProto.getU16LE(hdr, 0) : SpiceProto.getU16LE(hdr, 8);
            int size = (int) (sendMiniHeader ? SpiceProto.getU32LE(hdr, 2) : SpiceProto.getU32LE(hdr, 10));
            byte[] body = size > 0 ? readExact(in, size) : new byte[0];
            if (type == SpiceProto.MSGC_INPUTS_KEY_DOWN && body.length >= 4) {
                lastKeyDown = SpiceProto.getI32LE(body, 0);
            } else if (type == SpiceProto.MSGC_INPUTS_KEY_UP && body.length >= 4) {
                lastKeyUp = SpiceProto.getI32LE(body, 0);
            } else if (type == SpiceProto.MSGC_INPUTS_MOUSE_POSITION) {
                gotMousePos = true;
            } else if (type == SpiceProto.MSGC_INPUTS_MOUSE_PRESS) {
                gotMousePress = true;
            } else if (type == SpiceProto.MSGC_INPUTS_MOUSE_RELEASE) {
                gotMouseRelease = true;
            }
        }
    }

    private void handleCursorClient(InputStream in, OutputStream out) throws Exception {
        byte[] init = new byte[9 + 19 + 16];
        SpiceProto.putU16LE(init, 0, 5);
        SpiceProto.putU16LE(init, 2, 6);
        init[8] = 1; // visible
        SpiceProto.putU16LE(init, 9, SpiceProto.CURSOR_FLAG_CACHE_ME);
        SpiceProto.putU64LE(init, 11, 99L);
        init[19] = SpiceProto.CURSOR_TYPE_ALPHA;
        SpiceProto.putU16LE(init, 20, 2);
        SpiceProto.putU16LE(init, 22, 2);
        SpiceProto.putI32LE(init, 28, 0xFFFFFFFF);
        writeMsg(out, sendMiniHeader, SpiceProto.MSG_CURSOR_INIT, init);
    }

    private void handlePlaybackClient(OutputStream out) throws Exception {
        byte[] mode = new byte[6];
        SpiceProto.putU16LE(mode, 4, SpiceProto.AUDIO_DATA_MODE_RAW);
        writeMsg(out, sendMiniHeader, SpiceProto.MSG_PLAYBACK_MODE, mode);

        byte[] start = new byte[10];
        SpiceProto.putU32LE(start, 0, 2);
        SpiceProto.putU16LE(start, 4, SpiceProto.AUDIO_FMT_S16);
        SpiceProto.putU32LE(start, 6, 48000);
        writeMsg(out, sendMiniHeader, SpiceProto.MSG_PLAYBACK_START, start);

        byte[] vol = new byte[5];
        vol[0] = 2;
        SpiceProto.putU16LE(vol, 1, 32768);
        SpiceProto.putU16LE(vol, 3, 32768);
        writeMsg(out, sendMiniHeader, SpiceProto.MSG_PLAYBACK_VOLUME, vol);

        byte[] data = new byte[4 + 16];
        SpiceProto.putU32LE(data, 0, 123);
        writeMsg(out, sendMiniHeader, SpiceProto.MSG_PLAYBACK_DATA, data);

        writeMsg(out, sendMiniHeader, SpiceProto.MSG_PLAYBACK_STOP, new byte[0]);
    }

    private void handleRecordClient(InputStream in, OutputStream out) throws Exception {
        byte[] start = new byte[10];
        SpiceProto.putU32LE(start, 0, 1);
        SpiceProto.putU16LE(start, 4, SpiceProto.AUDIO_FMT_S16);
        SpiceProto.putU32LE(start, 6, 16000);
        writeMsg(out, sendMiniHeader, SpiceProto.MSG_RECORD_START, start);

        for (int i = 0; i < 3; i++) {
            byte[] hdr = readExact(in, sendMiniHeader ? 6 : 18);
            int type = sendMiniHeader ? SpiceProto.getU16LE(hdr, 0) : SpiceProto.getU16LE(hdr, 8);
            int size = (int) (sendMiniHeader ? SpiceProto.getU32LE(hdr, 2) : SpiceProto.getU32LE(hdr, 10));
            if (size > 0) readExact(in, size);
            if (type == SpiceProto.MSGC_RECORD_MODE) gotRecordMode = true;
            else if (type == SpiceProto.MSGC_RECORD_START_MARK) gotRecordStartMark = true;
            else if (type == SpiceProto.MSGC_RECORD_DATA) gotRecordData = true;
        }
    }

    private void handleWebDavClient(InputStream in, OutputStream out) throws Exception {
        byte[] name = (WebDavServer.PORT_NAME + "\0").getBytes(UTF8);
        byte[] pi = new byte[9 + name.length];
        SpiceProto.putU32LE(pi, 0, name.length);
        SpiceProto.putU32LE(pi, 4, 9);
        pi[8] = 1;
        System.arraycopy(name, 0, pi, 9, name.length);
        writeMsg(out, sendMiniHeader, SpiceProto.MSG_PORT_INIT, pi);

        byte[] ev = readMsgBody(in, sendMiniHeader, SpiceProto.MSGC_PORT_EVENT);
        gotWebDavPortOpened = (ev.length >= 1 && (ev[0] & 0xFF) == SpiceProto.PORT_EVENT_OPENED);

        byte[] req = "OPTIONS / HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(UTF8);
        byte[] mux = WebDavServer.encodeMuxFrame(77L, req, 0, req.length);
        writeMsg(out, sendMiniHeader, SpiceProto.MSG_SPICEVMC_DATA, mux);

        final StringBuilder resp = new StringBuilder();
        final boolean[] eof = new boolean[1];
        WebDavServer.MuxDemux demux = new WebDavServer.MuxDemux();
        for (int i = 0; i < 8 && !eof[0]; i++) {
            byte[] vmc = readMsgBody(in, sendMiniHeader, SpiceProto.MSGC_SPICEVMC_DATA);
            demux.feed(vmc, 0, vmc.length, new WebDavServer.FrameCallback() {
                @Override public void onFrame(long cid, byte[] pl, int len) {
                    if (len == 0) eof[0] = true;
                    else resp.append(new String(pl, 0, len, UTF8));
                }
            });
        }
        lastWebDavResponse = resp.toString();
    }

    static byte[] packMsgList(int subType, byte[] subBody) {
        byte[] out = new byte[2 + 4 + 6 + subBody.length];
        SpiceProto.putU16LE(out, 0, 1);
        SpiceProto.putU32LE(out, 2, 6);
        SpiceProto.putU16LE(out, 6, subType);
        SpiceProto.putU32LE(out, 8, subBody.length);
        System.arraycopy(subBody, 0, out, 12, subBody.length);
        return out;
    }

    static byte[] oaepDecrypt(KeyPair kp, byte[] cipher) throws Exception {
        RSAPrivateKey priv = (RSAPrivateKey) kp.getPrivate();
        BigInteger c = new BigInteger(1, cipher);
        BigInteger m = c.modPow(priv.getPrivateExponent(), priv.getModulus());
        byte[] raw = m.toByteArray();
        byte[] em = new byte[128];
        if (raw.length <= 128) {
            System.arraycopy(raw, 0, em, 128 - raw.length, raw.length);
        } else {
            System.arraycopy(raw, raw.length - 128, em, 0, 128);
        }
        if (em[0] != 0) throw new IOException("OAEP leading byte != 0");
        byte[] maskedSeed = Arrays.copyOfRange(em, 1, 21);
        byte[] maskedDb = Arrays.copyOfRange(em, 21, 128);
        byte[] seedMask = mgf1(maskedDb, 20);
        byte[] seed = new byte[20];
        for (int i = 0; i < 20; i++) seed[i] = (byte) (maskedSeed[i] ^ seedMask[i]);
        byte[] dbMask = mgf1(seed, 107);
        byte[] db = new byte[107];
        for (int i = 0; i < 107; i++) db[i] = (byte) (maskedDb[i] ^ dbMask[i]);
        byte[] lHash = MessageDigest.getInstance("SHA-1").digest(new byte[0]);
        for (int i = 0; i < 20; i++) {
            if (db[i] != lHash[i]) throw new IOException("OAEP lHash mismatch");
        }
        int idx = 20;
        while (idx < db.length && db[idx] == 0) idx++;
        if (idx >= db.length || db[idx] != 1) throw new IOException("OAEP delimiter missing");
        return Arrays.copyOfRange(db, idx + 1, db.length);
    }

    private static byte[] mgf1(byte[] seed, int len) throws Exception {
        MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
        byte[] out = new byte[len];
        byte[] ctr = new byte[4];
        int pos = 0, c = 0;
        while (pos < len) {
            ctr[0] = (byte) (c >>> 24);
            ctr[1] = (byte) (c >>> 16);
            ctr[2] = (byte) (c >>> 8);
            ctr[3] = (byte) c;
            sha1.reset();
            sha1.update(seed);
            sha1.update(ctr);
            byte[] d = sha1.digest();
            int take = Math.min(20, len - pos);
            System.arraycopy(d, 0, out, pos, take);
            pos += take;
            c++;
        }
        return out;
    }

    private static void writeU32(OutputStream out, int v) throws IOException {
        byte[] b = new byte[4];
        SpiceProto.putI32LE(b, 0, v);
        out.write(b);
        out.flush();
    }

    private static void writeMsg(OutputStream out, boolean mini, int type, byte[] body) throws IOException {
        byte[] hdr = new byte[mini ? 6 : 18];
        if (mini) {
            SpiceProto.putU16LE(hdr, 0, type);
            SpiceProto.putU32LE(hdr, 2, body.length);
        } else {
            SpiceProto.putU64LE(hdr, 0, 1);
            SpiceProto.putU16LE(hdr, 8, type);
            SpiceProto.putU32LE(hdr, 10, body.length);
        }
        out.write(hdr);
        if (body.length > 0) out.write(body);
        out.flush();
    }

    private static int[] readMsg(InputStream in, boolean mini) throws IOException {
        byte[] hdr = readExact(in, mini ? 6 : 18);
        int type = mini ? SpiceProto.getU16LE(hdr, 0) : SpiceProto.getU16LE(hdr, 8);
        int size = (int) (mini ? SpiceProto.getU32LE(hdr, 2) : SpiceProto.getU32LE(hdr, 10));
        if (size > 0) readExact(in, size);
        return new int[] { type, size };
    }

    private static byte[] readMsgBody(InputStream in, boolean mini, int expectType) throws IOException {
        byte[] hdr = readExact(in, mini ? 6 : 18);
        int type = mini ? SpiceProto.getU16LE(hdr, 0) : SpiceProto.getU16LE(hdr, 8);
        int size = (int) (mini ? SpiceProto.getU32LE(hdr, 2) : SpiceProto.getU32LE(hdr, 10));
        if (type != expectType) throw new IOException("expected " + expectType + ", got " + type);
        return size > 0 ? readExact(in, size) : new byte[0];
    }

    private static byte[] readExact(InputStream in, int len) throws IOException {
        byte[] b = new byte[len];
        int got = 0;
        while (got < len) {
            int n = in.read(b, got, len - got);
            if (n < 0) throw new EOFException("EOF");
            got += n;
        }
        return b;
    }

    @Override
    public void close() throws IOException {
        server.close();
    }
}
