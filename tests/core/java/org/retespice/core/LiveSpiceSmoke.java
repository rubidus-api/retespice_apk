/* SPDX-License-Identifier: MIT */
package org.retespice.core;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.imageio.ImageIO;

import org.retespice.core.agent.VdAgent;
import org.retespice.core.codec.CodecException;
import org.retespice.core.cursor.CursorState;
import org.retespice.core.display.DisplayBudget;
import org.retespice.core.display.DisplayState;
import org.retespice.core.proto.SpiceChannel;
import org.retespice.core.proto.SpiceProto;
import org.retespice.core.proto.SpiceTls;
import org.retespice.core.video.StreamReport;
import org.retespice.core.video.VideoNegotiator;

/**
 * Standalone host-JDK live SPICE server interop smoke test (never included in APK).
 *
 * Usage:
 *   RS_LIVE_PW=... java -cp build/test/classes org.retespice.core.LiveSpiceSmoke <host> <port> <out.png> [tls=0|1] [comp]
 */
public final class LiveSpiceSmoke {

    private LiveSpiceSmoke() {}

    /** Per-second video figures: RS_LIVE_SECONDS=n prints them, RS_LIVE_REPORT=1 sends stream reports. */
    private static final class Meter {
        private int frames, late, reports, drops, creates, activations;
        private long bytes, delaySum;
        private int quant;

        void count(int type, byte[] b, StreamReport.Clock mm) {
            if (type == SpiceProto.MSG_DISPLAY_STREAM_CREATE) creates++;
            if (type == SpiceProto.MSG_DISPLAY_STREAM_ACTIVATE_REPORT) activations++;
            boolean sized = type == SpiceProto.MSG_DISPLAY_STREAM_DATA_SIZED;
            if (!sized && type != SpiceProto.MSG_DISPLAY_STREAM_DATA) return;
            frames++;
            bytes += b.length;
            int delay = SpiceProto.getI32LE(b, 4) - mm.at(System.nanoTime() / 1000000L);
            delaySum += delay;
            if (delay < 0) late++;
            for (int i = sized ? 36 : 12; i + 69 < b.length; i++) {
                if ((b[i] & 0xFF) == 0xFF && (b[i + 1] & 0xFF) == 0xDB) { // luma table: larger means coarser
                    quant = 0;
                    for (int k = 0; k < 64; k++) quant += b[i + 5 + k] & 0xFF;
                    break;
                }
            }
        }

        void report(byte[] r) {
            reports++;
            drops += SpiceProto.getI32LE(r, 20);
        }

        String line(int s) {
            String l = "t=" + s + " fps=" + frames + " kB/frame=" + (frames == 0 ? 0 : bytes / frames / 1024)
                    + " quant=" + quant + " delay=" + (frames == 0 ? 0 : delaySum / frames) + "ms late=" + late
                    + " streams+=" + creates + " activations+=" + activations + " reports=" + reports + " drops=" + drops;
            frames = late = creates = activations = 0;
            bytes = delaySum = 0;
            return l;
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("usage: LiveSpiceSmoke <host> <port> <out.png> [tls=0|1] [comp]");
            System.exit(2);
        }
        String host = args[0];
        int port = Integer.parseInt(args[1]);
        File outFile = new File(args[2]);
        boolean useTls = args.length >= 4 && ("1".equals(args[3]) || "true".equalsIgnoreCase(args[3]));
        int prefComp = args.length >= 5
                ? SpiceProto.imageCompressionFromName(args[4])
                : SpiceProto.IMAGE_COMPRESSION_AUTO_GLZ;
        String envPw = System.getenv("RS_LIVE_PW");
        char[] pwChars = (envPw == null ? "" : envPw).toCharArray();

        SpiceChannel mainCh = null;
        SpiceChannel dispCh = null;
        SpiceChannel inputsCh = null;
        SpiceChannel cursorCh = null;
        final AtomicBoolean stop = new AtomicBoolean(false);
        final AtomicBoolean agentConnected = new AtomicBoolean(false);
        final AtomicBoolean guestCapsReceived = new AtomicBoolean(false);
        final String[] firstError = new String[1];
        final DisplayState display = new DisplayState(new DisplayBudget(
                64 * 1024 * 1024, 32 * 1024 * 1024, 16 * 1024 * 1024, 4 * 1024 * 1024, false));
        final CursorState cursor = new CursorState();
        final Meter meter = new Meter();
        final boolean measuring = System.getenv("RS_LIVE_SECONDS") != null;
        display.jpegDecoder = new DisplayState.JpegDecoder() {
            @Override
            public boolean decode(byte[] data, int off, int len, int expectedW, int expectedH, int[] outArgb) {
                if (measuring) return true; // a slow desktop decoder must not look like a slow link
                try {
                    BufferedImage img = ImageIO.read(new ByteArrayInputStream(data, off, len));
                    if (img == null) return false;
                    int w = Math.min(expectedW, img.getWidth());
                    int h = Math.min(expectedH, img.getHeight());
                    for (int y = 0; y < h; y++) {
                        img.getRGB(0, y, w, 1, outArgb, y * expectedW, expectedW);
                    }
                    return true;
                } catch (Throwable t) {
                    return false;
                }
            }
        };

        try {
            SpiceChannel.SpiceTransport mainTr = useTls
                    ? SpiceTls.connectTransport(host, port, 8000, SpiceTls.createPolicy(null, null, null, false))
                    : SpiceChannel.openTcp(host, port, 8000);
            mainCh = new SpiceChannel(mainTr, SpiceProto.defaultMaxMsgBytes(SpiceProto.CH_MAIN));
            SpiceChannel.HandshakeOptions mo = new SpiceChannel.HandshakeOptions();
            mo.connectionId = 0;
            mo.channelType = SpiceProto.CH_MAIN;
            mo.channelCaps = (1 << SpiceProto.MAIN_CAP_AGENT_CONNECTED_TOKENS);
            mo.passwordChars = pwChars;
            mo.useTls = useTls;
            mainCh.handshake(mo);

            SpiceChannel.MsgHeader hdr = new SpiceChannel.MsgHeader();
            final SpiceChannel.MainInit[] initH = new SpiceChannel.MainInit[1];
            final SpiceChannel.ChannelId[][] listH = new SpiceChannel.ChannelId[1][];
            boolean attached = false;
            for (int i = 0; i < 16 && (initH[0] == null || listH[0] == null); i++) {
                byte[] body = mainCh.readMsg(hdr);
                mainCh.dispatchMsg(hdr, body, new SpiceChannel.SubMsgHandler() {
                    @Override public void onSubMsg(int type, byte[] subBody) throws IOException {
                        if (type == SpiceProto.MSG_MAIN_INIT) {
                            initH[0] = SpiceChannel.parseMainInit(subBody);
                        } else if (type == SpiceProto.MSG_MAIN_CHANNELS_LIST) {
                            listH[0] = SpiceChannel.parseChannelsList(subBody);
                        }
                    }
                });
                if (initH[0] != null && !attached) {
                    mainCh.sendAttachChannels();
                    attached = true;
                }
            }
            if (initH[0] == null) {
                throw new IOException("server did not send MAIN_INIT");
            }
            int sid = (int) initH[0].sessionId;

            SpiceChannel.SpiceTransport dispTr = useTls
                    ? SpiceTls.connectTransport(host, port, 8000, SpiceTls.createPolicy(null, null, null, false))
                    : SpiceChannel.openTcp(host, port, 8000);
            dispCh = new SpiceChannel(dispTr, SpiceProto.defaultMaxMsgBytes(SpiceProto.CH_DISPLAY));
            SpiceChannel.HandshakeOptions dopt = new SpiceChannel.HandshakeOptions();
            dopt.connectionId = sid;
            dopt.channelType = SpiceProto.CH_DISPLAY;
            final boolean reportOn = "1".equals(System.getenv("RS_LIVE_REPORT"));
            final int seconds = System.getenv("RS_LIVE_SECONDS") == null ? 0
                    : Integer.parseInt(System.getenv("RS_LIVE_SECONDS"));
            dopt.channelCaps = VideoNegotiator.displayCaps(0, reportOn);
            final StreamReport.Clock mm = new StreamReport.Clock();
            mm.set(initH[0].multiMediaTime, initH[0].multiMediaNanos / 1000000L);
            if (reportOn) display.mmClock = mm;
            dopt.passwordChars = pwChars;
            dopt.useTls = useTls;
            dispCh.handshake(dopt);
            if ((dispCh.channelCaps() & (1L << SpiceProto.DISPLAY_CAP_PREF_COMPRESSION)) != 0L) {
                dispCh.sendPreferredCompression(prefComp);
            }
            dispCh.sendDisplayInit(1, 16 * 1024 * 1024, 1, 4 * 1024 * 1024);

            if (SpiceChannel.channelOffered(listH[0], SpiceProto.CH_INPUTS)) {
                try {
                    SpiceChannel.SpiceTransport inTr = useTls
                            ? SpiceTls.connectTransport(host, port, 8000, SpiceTls.createPolicy(null, null, null, false))
                            : SpiceChannel.openTcp(host, port, 8000);
                    inputsCh = new SpiceChannel(inTr, SpiceProto.defaultMaxMsgBytes(SpiceProto.CH_INPUTS));
                    SpiceChannel.HandshakeOptions io = new SpiceChannel.HandshakeOptions();
                    io.connectionId = sid;
                    io.channelType = SpiceProto.CH_INPUTS;
                    io.passwordChars = pwChars;
                    io.useTls = useTls;
                    inputsCh.handshake(io);
                } catch (Exception ex) {
                    closeQuietly(inputsCh);
                    inputsCh = null;
                }
            }
            if (SpiceChannel.channelOffered(listH[0], SpiceProto.CH_CURSOR)) {
                try {
                    SpiceChannel.SpiceTransport cuTr = useTls
                            ? SpiceTls.connectTransport(host, port, 8000, SpiceTls.createPolicy(null, null, null, false))
                            : SpiceChannel.openTcp(host, port, 8000);
                    cursorCh = new SpiceChannel(cuTr, SpiceProto.defaultMaxMsgBytes(SpiceProto.CH_CURSOR));
                    SpiceChannel.HandshakeOptions co = new SpiceChannel.HandshakeOptions();
                    co.connectionId = sid;
                    co.channelType = SpiceProto.CH_CURSOR;
                    co.passwordChars = pwChars;
                    co.useTls = useTls;
                    cursorCh.handshake(co);
                } catch (Exception ex) {
                    closeQuietly(cursorCh);
                    cursorCh = null;
                }
            }
            Arrays.fill(pwChars, '\0');

            mainCh.setReadTimeout(1000);
            dispCh.setReadTimeout(1000);
            if (cursorCh != null) cursorCh.setReadTimeout(1000);

            final SpiceChannel fMain = mainCh;
            final SpiceChannel.MainInit fInit = initH[0];
            final VdAgent.RxStream agentRx = new VdAgent.RxStream();
            Thread mainT = new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        if (fInit.agentConnected != 0L) {
                            agentConnected.set(true);
                            fMain.sendAgentStart(VdAgent.DEFAULT_RX_TOKENS);
                            fMain.sendAgentData(VdAgent.packMessage(
                                    VdAgent.ANNOUNCE_CAPABILITIES, 0L,
                                    VdAgent.encodeAnnounceCaps(true, new int[] { VdAgent.clientCapsWord(true) })));
                        }
                        SpiceChannel.MsgHeader mh = new SpiceChannel.MsgHeader();
                        while (!stop.get()) {
                            byte[] b;
                            try { b = fMain.readMsg(mh); }
                            catch (java.net.SocketTimeoutException ste) { continue; }
                            fMain.dispatchMsg(mh, b, new SpiceChannel.SubMsgHandler() {
                                @Override public void onSubMsg(int type, byte[] sb) throws IOException {
                                    if (type == SpiceProto.MSG_MAIN_AGENT_CONNECTED
                                            || type == SpiceProto.MSG_MAIN_AGENT_CONNECTED_TOKENS) {
                                        if (!agentConnected.getAndSet(true)) {
                                            fMain.sendAgentStart(VdAgent.DEFAULT_RX_TOKENS);
                                            fMain.sendAgentData(VdAgent.packMessage(
                                                    VdAgent.ANNOUNCE_CAPABILITIES, 0L,
                                                    VdAgent.encodeAnnounceCaps(true, new int[] { VdAgent.clientCapsWord(true) })));
                                        }
                                    } else if (type == SpiceProto.MSG_MAIN_MULTI_MEDIA_TIME && sb.length >= 4) {
                                        mm.set(SpiceProto.getU32LE(sb, 0), System.nanoTime() / 1000000L);
                                    } else if (type == SpiceProto.MSG_MAIN_AGENT_DATA) {
                                        try {
                                            agentRx.feed(sb, 0, sb.length, new VdAgent.RxStream.MessageHandler() {
                                                @Override public void onMessage(int at, long op, byte[] pl) {
                                                    if (at == VdAgent.ANNOUNCE_CAPABILITIES) {
                                                        guestCapsReceived.set(true);
                                                    }
                                                }
                                            });
                                        } catch (IllegalArgumentException ignored) {}
                                    }
                                }
                            });
                        }
                    } catch (Throwable t) {
                        if (!stop.get()) recordError(firstError, "main: " + t);
                    }
                }
            }, "live-main");
            mainT.setDaemon(true);
            mainT.start();

            final SpiceChannel fDisp = dispCh;
            Thread dispT = new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        SpiceChannel.MsgHeader dh = new SpiceChannel.MsgHeader();
                        while (!stop.get()) {
                            byte[] b;
                            try { b = fDisp.readMsg(dh); }
                            catch (java.net.SocketTimeoutException ste) { continue; }
                            fDisp.dispatchMsg(dh, b, new SpiceChannel.SubMsgHandler() {
                                @Override public void onSubMsg(int type, byte[] sb) throws IOException {
                                    try {
                                        byte[] rep;
                                        synchronized (display.lock) {
                                            if (seconds > 0) meter.count(type, sb, mm);
                                            DisplayReplayTests.apply(display, type, sb);
                                            rep = display.takeStreamReport();
                                        }
                                        if (rep != null) {
                                            fDisp.sendStreamReport(rep);
                                            meter.report(rep);
                                        }
                                    } catch (CodecException ex) {
                                        recordError(firstError, "display msg=" + type + " "
                                                + CodecException.codeName(ex.code) + ": " + ex.getMessage());
                                        throw new IOException(ex);
                                    }
                                }
                            });
                        }
                    } catch (Throwable t) {
                        if (!stop.get()) recordError(firstError, "display: " + t);
                    }
                }
            }, "live-display");
            dispT.setDaemon(true);
            dispT.start();

            final SpiceChannel fCur = cursorCh;
            if (fCur != null) {
                Thread curT = new Thread(new Runnable() {
                    @Override public void run() {
                        try {
                            SpiceChannel.MsgHeader ch = new SpiceChannel.MsgHeader();
                            while (!stop.get()) {
                                byte[] b;
                                try { b = fCur.readMsg(ch); }
                                catch (java.net.SocketTimeoutException ste) { continue; }
                                fCur.dispatchMsg(ch, b, new SpiceChannel.SubMsgHandler() {
                                    @Override public void onSubMsg(int type, byte[] sb) {
                                        try {
                                            synchronized (cursor.lock) {
                                                cursor.handleMsg(type, sb);
                                            }
                                        } catch (CodecException ex) {
                                            recordError(firstError, "cursor: " + ex.getMessage());
                                        }
                                    }
                                });
                            }
                        } catch (Throwable t) {
                            if (!stop.get()) recordError(firstError, "cursor: " + t);
                        }
                    }
                }, "live-cursor");
                curT.setDaemon(true);
                curT.start();
            }

            for (int s = 1; s <= seconds && firstError[0] == null; s++) {
                Thread.sleep(1000L);
                synchronized (display.lock) { System.out.println(meter.line(s)); }
            }
            long deadline = System.currentTimeMillis() + 6000L;
            long markedAt = 0L;
            while (System.currentTimeMillis() < deadline) {
                if (firstError[0] != null) break;
                boolean ready;
                synchronized (display.lock) {
                    DisplayState.Surface p = display.primarySurface();
                    ready = (p != null && display.isMarked()
                            && (display.stats.drawCopy + display.stats.drawFill + display.stats.copyBits) > 0L);
                }
                if (ready) {
                    if (markedAt == 0L) markedAt = System.currentTimeMillis();
                    if (System.currentTimeMillis() - markedAt >= 1500L) break;
                }
                Thread.sleep(100L);
            }
            stop.set(true);

            StringBuilder offered = new StringBuilder();
            if (listH[0] != null) {
                for (int i = 0; i < listH[0].length; i++) {
                    if (i > 0) offered.append(',');
                    offered.append(SpiceProto.channelTypeName(listH[0][i].type));
                }
            }

            int pw = 0, ph = 0, surfs, heads, glzDictSz, curW = 0, curH = 0, curCache;
            boolean marked;
            DisplayState.DisplayStats st;
            synchronized (display.lock) {
                st = display.stats;
                surfs = display.surfaceCount();
                heads = display.headCount();
                glzDictSz = display.glzCount();
                marked = display.isMarked();
                DisplayState.Surface prim = display.primarySurface();
                if (prim != null) {
                    pw = prim.width;
                    ph = prim.height;
                    BufferedImage outImg = new BufferedImage(pw, ph, BufferedImage.TYPE_INT_ARGB);
                    outImg.setRGB(0, 0, pw, ph, prim.pixels, 0, pw);
                    File parent = outFile.getParentFile();
                    if (parent != null && !parent.exists()) parent.mkdirs();
                    ImageIO.write(outImg, "png", outFile);
                }
            }
            synchronized (cursor.lock) {
                curCache = cursor.cacheSize();
                if (cursor.hasImage && cursor.current != null) {
                    curW = cursor.current.width;
                    curH = cursor.current.height;
                }
            }

            System.out.println("offered=" + offered);
            System.out.println("connected=main,display"
                    + (inputsCh != null ? ",inputs" : "")
                    + (cursorCh != null ? ",cursor" : ""));
            System.out.println("auth=" + mainCh.authMech() + " tls=" + dispCh.tlsSummary());
            System.out.println("primary=" + pw + "x" + ph + " surfaces=" + surfs
                    + " heads=" + heads + " marked=" + marked);
            System.out.println("images: BITMAP=" + st.imgBitmap + " QUIC=" + st.imgQuic
                    + " LZ=" + st.imgLz + " GLZ=" + st.imgGlz + " LZ4=" + st.imgLz4
                    + " JPEG=" + st.imgJpeg + " cacheHits=" + st.imgCacheHits + " glzDict=" + glzDictSz);
            System.out.println("draws: copy=" + st.drawCopy + " fill=" + st.drawFill
                    + " copyBits=" + st.copyBits + " streamFrames=" + st.streamFrames);
            System.out.println("cursor: shape=" + curW + "x" + curH + " cache=" + curCache);
            System.out.println("vdagent: connected=" + agentConnected.get()
                    + " guestCaps=" + guestCapsReceived.get());
            System.out.println("unhandled=" + st.unhandledMsgs + " lastUnhandled=" + st.lastUnhandledType);
            if (firstError[0] != null) {
                System.out.println("error=" + firstError[0]);
            }

            boolean ok = (pw > 0 && ph > 0 && outFile.exists() && outFile.length() > 0L && firstError[0] == null);
            System.out.println("png=" + outFile.getName() + " (" + (outFile.exists() ? outFile.length() : 0) + " B)");
            System.out.println("RESULT=" + (ok ? "PASS" : "FAIL"));
            System.exit(ok ? 0 : 1);
        } finally {
            stop.set(true);
            Arrays.fill(pwChars, '\0');
            closeQuietly(cursorCh);
            closeQuietly(inputsCh);
            closeQuietly(dispCh);
            closeQuietly(mainCh);
        }
    }

    private static synchronized void recordError(String[] slot, String msg) {
        if (slot[0] == null) slot[0] = msg;
    }

    private static void closeQuietly(Closeable c) {
        if (c != null) {
            try { c.close(); } catch (IOException ignored) {}
        }
    }
}
