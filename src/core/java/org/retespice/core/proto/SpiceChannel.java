/* SPDX-License-Identifier: MIT */
package org.retespice.core.proto;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.Charset;
import java.util.Arrays;

import org.retespice.core.Quiet;
import org.retespice.core.agent.VdAgent;
import org.retespice.core.diag.LogRing;

/**
 * SPICE v2.2 RedLink handshake, framing, MSG_LIST unwrapping, and common message dispatch.
 * Zero android.* imports; matches rubraspice/src/core/rs_spice_link.c & rs_spice_conn.c.
 */
public final class SpiceChannel implements Closeable {

    private static final Charset UTF8 = Charset.forName("UTF-8");

    private static final int BODY_START_BYTES = 65536;
    private int provenBytes = BODY_START_BYTES; /* reading thread only */

    /** close() must not wait for a read or write in progress; it ends them. */
    public interface SpiceTransport extends Closeable {
        InputStream in();
        OutputStream out();
        String tlsSummary();
        void setReadTimeout(int timeoutMs) throws IOException;
    }

    public interface SubMsgHandler {
        void onSubMsg(int type, byte[] body) throws IOException;
    }

    public static final class LinkException extends IOException {
        public final int linkError;
        public final String stage;

        public LinkException(String stage, int linkError, String message) {
            super(stage + ": " + message + " (" + SpiceProto.linkErrorName(linkError) + ")");
            this.stage = stage;
            this.linkError = linkError;
        }
    }

    public static final class HandshakeOptions {
        public int connectionId;
        public int channelType = SpiceProto.CH_MAIN;
        public int channelId;
        public int channelCaps;
        public String username;
        public char[] passwordChars;
        public boolean useTls = true;
        public boolean allowInsecureSaslPlain;
        public int maxMsgBytes;
        /** Limit for the whole link and login. A slow server cannot restart it with every byte. */
        public int totalTimeoutMs = SpiceProto.HANDSHAKE_LIMIT_MS;
    }

    public static final class LinkReply {
        public int error;
        public final byte[] pubKey = new byte[SpiceProto.TICKET_PUBKEY_BYTES];
        public int numCommonCaps;
        public int numChannelCaps;
        public long commonCaps;
        public long channelCaps;
    }

    public static final class MsgHeader {
        public long serial;
        public int type;
        public int size;
        public long subList;
    }

    public static final class MainInit {
        public long sessionId;
        public long displayChannelsHint;
        public long supportedMouseModes;
        public long currentMouseMode;
        public long agentConnected;
        public long agentTokens;
        public long multiMediaTime;
        /** Local System.nanoTime() when multiMediaTime was valid. */
        public long multiMediaNanos;
        public long ramHint;

        /** News that comes before the session listens, while the channels are still being opened. */
        void update(int type, byte[] body) {
            if (type == SpiceProto.MSG_MAIN_AGENT_CONNECTED) {
                agentConnected = 1L;
                agentTokens = VdAgent.DEFAULT_RX_TOKENS;
            } else if (type == SpiceProto.MSG_MAIN_AGENT_CONNECTED_TOKENS) {
                agentConnected = 1L;
                agentTokens = body.length >= 4 ? SpiceProto.getU32LE(body, 0) : VdAgent.DEFAULT_RX_TOKENS;
            } else if (type == SpiceProto.MSG_MAIN_AGENT_DISCONNECTED) {
                agentConnected = 0L;
                agentTokens = 0L;
            } else if (type == SpiceProto.MSG_MAIN_AGENT_TOKEN && body.length >= 4) {
                agentTokens = Math.min(0xFFFFFFFFL, agentTokens + SpiceProto.getU32LE(body, 0));
            } else if (type == SpiceProto.MSG_MAIN_MOUSE_MODE && body.length >= 8) {
                supportedMouseModes = SpiceProto.getU32LE(body, 0);
                currentMouseMode = SpiceProto.getU32LE(body, 4);
            } else if (type == SpiceProto.MSG_MAIN_MOUSE_MODE && body.length >= 4) {
                supportedMouseModes = SpiceProto.getU16LE(body, 0);
                currentMouseMode = SpiceProto.getU16LE(body, 2);
            }
        }
    }

    public static final class ChannelId {
        public final int type;
        public final int id;

        public ChannelId(int type, int id) {
            this.type = type;
            this.id = id;
        }
    }

    private static final int MAX_NOTICE_BYTES = 400;

    private final SpiceTransport transport;
    private final InputStream in;
    private final OutputStream out;
    private final int maxMsgBytes;
    private final Object writeLock = new Object();
    private final Object codecLock = new Object();
    private byte[] heldVideoCodecs;  /* guarded by codecLock */
    private boolean displayStarted;  /* guarded by codecLock */
    private volatile long videoCodecsSentNanos;
    private final byte[] rxHdrBuf = new byte[SpiceProto.FULL_HEADER_SIZE];
    private final byte[] txHdrBuf = new byte[SpiceProto.FULL_HEADER_SIZE];

    private boolean miniHeader;
    private long txSerial;
    private long ackWindow;
    private long ackCount;
    private long ackGeneration;
    private long commonCaps;
    private long channelCaps;
    private int connectionId;
    private int channelType;
    private int channelId;
    private String authMech = "";

    private volatile LogRing noticeLog;
    private long rxBytes;
    private long txBytes;
    private long rxMsgs;
    private long txMsgs;

    public static SpiceTransport openTcp(String host, int port, int timeoutMs) throws IOException {
        return openTcp(host, port, timeoutMs, new OpenSockets());
    }

    public static SpiceTransport openTcp(String host, int port, int timeoutMs, OpenSockets sockets)
            throws IOException {
        final Socket sock = new Socket();
        sockets.add(OpenSockets.of(sock));
        int ms = timeoutMs > 0 ? timeoutMs : 5000;
        final InputStream sin;
        final OutputStream sout;
        boolean ready = false;
        try {
            sock.connect(new InetSocketAddress(host, port), ms);
            sock.setTcpNoDelay(true);
            Quiet.tune(sock);
            sock.setSoTimeout(ms);
            sin = sock.getInputStream();
            sout = sock.getOutputStream();
            ready = true;
        } finally {
            if (!ready) Quiet.close(sock);
        }
        return new SpiceTransport() {
            @Override public InputStream in() { return sin; }
            @Override public OutputStream out() { return sout; }
            @Override public String tlsSummary() { return "plaintext"; }
            @Override public void setReadTimeout(int tMs) throws IOException {
                sock.setSoTimeout(tMs > 0 ? tMs : 0);
            }
            @Override public void close() throws IOException { sock.close(); }
        };
    }

    public SpiceChannel(SpiceTransport transport, int maxMsgBytes) {
        this.transport = transport;
        InputStream rawIn = transport.in();
        OutputStream rawOut = transport.out();
        this.in = (rawIn instanceof BufferedInputStream) ? rawIn : new BufferedInputStream(rawIn, 65536);
        this.out = (rawOut instanceof BufferedOutputStream) ? rawOut : new BufferedOutputStream(rawOut, 16384);
        this.maxMsgBytes = maxMsgBytes > 0 ? maxMsgBytes : SpiceProto.DEFAULT_MAX_MSG_BYTES;
    }

    public boolean hasBufferedInput() {
        try {
            return in.available() > 0;
        } catch (IOException ignored) {
            return false;
        }
    }

    public boolean isMiniHeader() { return miniHeader; }
    public long commonCaps() { return commonCaps; }
    public long channelCaps() { return channelCaps; }
    public int connectionId() { return connectionId; }
    public int channelType() { return channelType; }
    public int channelId() { return channelId; }
    public String authMech() { return authMech; }
    public String tlsSummary() { return transport.tlsSummary(); }
    public long rxBytes() { return rxBytes; }
    public long txBytes() { return txBytes; }
    public long rxMsgs() { return rxMsgs; }
    public long txMsgs() { return txMsgs; }

    public void setReadTimeout(int timeoutMs) throws IOException {
        transport.setReadTimeout(timeoutMs);
    }

    public static boolean channelOffered(ChannelId[] list, int type) {
        if (list == null) return true;
        for (int i = 0; i < list.length; i++) {
            if (list[i] != null && list[i].type == type) return true;
        }
        return false;
    }

    public static byte[] encodeLinkMess(
            int connectionId, int channelType, int channelId,
            long commonCaps, int[] channelCaps) {
        int numChCaps = channelCaps == null ? 0 : channelCaps.length;
        if (numChCaps > 16) throw new IllegalArgumentException("too many channel caps");
        int capsBytes = (1 + numChCaps) * 4;
        int bodySize = SpiceProto.LINK_MESS_BODY_SIZE + capsBytes;
        byte[] buf = new byte[SpiceProto.LINK_HEADER_SIZE + bodySize];

        SpiceProto.putU32LE(buf, 0, SpiceProto.MAGIC);
        SpiceProto.putU32LE(buf, 4, SpiceProto.VERSION_MAJOR);
        SpiceProto.putU32LE(buf, 8, SpiceProto.VERSION_MINOR);
        SpiceProto.putU32LE(buf, 12, bodySize);

        int b = SpiceProto.LINK_HEADER_SIZE;
        SpiceProto.putU32LE(buf, b + 0, connectionId & 0xFFFFFFFFL);
        buf[b + 4] = (byte) (channelType & 0xFF);
        buf[b + 5] = (byte) (channelId & 0xFF);
        SpiceProto.putU32LE(buf, b + 6, 1L);
        SpiceProto.putU32LE(buf, b + 10, numChCaps);
        SpiceProto.putU32LE(buf, b + 14, SpiceProto.LINK_MESS_BODY_SIZE);

        int c = b + SpiceProto.LINK_MESS_BODY_SIZE;
        SpiceProto.putU32LE(buf, c, commonCaps);
        for (int i = 0; i < numChCaps; i++) {
            SpiceProto.putU32LE(buf, c + 4 + i * 4, channelCaps[i] & 0xFFFFFFFFL);
        }
        return buf;
    }

    public static LinkReply decodeLinkReply(byte[] frame) throws IOException {
        if (frame == null || frame.length < SpiceProto.LINK_HEADER_SIZE + SpiceProto.LINK_REPLY_MIN_BODY) {
            throw new LinkException("LINK_REPLY", SpiceProto.LINK_ERR_INVALID_DATA, "reply too short");
        }
        int magic = SpiceProto.getI32LE(frame, 0);
        long major = SpiceProto.getU32LE(frame, 4);
        long minor = SpiceProto.getU32LE(frame, 8);
        long size = SpiceProto.getU32LE(frame, 12);
        if (magic != SpiceProto.MAGIC) {
            throw new LinkException("LINK_HEADER", SpiceProto.LINK_ERR_INVALID_MAGIC, "bad magic");
        }
        if (major != SpiceProto.VERSION_MAJOR || minor < SpiceProto.VERSION_MINOR) {
            throw new LinkException("LINK_HEADER", SpiceProto.LINK_ERR_VERSION_MISMATCH,
                    "unsupported version " + major + "." + minor);
        }
        if (size < SpiceProto.LINK_REPLY_MIN_BODY || size > SpiceProto.MAX_LINK_SIZE) {
            throw new LinkException("LINK_HEADER", SpiceProto.LINK_ERR_INVALID_DATA, "invalid body size " + size);
        }
        if (frame.length != SpiceProto.LINK_HEADER_SIZE + (int) size) {
            throw new LinkException("LINK_REPLY", SpiceProto.LINK_ERR_INVALID_DATA, "size mismatch");
        }

        int b = SpiceProto.LINK_HEADER_SIZE;
        long errCode = SpiceProto.getU32LE(frame, b);
        long numCommon = SpiceProto.getU32LE(frame, b + 4 + SpiceProto.TICKET_PUBKEY_BYTES);
        long numChan = SpiceProto.getU32LE(frame, b + 8 + SpiceProto.TICKET_PUBKEY_BYTES);
        long capsOff = SpiceProto.getU32LE(frame, b + 12 + SpiceProto.TICKET_PUBKEY_BYTES);

        if (capsOff < SpiceProto.LINK_REPLY_MIN_BODY || capsOff > size) {
            throw new LinkException("LINK_REPLY", SpiceProto.LINK_ERR_INVALID_DATA, "bad caps offset");
        }
        long totalCaps = numCommon + numChan;
        if (totalCaps > (size - capsOff) / 4L) {
            throw new LinkException("LINK_REPLY", SpiceProto.LINK_ERR_INVALID_DATA, "caps overflow");
        }

        LinkReply r = new LinkReply();
        r.error = (int) errCode;
        System.arraycopy(frame, b + 4, r.pubKey, 0, SpiceProto.TICKET_PUBKEY_BYTES);
        r.numCommonCaps = (int) numCommon;
        r.numChannelCaps = (int) numChan;
        int capsBase = b + (int) capsOff;
        if (numCommon > 0) r.commonCaps = SpiceProto.getU32LE(frame, capsBase);
        if (numChan > 0) r.channelCaps = SpiceProto.getU32LE(frame, capsBase + (int) numCommon * 4);
        return r;
    }

    public void handshake(HandshakeOptions opts) throws IOException {
        if (opts == null) throw new IllegalArgumentException("options required");
        Watchdog limit = new Watchdog(transport, opts.totalTimeoutMs);
        try {
            linkAndLogin(opts);
        } finally {
            limit.finish();
        }
    }

    private void linkAndLogin(HandshakeOptions opts) throws IOException {
        String user = opts.username == null ? "" : opts.username;
        boolean wantSasl = user.length() > 0;

        byte[] pwBytes = charsToUtf8(opts.passwordChars);
        try {
            if (hasNul(user.getBytes(UTF8)) || hasNul(pwBytes)) {
                throw new IllegalArgumentException("credentials must not contain NUL bytes");
            }
            if (!wantSasl && pwBytes.length > SpiceProto.MAX_PASSWORD_LEN) {
                throw new IllegalArgumentException("SPICE password exceeds 60 UTF-8 bytes");
            }
            if (wantSasl && pwBytes.length > SpiceProto.SASL_MAX_PASSWORD_LEN) {
                throw new IllegalArgumentException("SASL password too long");
            }
            if (user.getBytes(UTF8).length > SpiceProto.SASL_MAX_USERNAME_LEN) {
                throw new IllegalArgumentException("SASL username too long");
            }

            this.connectionId = opts.connectionId;
            this.channelType = opts.channelType;
            this.channelId = opts.channelId;

            long reqCommon = (1L << SpiceProto.COMMON_CAP_AUTH_SELECTION)
                    | (1L << SpiceProto.COMMON_CAP_MINI_HEADER);
            if (!wantSasl) {
                reqCommon |= (1L << SpiceProto.COMMON_CAP_AUTH_SPICE);
            } else {
                reqCommon |= (1L << SpiceProto.COMMON_CAP_AUTH_SASL);
            }
            int[] chCaps = opts.channelCaps != 0 ? new int[] { opts.channelCaps } : null;
            byte[] mess = encodeLinkMess(opts.connectionId, opts.channelType, opts.channelId, reqCommon, chCaps);
            out.write(mess);
            out.flush();

            byte[] hdr = readExact(SpiceProto.LINK_HEADER_SIZE);
            int magic = SpiceProto.getI32LE(hdr, 0);
            long major = SpiceProto.getU32LE(hdr, 4);
            long minor = SpiceProto.getU32LE(hdr, 8);
            long size = SpiceProto.getU32LE(hdr, 12);
            if (magic != SpiceProto.MAGIC) {
                throw new LinkException("LINK_HEADER", SpiceProto.LINK_ERR_INVALID_MAGIC, "bad magic");
            }
            if (major != SpiceProto.VERSION_MAJOR || minor < SpiceProto.VERSION_MINOR) {
                throw new LinkException("LINK_HEADER", SpiceProto.LINK_ERR_VERSION_MISMATCH,
                        "server version " + major + "." + minor);
            }
            if (size < SpiceProto.LINK_REPLY_MIN_BODY || size > SpiceProto.MAX_LINK_SIZE) {
                throw new LinkException("LINK_HEADER", SpiceProto.LINK_ERR_INVALID_DATA, "bad link size " + size);
            }
            byte[] frame = new byte[SpiceProto.LINK_HEADER_SIZE + (int) size];
            System.arraycopy(hdr, 0, frame, 0, SpiceProto.LINK_HEADER_SIZE);
            readExactInto(frame, SpiceProto.LINK_HEADER_SIZE, (int) size);

            LinkReply reply = decodeLinkReply(frame);
            if (reply.error != SpiceProto.LINK_ERR_OK) {
                throw new LinkException("LINK_REPLY", reply.error, "server rejected link");
            }

            boolean useSasl = false;
            boolean srvSel = (reply.commonCaps & (1L << SpiceProto.COMMON_CAP_AUTH_SELECTION)) != 0;
            if (srvSel) {
                boolean srvSpice = (reply.commonCaps & (1L << SpiceProto.COMMON_CAP_AUTH_SPICE)) != 0;
                boolean srvSasl = (reply.commonCaps & (1L << SpiceProto.COMMON_CAP_AUTH_SASL)) != 0;
                if (wantSasl && srvSasl) {
                    useSasl = true;
                } else if (!wantSasl && srvSpice) {
                    useSasl = false;
                } else {
                    throw new LinkException("AUTH_MECH", SpiceProto.LINK_ERR_ERROR,
                            "no compatible auth mechanism (server caps=" + reply.commonCaps + ")");
                }
                byte[] mech = new byte[4];
                SpiceProto.putU32LE(mech, 0, useSasl
                        ? SpiceProto.COMMON_CAP_AUTH_SASL
                        : SpiceProto.COMMON_CAP_AUTH_SPICE);
                out.write(mech);
                out.flush();
            } else if (wantSasl) {
                throw new LinkException("AUTH_MECH", SpiceProto.LINK_ERR_ERROR, "server lacks AUTH_SELECTION for SASL");
            }

            if (useSasl) {
                performSaslPlain(user, pwBytes, opts.useTls, opts.allowInsecureSaslPlain);
                this.authMech = "SASL-PLAIN";
            } else {
                performAuthSpice(reply.pubKey, pwBytes);
                this.authMech = "SPICE";
            }

            this.commonCaps = reply.commonCaps;
            this.channelCaps = reply.channelCaps;
            this.miniHeader = (reply.commonCaps & (1L << SpiceProto.COMMON_CAP_MINI_HEADER)) != 0;
        } finally {
            Arrays.fill(pwBytes, (byte) 0);
        }
    }

    private void performAuthSpice(byte[] pubKey, byte[] pwBytes) throws IOException {
        byte[] pwNul = new byte[pwBytes.length + 1];
        byte[] cipher = null;
        try {
            if (pwBytes.length > 0) {
                System.arraycopy(pwBytes, 0, pwNul, 0, pwBytes.length);
            }
            try {
                cipher = RsaOaepSha1.encrypt(pubKey, pwNul);
            } catch (IllegalArgumentException badKey) {
                throw new LinkException("AUTH_SPICE", SpiceProto.LINK_ERR_INVALID_DATA,
                        "bad server public key: " + badKey.getMessage());
            }
            out.write(cipher);
            out.flush();
        } finally {
            Arrays.fill(pwNul, (byte) 0);
            if (cipher != null) Arrays.fill(cipher, (byte) 0);
        }
        int res = SpiceProto.getI32LE(readExact(4), 0);
        if (res != SpiceProto.LINK_ERR_OK) {
            throw new LinkException("AUTH_RESULT", res, "SPICE authentication failed");
        }
    }

    private void performSaslPlain(String user, byte[] pwBytes, boolean useTls, boolean allowInsecure)
            throws IOException {
        if (!useTls && !allowInsecure) {
            throw new LinkException("SASL_PLAIN", SpiceProto.LINK_ERR_NEED_SECURED,
                    "SASL PLAIN requires TLS");
        }
        long mechLen = SpiceProto.getU32LE(readExact(4), 0);
        if (mechLen == 0 || mechLen > SpiceProto.SASL_MAX_MECHLIST) {
            throw new LinkException("SASL_MECHLIST", SpiceProto.LINK_ERR_INVALID_DATA, "bad mechlist length");
        }
        String mechList = new String(readExact((int) mechLen), UTF8);
        if (!mechListContains(mechList, "PLAIN")) {
            throw new LinkException("SASL_MECHLIST", SpiceProto.LINK_ERR_ERROR,
                    "server does not offer PLAIN: " + mechList);
        }

        byte[] userBytes = user.getBytes(UTF8);
        byte[] token = new byte[1 + userBytes.length + 1 + pwBytes.length];
        byte[] hdr4 = new byte[4];
        try {
            int p = 1;
            System.arraycopy(userBytes, 0, token, p, userBytes.length);
            p += userBytes.length + 1;
            System.arraycopy(pwBytes, 0, token, p, pwBytes.length);

            byte[] plainName = "PLAIN".getBytes(UTF8);
            SpiceProto.putU32LE(hdr4, 0, plainName.length);
            out.write(hdr4);
            out.write(plainName);
            /* SPICE SASL appends a trailing NUL so empty token (len=1) differs from NULL (len=0). */
            SpiceProto.putU32LE(hdr4, 0, token.length + 1);
            out.write(hdr4);
            out.write(token);
            out.write(0);
            out.flush();
        } finally {
            Arrays.fill(token, (byte) 0);
            Arrays.fill(userBytes, (byte) 0);
        }

        for (int step = 0; step < SpiceProto.SASL_MAX_STEPS; step++) {
            long srvWireLen = SpiceProto.getU32LE(readExact(4), 0);
            if (srvWireLen > SpiceProto.SASL_MAX_DATA_LEN + 1) {
                throw new LinkException("SASL_STEP", SpiceProto.LINK_ERR_INVALID_DATA, "oversized SASL step");
            }
            if (srvWireLen > 0) {
                readExact((int) srvWireLen);
            }
            int complete = readExact(1)[0] & 0xFF;
            if (complete != 0 && complete != 1) {
                throw new LinkException("SASL_STEP", SpiceProto.LINK_ERR_INVALID_DATA, "invalid complete flag");
            }
            if (complete == 1) {
                int res = SpiceProto.getI32LE(readExact(4), 0);
                if (res != SpiceProto.LINK_ERR_OK) {
                    throw new LinkException("AUTH_RESULT", res, "SASL authentication failed");
                }
                return;
            }
            /* PLAIN is single-round-trip; send empty clientout only if server asks unexpectedly. */
            throw new LinkException("SASL_STEP", SpiceProto.LINK_ERR_INVALID_DATA, "unexpected SASL PLAIN challenge");
        }
        throw new LinkException("SASL_STEP", SpiceProto.LINK_ERR_ERROR, "too many SASL steps");
    }

    public static boolean mechListContains(String list, String target) {
        if (list == null || target == null || target.length() == 0) return false;
        String[] parts = list.split(",");
        for (int i = 0; i < parts.length; i++) {
            if (target.equals(parts[i].trim())) return true;
        }
        return false;
    }

    public void writeMsgBuffered(int type, byte[] body) throws IOException {
        int bodyLen = body == null ? 0 : body.length;
        int hdrLen = miniHeader ? SpiceProto.MINI_HEADER_SIZE : SpiceProto.FULL_HEADER_SIZE;
        synchronized (writeLock) {
            byte[] hdr = txHdrBuf;
            if (miniHeader) {
                SpiceProto.putU16LE(hdr, 0, type);
                SpiceProto.putU32LE(hdr, 2, bodyLen & 0xFFFFFFFFL);
            } else {
                long serial = ++txSerial;
                SpiceProto.putU64LE(hdr, 0, serial);
                SpiceProto.putU16LE(hdr, 8, type);
                SpiceProto.putU32LE(hdr, 10, bodyLen & 0xFFFFFFFFL);
                SpiceProto.putU32LE(hdr, 14, 0L);
            }
            out.write(hdr, 0, hdrLen);
            if (bodyLen > 0) {
                out.write(body);
            }
            txBytes += hdrLen + bodyLen;
            txMsgs++;
        }
    }

    public void flushTx() throws IOException {
        synchronized (writeLock) {
            out.flush();
        }
    }

    public void writeMsg(int type, byte[] body) throws IOException {
        synchronized (writeLock) {
            writeMsgBuffered(type, body);
            out.flush();
        }
    }

    public byte[] readMsg(MsgHeader outHdr) throws IOException {
        int hdrLen = miniHeader ? SpiceProto.MINI_HEADER_SIZE : SpiceProto.FULL_HEADER_SIZE;
        readExactInto(rxHdrBuf, 0, hdrLen);
        byte[] hdr = rxHdrBuf;
        long sizeU32;
        if (miniHeader) {
            outHdr.serial = 0;
            outHdr.type = SpiceProto.getU16LE(hdr, 0);
            sizeU32 = SpiceProto.getU32LE(hdr, 2);
            outHdr.subList = 0;
        } else {
            outHdr.serial = SpiceProto.getU64LE(hdr, 0);
            outHdr.type = SpiceProto.getU16LE(hdr, 8);
            sizeU32 = SpiceProto.getU32LE(hdr, 10);
            outHdr.subList = SpiceProto.getU32LE(hdr, 14);
            if (outHdr.subList != 0) {
                throw new IOException("unsupported non-zero sub_list offset");
            }
        }
        if (sizeU32 > maxMsgBytes) {
            throw new IOException("SPICE message too large: " + sizeU32 + " > " + maxMsgBytes);
        }
        outHdr.size = (int) sizeU32;
        byte[] body = readBody(outHdr.size);
        rxBytes += hdrLen + outHdr.size;
        rxMsgs++;

        if (ackWindow > 0
                && outHdr.type != SpiceProto.MSG_SET_ACK
                && outHdr.type != SpiceProto.MSG_DISCONNECTING) {
            ackCount++;
            if (ackCount >= ackWindow) {
                ackCount = 0;
                writeMsg(SpiceProto.MSGC_ACK, null);
            }
        }
        if (!displayStarted && channelType == SpiceProto.CH_DISPLAY
                && outHdr.type >= SpiceProto.MSG_DISPLAY_MODE) {
            synchronized (codecLock) {
                displayStarted = true;
                if (heldVideoCodecs != null) writeVideoCodecs(heldVideoCodecs);
                heldVideoCodecs = null;
            }
        }
        return body;
    }

    public void dispatchMsg(MsgHeader hdr, byte[] body, SubMsgHandler handler) throws IOException {
        if (hdr.type == SpiceProto.MSG_LIST) {
            dispatchMsgList(body, handler);
            return;
        }
        if (!handleCommon(hdr.type, body)) {
            handler.onSubMsg(hdr.type, body);
        }
    }

    private void dispatchMsgList(byte[] listBody, SubMsgHandler handler) throws IOException {
        if (listBody == null || listBody.length < 2) {
            throw new IOException("MSG_LIST too short");
        }
        int count = SpiceProto.getU16LE(listBody, 0);
        if (count > 256) {
            throw new IOException("MSG_LIST count too large: " + count);
        }
        int hdrBytes = 2 + count * 4;
        if (listBody.length < hdrBytes) {
            throw new IOException("MSG_LIST truncated offsets");
        }
        int minOff = hdrBytes;
        for (int i = 0; i < count; i++) {
            long offU = SpiceProto.getU32LE(listBody, 2 + i * 4);
            if (offU < minOff || offU + 6 > listBody.length) {
                throw new IOException("MSG_LIST invalid sub-message offset");
            }
            int off = (int) offU;
            int subType = SpiceProto.getU16LE(listBody, off);
            if (subType == SpiceProto.MSG_LIST) {
                throw new IOException("nested MSG_LIST rejected");
            }
            long subSizeU = SpiceProto.getU32LE(listBody, off + 2);
            long subEnd = offU + 6 + subSizeU;
            if (subEnd > listBody.length) {
                throw new IOException("MSG_LIST truncated sub-message body");
            }
            int subSize = (int) subSizeU;
            byte[] subBody = subSize > 0
                    ? Arrays.copyOfRange(listBody, off + 6, off + 6 + subSize)
                    : new byte[0];
            minOff = (int) subEnd;
            if (!handleCommon(subType, subBody)) {
                handler.onSubMsg(subType, subBody);
            }
        }
    }

    private boolean handleCommon(int type, byte[] body) throws IOException {
        switch (type) {
            case SpiceProto.MSG_SET_ACK: {
                if (body == null || body.length < 8) {
                    throw new IOException("SET_ACK too short");
                }
                ackGeneration = SpiceProto.getU32LE(body, 0);
                ackWindow = SpiceProto.getU32LE(body, 4);
                ackCount = 0;
                byte[] reply = new byte[4];
                SpiceProto.putU32LE(reply, 0, ackGeneration);
                writeMsg(SpiceProto.MSGC_ACK_SYNC, reply);
                return true;
            }
            case SpiceProto.MSG_PING: {
                if (body == null || body.length < 12) {
                    throw new IOException("PING too short");
                }
                byte[] pong = Arrays.copyOf(body, 12);
                writeMsg(SpiceProto.MSGC_PONG, pong);
                return true;
            }
            case SpiceProto.MSG_DISCONNECTING:
                throw new EOFException("server sent DISCONNECTING");
            case SpiceProto.MSG_NOTIFY:
                logNotice(body);
                return true;
            default:
                return false;
        }
    }

    /** Where messages of the server to the user go. */
    public void setNoticeLog(LogRing log) { noticeLog = log; }

    /** time u64, severity u32, visibility u32, what u32, length u32, text. A malformed one is not worth an error. */
    private void logNotice(byte[] body) {
        LogRing log = noticeLog;
        if (log == null || body == null || body.length < 24) return;
        int len = (int) Math.min(Math.min(SpiceProto.getU32LE(body, 20), body.length - 24), MAX_NOTICE_BYTES);
        long severity = SpiceProto.getU32LE(body, 8);
        String text = new String(body, 24, len, UTF8).replaceAll("\\p{Cntrl}+", " ").trim();
        log.append("Server " + (severity == 0L ? "info" : severity == 1L ? "warning" : "error") + " ("
                + SpiceProto.getU32LE(body, 16) + "): " + text);
    }

    public static MainInit parseMainInit(byte[] body) throws IOException {
        if (body == null || body.length < 32) {
            throw new IOException("MAIN_INIT too short");
        }
        MainInit m = new MainInit();
        m.multiMediaNanos = System.nanoTime();
        m.sessionId = SpiceProto.getU32LE(body, 0);
        m.displayChannelsHint = SpiceProto.getU32LE(body, 4);
        m.supportedMouseModes = SpiceProto.getU32LE(body, 8);
        m.currentMouseMode = SpiceProto.getU32LE(body, 12);
        m.agentConnected = SpiceProto.getU32LE(body, 16);
        m.agentTokens = SpiceProto.getU32LE(body, 20);
        m.multiMediaTime = SpiceProto.getU32LE(body, 24);
        m.ramHint = SpiceProto.getU32LE(body, 28);
        return m;
    }

    public static ChannelId[] parseChannelsList(byte[] body) throws IOException {
        if (body == null || body.length < 4) {
            throw new IOException("MAIN_CHANNELS_LIST too short");
        }
        long nU = SpiceProto.getU32LE(body, 0);
        if (nU > 256 || body.length < 4 + nU * 2) {
            throw new IOException("MAIN_CHANNELS_LIST invalid count " + nU);
        }
        int n = (int) nU;
        ChannelId[] out = new ChannelId[n];
        for (int i = 0; i < n; i++) {
            out[i] = new ChannelId(body[4 + i * 2] & 0xFF, body[4 + i * 2 + 1] & 0xFF);
        }
        return out;
    }

    public void sendAttachChannels() throws IOException {
        writeMsg(SpiceProto.MSGC_MAIN_ATTACH_CHANNELS, null);
    }

    public void sendMouseModeRequest(int mode) throws IOException {
        byte[] buf = new byte[2];
        SpiceProto.putU16LE(buf, 0, mode);
        writeMsg(SpiceProto.MSGC_MAIN_MOUSE_MODE_REQUEST, buf);
    }

    public void sendAgentStart(int numTokens) throws IOException {
        byte[] buf = new byte[4];
        SpiceProto.putU32LE(buf, 0, numTokens & 0xFFFFFFFFL);
        writeMsg(SpiceProto.MSGC_MAIN_AGENT_START, buf);
    }

    public void sendAgentData(byte[] chunk) throws IOException {
        writeMsg(SpiceProto.MSGC_MAIN_AGENT_DATA, chunk);
    }

    public void sendAgentTokens(int numTokens) throws IOException {
        byte[] buf = new byte[4];
        SpiceProto.putU32LE(buf, 0, numTokens & 0xFFFFFFFFL);
        writeMsg(SpiceProto.MSGC_MAIN_AGENT_TOKEN, buf);
    }

    public void sendRecordMode(long timeMs, int mode) throws IOException {
        byte[] buf = new byte[6];
        SpiceProto.putU32LE(buf, 0, timeMs);
        SpiceProto.putU16LE(buf, 4, mode);
        writeMsg(SpiceProto.MSGC_RECORD_MODE, buf);
    }

    public void sendRecordStartMark(long timeMs) throws IOException {
        byte[] buf = new byte[4];
        SpiceProto.putU32LE(buf, 0, timeMs);
        writeMsg(SpiceProto.MSGC_RECORD_START_MARK, buf);
    }

    public void sendRecordData(long timeMs, byte[] payload, int off, int len) throws IOException {
        byte[] buf = new byte[4 + len];
        SpiceProto.putU32LE(buf, 0, timeMs);
        if (len > 0) {
            System.arraycopy(payload, off, buf, 4, len);
        }
        writeMsg(SpiceProto.MSGC_RECORD_DATA, buf);
    }

    public void sendSpiceVmcData(byte[] data, int off, int len) throws IOException {
        byte[] buf;
        if (off == 0 && data != null && len == data.length) {
            buf = data;
        } else {
            buf = new byte[len];
            if (len > 0) System.arraycopy(data, off, buf, 0, len);
        }
        writeMsg(SpiceProto.MSGC_SPICEVMC_DATA, buf);
    }

    public void sendPortEvent(int event) throws IOException {
        writeMsg(SpiceProto.MSGC_PORT_EVENT, new byte[] { (byte) (event & 0xFF) });
    }

    public void sendDisplayInit(int cacheId, long cacheSize, int glzDictId, int glzWindowSize) throws IOException {
        byte[] buf = new byte[14];
        buf[0] = (byte) (cacheId & 0xFF);
        SpiceProto.putU64LE(buf, 1, cacheSize);
        buf[9] = (byte) (glzDictId & 0xFF);
        SpiceProto.putI32LE(buf, 10, glzWindowSize);
        writeMsg(SpiceProto.MSGC_DISPLAY_INIT, buf);
    }

    public void sendPreferredCompression(int comp) throws IOException {
        writeMsg(SpiceProto.MSGC_DISPLAY_PREFERRED_COMPRESSION, new byte[] { (byte) (comp & 0xFF) });
    }

    public void sendStreamReport(byte[] report) throws IOException {
        writeMsg(SpiceProto.MSGC_DISPLAY_STREAM_REPORT, report);
    }

    /**
     * Held back until the first message of the display channel itself has come. spice-server
     * 0.15 and 0.16 can crash, and the VM with it, when the preference arrives while they still
     * set up a new client and a video is already playing.
     */
    public void sendPreferredVideoCodecs(byte[] codecs) throws IOException {
        if (codecs == null || codecs.length == 0 || codecs.length > 255) {
            throw new IllegalArgumentException("invalid video codecs array");
        }
        byte[] buf = new byte[codecs.length + 1];
        buf[0] = (byte) codecs.length;
        System.arraycopy(codecs, 0, buf, 1, codecs.length);
        synchronized (codecLock) {
            if (displayStarted) writeVideoCodecs(buf);
            else heldVideoCodecs = buf;
        }
    }

    private void writeVideoCodecs(byte[] buf) throws IOException {
        writeMsg(SpiceProto.MSGC_DISPLAY_PREFERRED_VIDEO_CODEC_TYPE, buf);
        videoCodecsSentNanos = System.nanoTime();
    }

    /** False while a stream may still be one that the server chose without the codec preference. */
    public boolean videoCodecsApplied() {
        long sent = videoCodecsSentNanos;
        return sent != 0L && System.nanoTime() - sent > 1000000000L;
    }

    private byte[] readExact(int len) throws IOException {
        byte[] buf = new byte[len];
        readExactInto(buf, 0, len);
        return buf;
    }

    /**
     * Grows with the data that arrived: a header alone cannot claim the whole size (up to 64 MiB).
     * What came in full once is trusted from then on, so big images are not copied while they grow.
     */
    private byte[] readBody(int size) throws IOException {
        try {
            byte[] buf = new byte[Math.min(size, provenBytes)];
            int got = 0;
            while (true) {
                readExactInto(buf, got, buf.length - got);
                got = buf.length;
                if (got == size) {
                    if (size > provenBytes) provenBytes = size;
                    return buf;
                }
                buf = Arrays.copyOf(buf, (int) Math.min(size, got * 4L));
            }
        } catch (OutOfMemoryError oom) {
            throw new IOException("not enough memory for a message of " + size + " bytes");
        }
    }

    private void readExactInto(byte[] dst, int off, int len) throws IOException {
        int got = 0;
        while (got < len) {
            int n = in.read(dst, off + got, len - got);
            if (n < 0) throw new EOFException("unexpected EOF from SPICE server");
            got += n;
        }
    }

    private static byte[] charsToUtf8(char[] chars) {
        if (chars == null || chars.length == 0) return new byte[0];
        java.nio.ByteBuffer bb = UTF8.encode(java.nio.CharBuffer.wrap(chars));
        byte[] out = new byte[bb.remaining()];
        bb.get(out);
        if (bb.hasArray()) {
            Arrays.fill(bb.array(), (byte) 0);
        }
        return out;
    }

    private static boolean hasNul(byte[] b) {
        for (int i = 0; i < b.length; i++) {
            if (b[i] == 0) return true;
        }
        return false;
    }

    @Override
    public void close() throws IOException {
        transport.close();
    }
}
