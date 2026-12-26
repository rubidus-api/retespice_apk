/* SPDX-License-Identifier: MIT */
package org.retespice.core;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;

import org.retespice.core.agent.VdAgent;
import org.retespice.core.proto.SpiceProto;

/**
 * Standalone multi-channel E2E SPICE v2.2 server for real Android ViewerActivity testing
 * over adb reverse tcp:5900 tcp:<port>. Host JDK only; never included in the APK.
 */
public final class E2eSpiceServer {

    private final ServerSocket server;
    private final KeyPair keyPair;
    private final byte[] spki162;
    private final String password;
    private final AtomicReference<OutputStream> displayOutRef = new AtomicReference<OutputStream>();
    private final Object displayWriteLock = new Object();
    /** RS_E2E_SLEEP=nosurface|black: the guest display sleeps until the first key or mouse message. */
    private final String sleepMode = System.getenv("RS_E2E_SLEEP");
    private volatile boolean asleep;
    /** The agent starts again and the mouse mode changes before the client has the list of channels. */
    volatile boolean newsBeforeChannels;

    public static void main(String[] args) throws Exception {
        int port = args.length >= 1 ? Integer.parseInt(args[0]) : 15900;
        String pw = System.getenv("RS_E2E_PW");
        if (pw == null) pw = "";
        new E2eSpiceServer(port, pw).runForever();
    }

    public E2eSpiceServer(int port, String password) throws Exception {
        this.password = password;
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(1024);
        this.keyPair = kpg.generateKeyPair();
        byte[] enc = keyPair.getPublic().getEncoded();
        if (enc.length != SpiceProto.TICKET_PUBKEY_BYTES) {
            throw new IllegalStateException("expected 162-byte RSA-1024 SPKI, got " + enc.length);
        }
        this.spki162 = enc;
        this.server = new ServerSocket(port, 16, InetAddress.getByName("127.0.0.1"));
    }

    int port() { return server.getLocalPort(); }

    public void runForever() throws Exception {
        System.out.println("E2E_READY port=" + server.getLocalPort());
        System.out.flush();
        while (true) {
            final Socket s = server.accept();
            s.setTcpNoDelay(true);
            Thread t = new Thread(new Runnable() {
                @Override public void run() {
                    try { handleClient(s); }
                    catch (EOFException ignored) { /* clean client close */ }
                    catch (Throwable err) {
                        System.out.println("[E2E] client err: " + err);
                        System.out.flush();
                    } finally {
                        try { s.close(); } catch (IOException ignored) {}
                    }
                }
            }, "e2e-ch");
            t.setDaemon(true);
            t.start();
        }
    }

    private void handleClient(Socket s) throws Exception {
        InputStream in = s.getInputStream();
        OutputStream out = s.getOutputStream();

        byte[] linkHdr = readExact(in, 16);
        if (SpiceProto.getI32LE(linkHdr, 0) != SpiceProto.MAGIC) throw new IOException("bad magic");
        int bodySize = (int) SpiceProto.getU32LE(linkHdr, 12);
        byte[] linkBody = readExact(in, bodySize);
        int chType = linkBody[4] & 0xFF;
        int commonN = SpiceProto.getI32LE(linkBody, 6), channelN = SpiceProto.getI32LE(linkBody, 10);
        int capsAt = SpiceProto.getI32LE(linkBody, 14);
        long clientCaps = channelN > 0 ? SpiceProto.getU32LE(linkBody, capsAt + 4 * commonN) : 0L;

        long srvCommonCaps = (1L << SpiceProto.COMMON_CAP_AUTH_SELECTION)
                | (1L << SpiceProto.COMMON_CAP_AUTH_SPICE)
                | (1L << SpiceProto.COMMON_CAP_MINI_HEADER);

        byte[] reply = new byte[16 + 178 + 8];
        SpiceProto.putU32LE(reply, 0, SpiceProto.MAGIC);
        SpiceProto.putU32LE(reply, 4, SpiceProto.VERSION_MAJOR);
        SpiceProto.putU32LE(reply, 8, SpiceProto.VERSION_MINOR);
        SpiceProto.putU32LE(reply, 12, 178 + 8);
        SpiceProto.putU32LE(reply, 16, SpiceProto.LINK_ERR_OK);
        System.arraycopy(spki162, 0, reply, 20, 162);
        SpiceProto.putU32LE(reply, 182, 1);
        SpiceProto.putU32LE(reply, 186, 1);
        SpiceProto.putU32LE(reply, 190, 178);
        SpiceProto.putU32LE(reply, 194, srvCommonCaps);
        SpiceProto.putU32LE(reply, 198, chType == SpiceProto.CH_DISPLAY
                ? 1L << SpiceProto.DISPLAY_CAP_PREF_VIDEO_CODEC_TYPE : 0L);
        out.write(reply);
        out.flush();

        int mech = SpiceProto.getI32LE(readExact(in, 4), 0);
        if (mech != SpiceProto.COMMON_CAP_AUTH_SPICE) throw new IOException("unsupported mech " + mech);
        byte[] cipher = readExact(in, 128);
        byte[] plain = MockSpiceServer.oaepDecrypt(keyPair, cipher);
        String got = new String(plain, 0, plain.length - 1, "UTF-8");
        int res = (plain[plain.length - 1] == 0 && password.equals(got))
                ? SpiceProto.LINK_ERR_OK
                : SpiceProto.LINK_ERR_PERMISSION_DENIED;
        byte[] resBuf = new byte[4];
        SpiceProto.putI32LE(resBuf, 0, res);
        out.write(resBuf);
        out.flush();
        if (res != SpiceProto.LINK_ERR_OK) return;

        System.out.println("[E2E] connected ch=" + SpiceProto.channelTypeName(chType));
        System.out.flush();

        if (chType == SpiceProto.CH_DISPLAY && System.getenv("RS_E2E_VIDEO") != null) {
            startVideo(out, (clientCaps & (1L << SpiceProto.DISPLAY_CAP_STREAM_REPORT)) != 0L);
        }
        if (chType == SpiceProto.CH_MAIN) handleMain(in, out);
        else if (chType == SpiceProto.CH_DISPLAY) handleDisplay(in, out);
        else if (chType == SpiceProto.CH_INPUTS) handleInputs(in, out);
        else if (chType == SpiceProto.CH_CURSOR) handleCursor(in, out);
    }

    private void handleMain(InputStream in, final OutputStream out) throws Exception {
        byte[] init = new byte[32];
        SpiceProto.putU32LE(init, 0, 7777);
        SpiceProto.putU32LE(init, 4, 1);
        SpiceProto.putU32LE(init, 8, SpiceProto.MOUSE_MODE_SERVER | SpiceProto.MOUSE_MODE_CLIENT);
        SpiceProto.putU32LE(init, 12, SpiceProto.MOUSE_MODE_CLIENT);
        SpiceProto.putU32LE(init, 16, 1); // agent connected
        SpiceProto.putU32LE(init, 20, 10);
        SpiceProto.putU32LE(init, 24, mmNow() - 400L);
        writeMsg(out, SpiceProto.MSG_MAIN_INIT, init);

        final VdAgent.RxStream rx = new VdAgent.RxStream();
        while (true) {
            int[] hdr = readMsgHdr(in);
            byte[] body = hdr[1] > 0 ? readExact(in, hdr[1]) : new byte[0];
            if (hdr[0] == SpiceProto.MSGC_MAIN_ATTACH_CHANNELS) {
                byte[] list = new byte[4 + 8];
                SpiceProto.putU32LE(list, 0, 4);
                list[4] = SpiceProto.CH_MAIN; list[5] = 0;
                list[6] = SpiceProto.CH_DISPLAY; list[7] = 0;
                list[8] = SpiceProto.CH_INPUTS; list[9] = 0;
                list[10] = SpiceProto.CH_CURSOR; list[11] = 0;
                if (newsBeforeChannels) {
                    byte[] mode = new byte[4];
                    SpiceProto.putU16LE(mode, 0, SpiceProto.MOUSE_MODE_SERVER);
                    SpiceProto.putU16LE(mode, 2, SpiceProto.MOUSE_MODE_SERVER);
                    writeMsg(out, SpiceProto.MSG_MAIN_AGENT_DISCONNECTED, new byte[4]);
                    writeMsg(out, SpiceProto.MSG_MAIN_AGENT_CONNECTED_TOKENS, new byte[] { 7, 0, 0, 0 });
                    writeMsg(out, SpiceProto.MSG_MAIN_AGENT_TOKEN, new byte[] { 2, 0, 0, 0 });
                    writeMsg(out, SpiceProto.MSG_MAIN_MOUSE_MODE, mode);
                }
                writeMsg(out, SpiceProto.MSG_MAIN_CHANNELS_LIST, list);
            } else if (hdr[0] == SpiceProto.MSGC_MAIN_AGENT_START) {
                int gCaps = (1 << VdAgent.CAP_MONITORS_CONFIG)
                        | (1 << VdAgent.CAP_CLIPBOARD_SELECTION)
                        | (1 << VdAgent.CAP_GUEST_LINEEND_LF);
                byte[] msg = VdAgent.packMessage(
                        VdAgent.ANNOUNCE_CAPABILITIES, 0L,
                        VdAgent.encodeAnnounceCaps(true, new int[] { gCaps }));
                writeMsg(out, SpiceProto.MSG_MAIN_AGENT_DATA, msg);
                String offers = System.getenv("RS_E2E_FILES");
                for (int i = 1; offers != null && i <= Integer.parseInt(offers); i++) {
                    StringBuilder name = new StringBuilder().append(i);
                    while (name.length() < 150) name.append('\uD55C');
                    writeAgent(out, VdAgent.FILE_XFER_START, VdAgent.encodeFileXferStart(i, name + ".txt", 100000L));
                }
                System.out.println("[E2E] vdagent started; sent guest caps");
                System.out.flush();
            } else if (hdr[0] == SpiceProto.MSGC_MAIN_AGENT_DATA) {
                byte[] refill = new byte[4];
                SpiceProto.putU32LE(refill, 0, 1);
                writeMsg(out, SpiceProto.MSG_MAIN_AGENT_TOKEN, refill);
                rx.feed(body, 0, body.length, new VdAgent.RxStream.MessageHandler() {
                    @Override public void onMessage(int type, long opaque, byte[] payload) {
                        if (type == VdAgent.FILE_XFER_DATA || type == VdAgent.FILE_XFER_START
                                || type == VdAgent.FILE_XFER_STATUS) {
                            try { handleFile(out, type, payload); }
                            catch (Exception ex) { System.out.println("[E2E] file error " + ex); System.out.flush(); }
                            return;
                        }
                        System.out.println("[E2E] vdagent msg type=" + type + " len=" + payload.length);
                        if (type == VdAgent.MONITORS_CONFIG) {
                            VdAgent.MonitorConfig[] mcs = VdAgent.parseMonitorsConfig(payload);
                            if (mcs.length > 0) {
                                System.out.println("[E2E] vdagent MONITORS_CONFIG "
                                        + mcs[0].width + "x" + mcs[0].height);
                                OutputStream dOut = displayOutRef.get();
                                if (dOut != null && !asleep) {
                                    try { renderDesktop(dOut, mcs[0].width, mcs[0].height); }
                                    catch (IOException ignored) {}
                                }
                            }
                        }
                        System.out.flush();
                    }
                });
            }
        }
    }

    private static void writeAgent(OutputStream out, int type, byte[] payload) throws IOException {
        for (byte[] part : VdAgent.packAndChunk(type, 0L, payload)) {
            writeMsg(out, SpiceProto.MSG_MAIN_AGENT_DATA, part);
        }
    }

    private java.security.MessageDigest upload;
    private long uploadLeft;

    /** Takes every file and logs its hash; RS_E2E_FILES=n offers n files of 100,000 bytes. */
    private void handleFile(OutputStream out, int type, byte[] payload) throws Exception {
        if (type == VdAgent.FILE_XFER_START) {
            VdAgent.FileXferStart f = VdAgent.parseFileXferStart(payload);
            upload = java.security.MessageDigest.getInstance("SHA-256");
            uploadLeft = f.sizeBytes;
            System.out.println("[E2E] file start " + f.safeName + " " + f.sizeBytes);
            writeAgent(out, VdAgent.FILE_XFER_STATUS,
                    VdAgent.encodeFileXferStatus(f.id, VdAgent.FILE_XFER_STATUS_CAN_SEND_DATA));
        } else if (type == VdAgent.FILE_XFER_DATA) {
            VdAgent.FileXferData d = VdAgent.parseFileXferData(payload);
            upload.update(d.data);
            uploadLeft -= d.data.length;
            if (uploadLeft > 0L) return;
            System.out.println("[E2E] file sha256 "
                    + String.format("%064x", new java.math.BigInteger(1, upload.digest())));
            writeAgent(out, VdAgent.FILE_XFER_STATUS,
                    VdAgent.encodeFileXferStatus(d.id, VdAgent.FILE_XFER_STATUS_SUCCESS));
        } else {
            VdAgent.FileXferStatus st = VdAgent.parseFileXferStatus(payload);
            System.out.println("[E2E] file " + st.id + " status " + VdAgent.statusName(st.result));
            if (st.result != VdAgent.FILE_XFER_STATUS_CAN_SEND_DATA) return;
            writeAgent(out, VdAgent.FILE_XFER_DATA,
                    VdAgent.encodeFileXferData(st.id, new byte[100000], 0, 100000));
        }
        System.out.flush();
    }

    private void handleDisplay(InputStream in, OutputStream out) throws Exception {
        displayOutRef.set(out);
        try {
            while (true) {
                int[] hdr = readMsgHdr(in);
                byte[] body = readExact(in, hdr[1]);
                if (hdr[0] == SpiceProto.MSGC_DISPLAY_STREAM_REPORT) {
                    StringBuilder r = new StringBuilder("[E2E] STREAM_REPORT");
                    for (int i = 0; i < body.length; i += 4) r.append(' ').append(SpiceProto.getI32LE(body, i));
                    System.out.println(r);
                    System.out.flush();
                }
                if (hdr[0] == SpiceProto.MSGC_DISPLAY_PREFERRED_VIDEO_CODEC_TYPE) {
                    System.out.println("[E2E] codec preference, " + (body[0] & 0xFF) + " codecs");
                    System.out.flush();
                }
                if (hdr[0] == SpiceProto.MSGC_DISPLAY_INIT) {
                    Thread.sleep(500L); // the real server is still setting up here (R3.9)
                    System.out.println("[E2E] display starts, early client bytes=" + in.available());
                    System.out.flush();
                    asleep = sleepMode != null;
                    if ("black".equals(sleepMode)) renderBlack(out, 1280, 720);
                    else if (!asleep) renderDesktop(out, 1280, 720);
                }
            }
        } finally {
            displayOutRef.compareAndSet(out, null);
        }
    }

    private static void writePrimary(OutputStream out, int w, int h) throws IOException {
        byte[] sc = new byte[20];
        SpiceProto.putU32LE(sc, 4, w);
        SpiceProto.putU32LE(sc, 8, h);
        SpiceProto.putU32LE(sc, 12, SpiceProto.SURFACE_FMT_32_xRGB);
        SpiceProto.putU32LE(sc, 16, SpiceProto.SURFACE_FLAG_PRIMARY);
        writeMsg(out, SpiceProto.MSG_DISPLAY_SURFACE_CREATE, sc);
    }

    private static long mmNow() { return (System.nanoTime() / 1000000L) & 0xFFFFFFFFL; }

    /** RS_E2E_VIDEO=1: a 30 fps MJPEG stream; reports are activated only for a client that announced them. */
    private void startVideo(final OutputStream out, final boolean reports) {
        System.out.println("[E2E] client STREAM_REPORT cap=" + reports);
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    Thread.sleep(3000L);
                    java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(
                            320, 240, java.awt.image.BufferedImage.TYPE_INT_RGB);
                    byte[] create = new byte[51];
                    SpiceProto.putU32LE(create, 4, 5);
                    create[8] = SpiceProto.STREAM_FLAG_TOP_DOWN;
                    create[9] = (byte) SpiceProto.VIDEO_CODEC_MJPEG;
                    int[] at = { 18, 22, 26, 30, 34, 38, 42, 46 };
                    int[] v = { 320, 240, 320, 240, 100, 100, 340, 420 };
                    for (int i = 0; i < at.length; i++) SpiceProto.putI32LE(create, at[i], v[i]);
                    synchronized (displayWriteLock) { writeMsg(out, SpiceProto.MSG_DISPLAY_STREAM_CREATE, create); }
                    if (reports) {
                        byte[] on = new byte[16];
                        SpiceProto.putU32LE(on, 0, 5);
                        SpiceProto.putU32LE(on, 4, 77);
                        SpiceProto.putU32LE(on, 8, 30);
                        SpiceProto.putU32LE(on, 12, 5000);
                        synchronized (displayWriteLock) {
                            writeMsg(out, SpiceProto.MSG_DISPLAY_STREAM_ACTIVATE_REPORT, on);
                        }
                    }
                    for (int n = 0; ; n++) {
                        java.awt.Graphics2D g = img.createGraphics();
                        g.setColor(new java.awt.Color(java.awt.Color.HSBtoRGB(n / 90f, 1f, 1f)));
                        g.fillRect(0, 0, 320, 240);
                        g.dispose();
                        java.io.ByteArrayOutputStream jpg = new java.io.ByteArrayOutputStream();
                        javax.imageio.ImageIO.write(img, "jpg", jpg);
                        byte[] m = new byte[12 + jpg.size()];
                        SpiceProto.putU32LE(m, 0, 5);
                        SpiceProto.putU32LE(m, 4, mmNow());
                        SpiceProto.putU32LE(m, 8, jpg.size());
                        System.arraycopy(jpg.toByteArray(), 0, m, 12, jpg.size());
                        synchronized (displayWriteLock) { writeMsg(out, SpiceProto.MSG_DISPLAY_STREAM_DATA, m); }
                        Thread.sleep(33L);
                    }
                } catch (Exception closed) {
                    // client left
                }
            }
        }, "e2e-video");
        t.setDaemon(true);
        t.start();
    }

    private void renderBlack(OutputStream out, int w, int h) throws IOException {
        synchronized (displayWriteLock) {
            writePrimary(out, w, h);
            writeFill(out, 0, 0, w, h, 0);
            writeMsg(out, SpiceProto.MSG_DISPLAY_MARK, new byte[0]);
        }
    }

    private void wake(int msgType) throws IOException {
        OutputStream dOut = displayOutRef.get();
        if (!asleep || dOut == null) return;
        asleep = false;
        System.out.println("[E2E] guest woke on inputs msg " + msgType);
        renderDesktop(dOut, 1280, 720);
    }

    private void renderDesktop(OutputStream out, int w, int h) throws IOException {
        synchronized (displayWriteLock) {
            writePrimary(out, w, h);

            // Background wallpaper gradient-like bands + top panel bar + bottom dock
            writeFill(out, 0, 0, w, h, 0x001E293B);
            writeFill(out, 0, h / 3, w, (h * 2) / 3, 0x001B263B);
            writeFill(out, 0, (h * 2) / 3, w, h, 0x00162032);
            // Top desktop panel bar
            writeFill(out, 0, 0, w, 34, 0x000F172A);
            writeFill(out, 0, 34, w, 38, 0x009B1B30);
            writeFill(out, 16, 9, 96, 25, 0x00334155);
            writeFill(out, 24, 14, 88, 20, 0x00E2E8F0);
            writeFill(out, Math.max(120, w - 110), 11, w - 18, 23, 0x0064748B);
            writeFill(out, Math.max(120, w - 148), 11, Math.max(120, w - 122), 23, 0x0038BDF8);

            // Left workspace panel (codecs & tiles)
            int leftR = Math.min(350, w - 80);
            writeFill(out, 32, 62, leftR, h - 72, 0x000C4A6E);
            writeFill(out, 32, 62, leftR, 92, 0x000284C7);
            writeFill(out, 46, 73, 180, 81, 0x00F0F9FF);
            if (leftR > 300) {
                writeFill(out, leftR - 22, 71, leftR - 10, 83, 0x00F43F5E);
                writeFill(out, leftR - 40, 71, leftR - 28, 83, 0x00FBBF24);
            }
            // Codec labels / preview stripes below tiles
            for (int row = 0; row < 6 && 220 + row * 38 < h - 90; row++) {
                int ry = 220 + row * 38;
                writeFill(out, 52, ry, leftR - 20, ry + 24, 0x00075985);
                writeFill(out, 62, ry + 8, Math.min(leftR - 40, 180 + (row % 3) * 36), ry + 16, 0x00BAE6FD);
            }

            // Right system monitor panel
            if (w > 520) {
                int rl = w - 330;
                int rr = w - 32;
                writeFill(out, rl, 62, rr, h - 72, 0x00064E3B);
                writeFill(out, rl, 62, rr, 92, 0x00059669);
                writeFill(out, rl + 14, 73, rl + 150, 81, 0x00ECFDF5);
                // Mock bar chart bars
                int[] pcts = { 72, 48, 86, 61, 35, 79 };
                for (int i = 0; i < pcts.length; i++) {
                    int bx = rl + 20 + i * 44;
                    int bh = (pcts[i] * 140) / 100;
                    if (bx + 28 < rr - 10 && 120 + 140 < h - 90) {
                        writeFill(out, bx, 120, bx + 28, 260, 0x00022C22);
                        writeFill(out, bx, 260 - bh, bx + 28, 260, (i % 2 == 0) ? 0x0034D399 : 0x0010B981);
                    }
                }
                for (int row = 0; row < 5 && 290 + row * 36 < h - 90; row++) {
                    int ry = 290 + row * 36;
                    writeFill(out, rl + 20, ry, rr - 20, ry + 20, 0x00047857);
                    writeFill(out, rl + 30, ry + 6, rl + 120 + (row % 3) * 32, ry + 14, 0x00A7F3D0);
                }
            }

            // Center editor window with title bar, controls, gutter, and code stripes
            if (w > 600 && h > 300) {
                int wl = 376, wt = 108, wr = w - 356, wb = h - 96;
                writeFill(out, wl + 4, wt + 4, wr + 4, wb + 4, 0x00090D16); // drop shadow
                writeFill(out, wl, wt, wr, wb, 0x00334155);
                writeFill(out, wl + 2, wt + 2, wr - 2, wt + 36, 0x001E293B); // title bar
                writeFill(out, wl + 16, wt + 13, wl + 28, wt + 25, 0x00EF4444);
                writeFill(out, wl + 36, wt + 13, wl + 48, wt + 25, 0x00F59E0B);
                writeFill(out, wl + 56, wt + 13, wl + 68, wt + 25, 0x0010B981);
                writeFill(out, wl + 92, wt + 15, Math.min(wr - 20, wl + 260), wt + 23, 0x00CBD5E1);
                // Body + line-number gutter
                writeFill(out, wl + 2, wt + 36, wr - 2, wb - 2, 0x00F8FAFC);
                writeFill(out, wl + 2, wt + 36, wl + 44, wb - 2, 0x00E2E8F0);
                int[] lineWidths = { 240, 180, 310, 140, 270, 220, 340, 195, 290, 160, 250, 210, 300 };
                int[] lineColors = { 0x00475569, 0x009B1B30, 0x000284C7, 0x00334155, 0x00059669, 0x0064748B };
                for (int i = 0; i < lineWidths.length; i++) {
                    int ly = wt + 58 + i * 32;
                    if (ly + 12 >= wb - 16) break;
                    writeFill(out, wl + 14, ly + 1, wl + 32, ly + 9, 0x0094A3B8);
                    int indent = (i % 4 == 1 || i % 4 == 2) ? 24 : 0;
                    int lx1 = wl + 60 + indent;
                    int lx2 = Math.min(wr - 24, lx1 + lineWidths[i]);
                    if (lx2 > lx1) {
                        writeFill(out, lx1, ly, lx2, ly + 10, lineColors[i % lineColors.length]);
                    }
                }
            }

            // Bottom taskbar dock
            writeFill(out, 0, h - 46, w, h, 0x000F172A);
            writeFill(out, 0, h - 46, w, h - 44, 0x00334155);
            for (int i = 0; i < 6; i++) {
                int dx = w / 2 - 144 + i * 48;
                int c = (i == 0) ? 0x009B1B30 : (i == 1 ? 0x000284C7 : (i == 2 ? 0x00059669 : 0x00475569));
                writeFill(out, dx, h - 36, dx + 34, h - 10, c);
            }

            // Real QUIC RGB32 64x64 gradient tile inside left panel
            int[] quicPx = new int[64 * 64];
            for (int y = 0; y < 64; y++) {
                for (int x = 0; x < 64; x++) {
                    int r = x * 4;
                    int g = y * 4;
                    int b = 255 - x * 2;
                    quicPx[y * 64 + x] = 0xFF000000 | (r << 16) | (g << 8) | b;
                }
            }
            byte[] quicBlob = QuicTestEncoder.encode(4 /* RGB32 */, 64, 64, quicPx);
            writeDrawCopyImage(out, 1001L, SpiceProto.IMAGE_TYPE_QUIC, 58, 120, 64, 64, quicBlob);

            // Real LZ_RGB 64x64 tile beside QUIC tile
            byte[] lzBlob = encodeSimpleLzRgb32(64, 64);
            writeDrawCopyImage(out, 1002L, SpiceProto.IMAGE_TYPE_LZ_RGB, 146, 120, 64, 64, lzBlob);

            writeMsg(out, SpiceProto.MSG_DISPLAY_MARK, new byte[0]);
            System.out.println("[E2E] rendered desktop " + w + "x" + h + " (QUIC+LZ_RGB)");
            System.out.flush();
        }
    }

    private static byte[] encodeSimpleLzRgb32(int w, int h) {
        int pxCount = w * h;
        int outLen = 28 + ((pxCount + 31) / 32) + pxCount * 3;
        byte[] out = new byte[outLen];
        SpiceProto.putU32LE(out, 0, 0x4C5A2020);
        out[4] = 0; out[5] = 1; out[6] = 0; out[7] = 1; // ver 1.1 BE
        out[11] = 8; // RGB32 BE
        out[15] = (byte) w;
        out[19] = (byte) h;
        int stride = w * 4;
        out[20] = (byte) ((stride >>> 24) & 0xFF);
        out[21] = (byte) ((stride >>> 16) & 0xFF);
        out[22] = (byte) ((stride >>> 8) & 0xFF);
        out[23] = (byte) (stride & 0xFF);
        out[27] = 1; // top_down BE
        int p = 28;
        int done = 0;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                if (done % 32 == 0) {
                    int rem = Math.min(32, pxCount - done);
                    out[p++] = (byte) (rem - 1);
                }
                int b = (x * 4) & 0xFF;
                int g = (y * 4) & 0xFF;
                int r = (255 - y * 3) & 0xFF;
                out[p++] = (byte) b;
                out[p++] = (byte) g;
                out[p++] = (byte) r;
                done++;
            }
        }
        return Arrays.copyOf(out, p);
    }

    private static void writeFill(OutputStream out, int l, int t, int r, int b, int color) throws IOException {
        byte[] fill = new byte[41];
        SpiceProto.putI32LE(fill, 4, t);
        SpiceProto.putI32LE(fill, 8, l);
        SpiceProto.putI32LE(fill, 12, b);
        SpiceProto.putI32LE(fill, 16, r);
        fill[20] = SpiceProto.CLIP_NONE;
        fill[21] = SpiceProto.BRUSH_SOLID;
        SpiceProto.putU32LE(fill, 22, color);
        SpiceProto.putU16LE(fill, 26, SpiceProto.ROPD_OP_PUT);
        writeMsg(out, SpiceProto.MSG_DISPLAY_DRAW_FILL, fill);
    }

    private static void writeDrawCopyImage(
            OutputStream out, long id, int imgType, int x, int y, int w, int h, byte[] blob) throws IOException {
        byte[] dc = new byte[57 + 18 + 4 + blob.length];
        SpiceProto.putI32LE(dc, 4, y);
        SpiceProto.putI32LE(dc, 8, x);
        SpiceProto.putI32LE(dc, 12, y + h);
        SpiceProto.putI32LE(dc, 16, x + w);
        dc[20] = SpiceProto.CLIP_NONE;
        SpiceProto.putU32LE(dc, 21, 57);
        SpiceProto.putI32LE(dc, 25, 0);
        SpiceProto.putI32LE(dc, 29, 0);
        SpiceProto.putI32LE(dc, 33, h);
        SpiceProto.putI32LE(dc, 37, w);
        SpiceProto.putU16LE(dc, 41, SpiceProto.ROPD_OP_PUT);
        SpiceProto.putU64LE(dc, 57, id);
        dc[65] = (byte) imgType;
        SpiceProto.putU32LE(dc, 67, w);
        SpiceProto.putU32LE(dc, 71, h);
        SpiceProto.putU32LE(dc, 75, blob.length);
        System.arraycopy(blob, 0, dc, 79, blob.length);
        writeMsg(out, SpiceProto.MSG_DISPLAY_DRAW_COPY, dc);
    }

    private void handleInputs(InputStream in, OutputStream out) throws Exception {
        byte[] init = new byte[4];
        SpiceProto.putU32LE(init, 0, SpiceProto.MOD_NUM_LOCK);
        writeMsg(out, SpiceProto.MSG_INPUTS_INIT, init);
        while (true) {
            int[] hdr = readMsgHdr(in);
            byte[] body = hdr[1] > 0 ? readExact(in, hdr[1]) : new byte[0];
            if (hdr[0] != SpiceProto.MSGC_INPUTS_KEY_MODIFIERS) wake(hdr[0]);
            if (hdr[0] == SpiceProto.MSGC_INPUTS_KEY_DOWN && body.length >= 4) {
                System.out.println("[E2E] KEY_DOWN=0x" + Integer.toHexString(SpiceProto.getI32LE(body, 0)));
                System.out.flush();
            } else if (hdr[0] == SpiceProto.MSGC_INPUTS_MOUSE_PRESS) {
                System.out.println("[E2E] MOUSE_PRESS=" + body[0]);
                System.out.flush();
            } else if (hdr[0] == SpiceProto.MSGC_INPUTS_KEY_UP && body.length >= 4) {
                System.out.println("[E2E] KEY_UP=0x" + Integer.toHexString(SpiceProto.getI32LE(body, 0)));
                System.out.flush();
            }
        }
    }

    private void handleCursor(InputStream in, OutputStream out) throws Exception {
        int cw = 24, ch = 24;
        byte[] init = new byte[9 + 19 + cw * ch * 4];
        SpiceProto.putU16LE(init, 0, 640);
        SpiceProto.putU16LE(init, 2, 360);
        init[8] = 1; // visible
        SpiceProto.putU16LE(init, 9, SpiceProto.CURSOR_FLAG_NONE);
        SpiceProto.putU64LE(init, 11, 1L);
        init[19] = SpiceProto.CURSOR_TYPE_ALPHA;
        SpiceProto.putU16LE(init, 20, cw);
        SpiceProto.putU16LE(init, 22, ch);
        int p = 28;
        for (int y = 0; y < ch; y++) {
            for (int x = 0; x < cw; x++) {
                boolean inside = (x <= y && y < 18) || (y >= 12 && y < 15 && x < 14);
                boolean border = inside && (x == 0 || x == y || y == 17);
                int argb = !inside ? 0x00000000 : (border ? 0xFF000000 : 0xFFFFFFFF);
                SpiceProto.putI32LE(init, p, argb);
                p += 4;
            }
        }
        writeMsg(out, SpiceProto.MSG_CURSOR_INIT, init);
        while (true) {
            int[] hdr = readMsgHdr(in);
            if (hdr[1] > 0) readExact(in, hdr[1]);
        }
    }

    private static void writeMsg(OutputStream out, int type, byte[] body) throws IOException {
        byte[] hdr = new byte[6];
        SpiceProto.putU16LE(hdr, 0, type);
        SpiceProto.putU32LE(hdr, 2, body.length);
        out.write(hdr);
        if (body.length > 0) out.write(body);
        out.flush();
    }

    private static int[] readMsgHdr(InputStream in) throws IOException {
        byte[] hdr = readExact(in, 6);
        return new int[] { SpiceProto.getU16LE(hdr, 0), (int) SpiceProto.getU32LE(hdr, 2) };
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
}
