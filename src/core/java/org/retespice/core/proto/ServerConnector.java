/* SPDX-License-Identifier: MIT */
package org.retespice.core.proto;

import java.io.Closeable;
import java.io.IOException;
import java.util.List;

import org.reteget.core.tls.X509Cert;
import org.retespice.core.Quiet;
import org.retespice.core.diag.LogRing;
import org.retespice.core.display.DisplayBudget;
import org.retespice.core.input.InputsState;
import org.retespice.core.video.VideoNegotiator;

/** Opens all channels of one server. close() from any thread ends the attempt; one limit covers all of it. */
public final class ServerConnector implements Closeable {

    /** For the whole attempt. Every step has its own shorter limit too. */
    public static final int LIMIT_MS = 60000;
    private static final int CONNECT_MS = 8000;

    public static final class Request {
        public String host;
        public int port;
        public boolean useTls = true;
        public String username = "";
        /** Stays with the caller, who wipes it once connect() has returned. */
        public char[] password = new char[0];
        public List<X509Cert> anchors;
        public String pin;
        /** Null when the password is neither saved nor to be saved. */
        public SpiceTls.CertBinding certs;
        public boolean playback;
        public boolean opus;
        public boolean record;
        public boolean webdav;
        public int videoDecoders;
        public boolean streamReport;
        public String compression = "auto_glz";
        public DisplayBudget budget;
        public int limitMs = LIMIT_MS;
    }

    public static final class Connection implements Closeable {
        public SpiceChannel main;
        public SpiceChannel display;
        /** Null where the server has no such channel or it could not be opened, like all below. */
        public SpiceChannel inputs;
        public SpiceChannel cursor;
        public SpiceChannel playback;
        public SpiceChannel record;
        public SpiceChannel webdav;
        public SpiceChannel.MainInit init;
        public SpiceChannel.ChannelId[] channels;
        public boolean clientMouseRequested;

        @Override public void close() {
            SpiceChannel[] all = { webdav, record, playback, cursor, inputs, display, main };
            for (SpiceChannel ch : all) Quiet.close(ch);
        }
    }

    public static final class CancelledException extends IOException {
        private static final long serialVersionUID = 1L;
        CancelledException() { super("cancelled"); }
    }

    public static final class NoDisplayException extends IOException {
        private static final long serialVersionUID = 1L;
        NoDisplayException() { super("the server has no display channel"); }
    }

    private final Request req;
    private final LogRing log;
    private final OpenSockets sockets = new OpenSockets();
    private volatile boolean cancelled;

    public ServerConnector(Request req, LogRing log) {
        this.req = req;
        this.log = log;
    }

    @Override public void close() {
        cancelled = true;
        sockets.close();
    }

    /** Blocks. On failure nothing stays open. */
    public Connection connect() throws IOException {
        Connection c = new Connection();
        Watchdog limit = new Watchdog(sockets, req.limitMs);
        boolean done = false;
        try {
            open(c);
            limit.finish();
            sockets.release(); // they are the caller's now
            if (cancelled) throw new CancelledException();
            done = true;
            return c;
        } catch (IOException ex) {
            if (cancelled) throw new CancelledException();
            limit.finish(); // says so when the limit was the reason
            throw ex;
        } finally {
            if (!done) {
                c.close();
                sockets.close();
                try {
                    limit.finish();
                } catch (IOException atLimit) {
                    /* the attempt has failed already, with its own reason */
                }
            }
        }
    }

    private void open(final Connection c) throws IOException {
        c.main = channel(SpiceProto.CH_MAIN, 0, 1 << SpiceProto.MAIN_CAP_AGENT_CONNECTED_TOKENS, true);
        readMainInit(c);
        if (!offered(c, SpiceProto.CH_DISPLAY)) throw new NoDisplayException();
        int session = (int) c.init.sessionId;

        c.display = channel(SpiceProto.CH_DISPLAY, session,
                VideoNegotiator.displayCaps(req.videoDecoders, req.streamReport), true);
        startDisplay(c.display);
        c.inputs = optional(c, SpiceProto.CH_INPUTS, 0, true);
        c.cursor = optional(c, SpiceProto.CH_CURSOR, 0, true);
        int sound = 1 << SpiceProto.PLAYBACK_CAP_VOLUME | 1 << SpiceProto.PLAYBACK_CAP_LATENCY
                | (req.opus ? 1 << SpiceProto.PLAYBACK_CAP_OPUS : 0);
        c.playback = optional(c, SpiceProto.CH_PLAYBACK, sound, req.playback);
        c.record = optional(c, SpiceProto.CH_RECORD, 1 << SpiceProto.RECORD_CAP_VOLUME, req.record);
        c.webdav = optional(c, SpiceProto.CH_WEBDAV, 0, req.webdav);

        if (InputsState.shouldRequestClientMouse(c.init.supportedMouseModes, c.init.currentMouseMode)) {
            c.main.sendMouseModeRequest(SpiceProto.MOUSE_MODE_CLIENT);
            c.clientMouseRequested = true;
        }
    }

    private static boolean offered(Connection c, int type) {
        return SpiceChannel.channelOffered(c.channels, type);
    }

    private SpiceChannel channel(int type, int session, int caps, boolean askAboutCertificate) throws IOException {
        SpiceChannel.SpiceTransport tr = req.useTls
                ? SpiceTls.connectTransport(req.host, req.port, CONNECT_MS, SpiceProto.HANDSHAKE_LIMIT_MS,
                        SpiceTls.bind(SpiceTls.createPolicy(req.anchors, null, req.pin, askAboutCertificate),
                                req.certs), sockets)
                : SpiceChannel.openTcp(req.host, req.port, CONNECT_MS, sockets);
        SpiceChannel ch = new SpiceChannel(tr, SpiceProto.defaultMaxMsgBytes(type));
        boolean ready = false;
        try {
            ch.setNoticeLog(log);
            SpiceChannel.HandshakeOptions o = new SpiceChannel.HandshakeOptions();
            o.connectionId = session;
            o.channelType = type;
            o.channelCaps = caps;
            o.username = req.username;
            o.passwordChars = req.password;
            o.useTls = req.useTls;
            ch.handshake(o);
            ready = true;
            return ch;
        } finally {
            if (!ready) ch.close();
        }
    }

    /** May fail, but not because another server answered or the attempt ended. */
    private SpiceChannel optional(Connection c, int type, int caps, boolean wanted) throws IOException {
        if (!wanted || !offered(c, type)) return null;
        try {
            return channel(type, (int) c.init.sessionId, caps, false);
        } catch (IOException ex) {
            if (sockets.isClosed() || SpiceTls.isCertBindingFailure(ex)) throw ex;
            log.append("Channel " + SpiceProto.channelTypeName(type) + " skipped: " + ex.getMessage());
            return null;
        }
    }

    private void readMainInit(final Connection c) throws IOException {
        SpiceChannel.MsgHeader hdr = new SpiceChannel.MsgHeader();
        SpiceChannel.SubMsgHandler handler = new SpiceChannel.SubMsgHandler() {
            @Override public void onSubMsg(int type, byte[] body) throws IOException {
                if (type == SpiceProto.MSG_MAIN_INIT) {
                    c.init = SpiceChannel.parseMainInit(body);
                } else if (type == SpiceProto.MSG_MAIN_MULTI_MEDIA_TIME && body.length >= 4 && c.init != null) {
                    c.init.multiMediaTime = SpiceProto.getU32LE(body, 0);
                    c.init.multiMediaNanos = System.nanoTime();
                } else if (type == SpiceProto.MSG_MAIN_CHANNELS_LIST) {
                    c.channels = SpiceChannel.parseChannelsList(body);
                } else if (c.init != null) {
                    c.init.update(type, body);
                }
            }
        };
        boolean attached = false;
        Watchdog limit = new Watchdog(c.main, SpiceProto.HANDSHAKE_LIMIT_MS);
        try {
            for (int step = 0; step < 12 && (c.init == null || c.channels == null); step++) {
                byte[] body = c.main.readMsg(hdr);
                c.main.dispatchMsg(hdr, body, handler);
                if (c.init != null && !attached) {
                    c.main.sendAttachChannels();
                    attached = true;
                }
            }
        } finally {
            limit.finish();
        }
        if (c.init == null) throw new IOException("server did not send MAIN_INIT");
    }

    private void startDisplay(SpiceChannel ch) throws IOException {
        long caps = ch.channelCaps();
        log.append("[Video] Server display caps=0x" + Long.toHexString(caps)
                + " multi=" + has(caps, SpiceProto.DISPLAY_CAP_MULTI_CODEC)
                + " prefVideo=" + has(caps, SpiceProto.DISPLAY_CAP_PREF_VIDEO_CODEC_TYPE)
                + " h264=" + has(caps, SpiceProto.DISPLAY_CAP_CODEC_H264)
                + " vp9=" + has(caps, SpiceProto.DISPLAY_CAP_CODEC_VP9)
                + " vp8=" + has(caps, SpiceProto.DISPLAY_CAP_CODEC_VP8)
                + " h265=" + has(caps, SpiceProto.DISPLAY_CAP_CODEC_H265)
                + " mjpeg=" + has(caps, SpiceProto.DISPLAY_CAP_CODEC_MJPEG)
                + " sized=" + has(caps, SpiceProto.DISPLAY_CAP_SIZED_STREAM));
        if (has(caps, SpiceProto.DISPLAY_CAP_PREF_COMPRESSION)) {
            ch.sendPreferredCompression(SpiceProto.imageCompressionFromName(req.compression));
        }
        if (has(caps, SpiceProto.DISPLAY_CAP_PREF_VIDEO_CODEC_TYPE)) {
            byte[] order = VideoNegotiator.preferenceOrder(req.videoDecoders, 0);
            ch.sendPreferredVideoCodecs(order);
            StringBuilder names = new StringBuilder();
            for (byte codec : order) {
                if (names.length() > 0) names.append('>');
                names.append(VideoNegotiator.codecName(codec & 0xFF));
            }
            log.append("[Video] Preferred codecs, sent once the display starts: " + names);
        } else {
            log.append("[Video] Server does not advertise PREF_VIDEO_CODEC_TYPE");
        }
        ch.sendDisplayInit(1, req.budget.pixmapCachePixels(), 1, req.budget.glzWindowPixels);
    }

    private static boolean has(long caps, int bit) { return (caps & (1L << bit)) != 0L; }
}
