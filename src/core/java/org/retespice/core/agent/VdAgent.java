/* SPDX-License-Identifier: MIT */
package org.retespice.core.agent;

import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import org.retespice.core.proto.SpiceProto;

/**
 * Pure-Java SPICE vdagent wire protocol helpers (zero android.* imports).
 * Matches rubraspice/src/core/rs_vdagent.h & rs_vdagent.c.
 *
 * NOTE: Main channel carries raw VDAgentMessage bytes directly inside
 * MSG_MAIN_AGENT_DATA / MSGC_MAIN_AGENT_DATA (NO VDIChunkHeader).
 * NOTE: In VDAgentMonConfig, height comes BEFORE width!
 */
public final class VdAgent {

    private static final Charset UTF8 = Charset.forName("UTF-8");

    public static final int PROTOCOL = 1;
    public static final int HDR_SIZE = 20;
    public static final int MAX_CHUNK = 2048;
    public static final int MAX_MSG_BYTES = 16 * 1024 * 1024;
    public static final int DEFAULT_MAX_CLIPBOARD = 8 * 1024 * 1024;
    public static final int DEFAULT_RX_TOKENS = 10;
    /** Leaves room for " (1)" in the 255 bytes of a file name. */
    public static final int MAX_NAME_BYTES = 180;
    public static final int FILE_XFER_DATA_CHUNK = 4096;

    /* VDAgentMessage types */
    public static final int MOUSE_STATE = 1;
    public static final int MONITORS_CONFIG = 2;
    public static final int REPLY = 3;
    public static final int CLIPBOARD = 4;
    public static final int DISPLAY_CONFIG = 5;
    public static final int ANNOUNCE_CAPABILITIES = 6;
    public static final int CLIPBOARD_GRAB = 7;
    public static final int CLIPBOARD_REQUEST = 8;
    public static final int CLIPBOARD_RELEASE = 9;
    public static final int FILE_XFER_START = 10;
    public static final int FILE_XFER_STATUS = 11;
    public static final int FILE_XFER_DATA = 12;
    public static final int CLIENT_DISCONNECTED = 13;
    public static final int MAX_CLIPBOARD = 14;

    /* Capability bits */
    public static final int CAP_MOUSE_STATE = 0;
    public static final int CAP_MONITORS_CONFIG = 1;
    public static final int CAP_REPLY = 2;
    public static final int CAP_CLIPBOARD = 3;
    public static final int CAP_DISPLAY_CONFIG = 4;
    public static final int CAP_CLIPBOARD_BY_DEMAND = 5;
    public static final int CAP_CLIPBOARD_SELECTION = 6;
    public static final int CAP_SPARSE_MONITORS_CONFIG = 7;
    public static final int CAP_GUEST_LINEEND_LF = 8;
    public static final int CAP_GUEST_LINEEND_CRLF = 9;
    public static final int CAP_MAX_CLIPBOARD = 10;
    public static final int CAP_AUDIO_VOLUME_SYNC = 11;
    public static final int CAP_MONITORS_CONFIG_POSITION = 12;
    public static final int CAP_FILE_XFER_DISABLED = 13;
    public static final int CAP_FILE_XFER_DETAILED_ERRORS = 14;
    public static final int CAP_CLIPBOARD_NO_RELEASE_ON_REGRAB = 16;
    public static final int CAP_CLIPBOARD_GRAB_SERIAL = 17;

    /* Clipboard selections */
    public static final int CLIPBOARD_SELECTION_CLIPBOARD = 0;
    public static final int CLIPBOARD_SELECTION_PRIMARY = 1;
    public static final int CLIPBOARD_SELECTION_SECONDARY = 2;

    /* Clipboard types */
    public static final int CLIPBOARD_NONE = 0;
    public static final int CLIPBOARD_UTF8_TEXT = 1;
    public static final int CLIPBOARD_IMAGE_PNG = 2;
    public static final int CLIPBOARD_IMAGE_BMP = 3;
    public static final int CLIPBOARD_IMAGE_TIFF = 4;
    public static final int CLIPBOARD_IMAGE_JPG = 5;

    /* File transfer statuses */
    public static final int FILE_XFER_STATUS_CAN_SEND_DATA = 0;
    public static final int FILE_XFER_STATUS_CANCELLED = 1;
    public static final int FILE_XFER_STATUS_ERROR = 2;
    public static final int FILE_XFER_STATUS_SUCCESS = 3;
    public static final int FILE_XFER_STATUS_NOT_ENOUGH_SPACE = 4;
    public static final int FILE_XFER_STATUS_SESSION_LOCKED = 5;
    public static final int FILE_XFER_STATUS_AGENT_NOT_CONNECTED = 6;
    public static final int FILE_XFER_STATUS_DISABLED = 7;

    private static final String[] WIN_RESERVED = new String[] {
        "CON", "PRN", "AUX", "NUL",
        "COM0", "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
        "LPT0", "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9"
    };

    private VdAgent() {}

    public static final class AnnounceCaps {
        public final boolean request;
        public final int[] caps;

        public AnnounceCaps(boolean request, int[] caps) {
            this.request = request;
            this.caps = caps;
        }
    }

    public static final class MonitorConfig {
        public int width;
        public int height;
        public int depth;
        public int x;
        public int y;

        public MonitorConfig() {}

        public MonitorConfig(int width, int height, int depth, int x, int y) {
            this.width = width;
            this.height = height;
            this.depth = depth;
            this.x = x;
            this.y = y;
        }
    }

    public static final class ClipboardGrab {
        public final int selection;
        public final int[] types;

        public ClipboardGrab(int selection, int[] types) {
            this.selection = selection;
            this.types = types;
        }

        public boolean hasType(int type) {
            for (int i = 0; i < types.length; i++) {
                if (types[i] == type) return true;
            }
            return false;
        }
    }

    public static final class ClipboardRequest {
        public final int selection;
        public final int type;

        public ClipboardRequest(int selection, int type) {
            this.selection = selection;
            this.type = type;
        }
    }

    public static final class ClipboardData {
        public final int selection;
        public final int type;
        public final byte[] data;

        public ClipboardData(int selection, int type, byte[] data) {
            this.selection = selection;
            this.type = type;
            this.data = data;
        }
    }

    public static final class FileXferStart {
        public final int id;
        public final String rawName;
        public final String safeName;
        public final long sizeBytes;

        public FileXferStart(int id, String rawName, String safeName, long sizeBytes) {
            this.id = id;
            this.rawName = rawName;
            this.safeName = safeName;
            this.sizeBytes = sizeBytes;
        }
    }

    public static final class FileXferStatus {
        public final int id;
        public final int result;

        public FileXferStatus(int id, int result) {
            this.id = id;
            this.result = result;
        }
    }

    public static final class FileXferData {
        public final int id;
        public final byte[] data;

        public FileXferData(int id, byte[] data) {
            this.id = id;
            this.data = data;
        }
    }

    /** Streaming VDAgentMessage reassembler over raw AGENT_DATA chunks. */
    public static final class RxStream {
        private static final int START_BYTES = 65536;
        /** For everything but clipboard and file data. */
        private static final int MAX_CONTROL_BYTES = 65536;

        public interface MessageHandler {
            /** @param payload null for a clipboard over the limit of this stream; other large messages are dropped */
            void onMessage(int type, long opaque, byte[] payload);
        }

        private final int maxClipboard;

        private final byte[] hdr = new byte[HDR_SIZE];
        private int hdrPos;
        private int msgType;
        private long msgOpaque;
        private int msgSize;
        private byte[] payload;
        private int payloadPos;
        private boolean readingPayload;

        public RxStream() { this(MAX_MSG_BYTES); }

        public RxStream(int maxClipboard) { this.maxClipboard = maxClipboard; }

        public void reset() {
            hdrPos = 0;
            msgType = 0;
            msgOpaque = 0L;
            msgSize = 0;
            payload = null;
            payloadPos = 0;
            readingPayload = false;
        }

        public int feed(byte[] chunk, int off, int len, MessageHandler handler) {
            if (chunk == null || len <= 0) return 0;
            if (off < 0 || off + len > chunk.length) {
                throw new IllegalArgumentException("invalid chunk bounds");
            }
            int end = off + len;
            int pos = off;
            int dispatched = 0;
            while (pos < end) {
                if (!readingPayload) {
                    int need = HDR_SIZE - hdrPos;
                    int take = Math.min(need, end - pos);
                    System.arraycopy(chunk, pos, hdr, hdrPos, take);
                    hdrPos += take;
                    pos += take;
                    if (hdrPos == HDR_SIZE) {
                        long proto = SpiceProto.getU32LE(hdr, 0);
                        int type = SpiceProto.getI32LE(hdr, 4);
                        long opaque = SpiceProto.getU64LE(hdr, 8);
                        long sizeU = SpiceProto.getU32LE(hdr, 16);
                        hdrPos = 0;
                        if (proto != PROTOCOL) {
                            reset();
                            throw new IllegalArgumentException("invalid vdagent protocol: " + proto);
                        }
                        if (sizeU > MAX_MSG_BYTES) {
                            reset();
                            throw new IllegalArgumentException("vdagent message too large: " + sizeU);
                        }
                        msgType = type;
                        msgOpaque = opaque;
                        msgSize = (int) sizeU;
                        payloadPos = 0;
                        if (msgSize == 0) {
                            if (handler != null) {
                                handler.onMessage(msgType, msgOpaque, new byte[0]);
                            }
                            dispatched++;
                        } else {
                            boolean skip = type == CLIPBOARD ? msgSize > maxClipboard
                                    : type != FILE_XFER_DATA && msgSize > MAX_CONTROL_BYTES;
                            payload = skip ? null : new byte[Math.min(msgSize, START_BYTES)];
                            readingPayload = true;
                        }
                    }
                } else {
                    int need = msgSize - payloadPos;
                    int take = Math.min(need, end - pos);
                    if (payload != null) {
                        if (payloadPos + take > payload.length) {
                            // Grows with the data that arrived, not with what the header promises.
                            payload = Arrays.copyOf(payload,
                                    (int) Math.min(msgSize, Math.max(payload.length * 4L, payloadPos + take)));
                        }
                        System.arraycopy(chunk, pos, payload, payloadPos, take);
                    }
                    payloadPos += take;
                    pos += take;
                    if (payloadPos == msgSize) {
                        byte[] done = payload;
                        int t = msgType;
                        long op = msgOpaque;
                        payload = null;
                        payloadPos = 0;
                        readingPayload = false;
                        if (done == null && t != CLIPBOARD) continue;
                        if (handler != null) {
                            handler.onMessage(t, op, done);
                        }
                        dispatched++;
                    }
                }
            }
            return dispatched;
        }
    }

    public static byte[] packMessage(int type, long opaque, byte[] payload) {
        int len = payload == null ? 0 : payload.length;
        if (len > MAX_MSG_BYTES) {
            throw new IllegalArgumentException("vdagent payload too large: " + len);
        }
        byte[] out = new byte[HDR_SIZE + len];
        SpiceProto.putU32LE(out, 0, PROTOCOL);
        SpiceProto.putI32LE(out, 4, type);
        SpiceProto.putU64LE(out, 8, opaque);
        SpiceProto.putU32LE(out, 16, len & 0xFFFFFFFFL);
        if (len > 0) {
            System.arraycopy(payload, 0, out, HDR_SIZE, len);
        }
        return out;
    }

    public static List<byte[]> packAndChunk(int type, long opaque, byte[] payload) {
        byte[] full = packMessage(type, opaque, payload);
        List<byte[]> chunks = new ArrayList<byte[]>((full.length + MAX_CHUNK - 1) / MAX_CHUNK);
        int pos = 0;
        while (pos < full.length) {
            int n = Math.min(MAX_CHUNK, full.length - pos);
            chunks.add(Arrays.copyOfRange(full, pos, pos + n));
            pos += n;
        }
        return chunks;
    }

    public static int clientCapsWord(boolean fileXferEnabled) {
        int caps = (1 << CAP_MONITORS_CONFIG)
                | (1 << CAP_REPLY)
                | (1 << CAP_CLIPBOARD_BY_DEMAND)
                | (1 << CAP_CLIPBOARD_SELECTION)
                | (1 << CAP_SPARSE_MONITORS_CONFIG)
                | (1 << CAP_GUEST_LINEEND_LF)
                | (1 << CAP_MAX_CLIPBOARD)
                | (1 << CAP_MONITORS_CONFIG_POSITION)
                | (1 << CAP_CLIPBOARD_NO_RELEASE_ON_REGRAB);
        if (!fileXferEnabled) {
            caps |= (1 << CAP_FILE_XFER_DISABLED);
        }
        return caps;
    }

    public static boolean hasCap(int[] caps, int bit) {
        if (caps == null || bit < 0) return false;
        int word = bit / 32;
        if (word >= caps.length) return false;
        return (caps[word] & (1 << (bit % 32))) != 0;
    }

    public static byte[] encodeAnnounceCaps(boolean request, int[] capsWords) {
        int n = capsWords == null ? 0 : capsWords.length;
        byte[] out = new byte[4 + n * 4];
        SpiceProto.putU32LE(out, 0, request ? 1L : 0L);
        for (int i = 0; i < n; i++) {
            SpiceProto.putI32LE(out, 4 + i * 4, capsWords[i]);
        }
        return out;
    }

    public static AnnounceCaps parseAnnounceCaps(byte[] payload) {
        if (payload == null || payload.length < 4) {
            throw new IllegalArgumentException("ANNOUNCE_CAPABILITIES too short");
        }
        boolean req = SpiceProto.getU32LE(payload, 0) != 0L;
        int words = (payload.length - 4) / 4;
        int[] caps = new int[words];
        for (int i = 0; i < words; i++) {
            caps[i] = SpiceProto.getI32LE(payload, 4 + i * 4);
        }
        return new AnnounceCaps(req, caps);
    }

    public static byte[] encodeMaxClipboard(int maxBytes) {
        byte[] out = new byte[4];
        SpiceProto.putI32LE(out, 0, maxBytes);
        return out;
    }

    public static byte[] encodeMonitorsConfig(int flags, MonitorConfig[] monitors) {
        int n = monitors == null ? 0 : monitors.length;
        byte[] out = new byte[8 + n * 20];
        SpiceProto.putU32LE(out, 0, n & 0xFFFFFFFFL);
        SpiceProto.putI32LE(out, 4, flags);
        for (int i = 0; i < n; i++) {
            MonitorConfig m = monitors[i];
            int p = 8 + i * 20;
            /* SPICE wire order: height BEFORE width! */
            SpiceProto.putU32LE(out, p + 0, m.height & 0xFFFFFFFFL);
            SpiceProto.putU32LE(out, p + 4, m.width & 0xFFFFFFFFL);
            SpiceProto.putU32LE(out, p + 8, m.depth & 0xFFFFFFFFL);
            SpiceProto.putI32LE(out, p + 12, m.x);
            SpiceProto.putI32LE(out, p + 16, m.y);
        }
        return out;
    }

    public static byte[] encodeSingleMonitor(int width, int height) {
        return encodeMonitorsConfig(0, new MonitorConfig[] {
            new MonitorConfig(width, height, 32, 0, 0)
        });
    }

    public static MonitorConfig[] parseMonitorsConfig(byte[] payload) {
        if (payload == null || payload.length < 8) {
            throw new IllegalArgumentException("MONITORS_CONFIG too short");
        }
        long nU = SpiceProto.getU32LE(payload, 0);
        if (nU > 64 || payload.length < 8 + nU * 20L) {
            throw new IllegalArgumentException("MONITORS_CONFIG invalid count: " + nU);
        }
        int n = (int) nU;
        MonitorConfig[] out = new MonitorConfig[n];
        for (int i = 0; i < n; i++) {
            int p = 8 + i * 20;
            int h = (int) SpiceProto.getU32LE(payload, p + 0);
            int w = (int) SpiceProto.getU32LE(payload, p + 4);
            int depth = (int) SpiceProto.getU32LE(payload, p + 8);
            int x = SpiceProto.getI32LE(payload, p + 12);
            int y = SpiceProto.getI32LE(payload, p + 16);
            out[i] = new MonitorConfig(w, h, depth, x, y);
        }
        return out;
    }

    public static byte[] encodeClipboardGrab(boolean hasSelection, int selection, int[] types) {
        int n = types == null ? 0 : types.length;
        int off = hasSelection ? 4 : 0;
        byte[] out = new byte[off + n * 4];
        if (hasSelection) {
            out[0] = (byte) (selection & 0xFF);
        }
        for (int i = 0; i < n; i++) {
            SpiceProto.putI32LE(out, off + i * 4, types[i]);
        }
        return out;
    }

    public static ClipboardGrab parseClipboardGrab(boolean hasSelection, byte[] payload) {
        if (payload == null) throw new IllegalArgumentException("CLIPBOARD_GRAB null");
        int off = hasSelection ? 4 : 0;
        if (payload.length < off) throw new IllegalArgumentException("CLIPBOARD_GRAB too short");
        int sel = hasSelection ? (payload[0] & 0xFF) : CLIPBOARD_SELECTION_CLIPBOARD;
        int n = (payload.length - off) / 4;
        int[] types = new int[n];
        for (int i = 0; i < n; i++) {
            types[i] = SpiceProto.getI32LE(payload, off + i * 4);
        }
        return new ClipboardGrab(sel, types);
    }

    public static byte[] encodeClipboardRequest(boolean hasSelection, int selection, int type) {
        int off = hasSelection ? 4 : 0;
        byte[] out = new byte[off + 4];
        if (hasSelection) {
            out[0] = (byte) (selection & 0xFF);
        }
        SpiceProto.putI32LE(out, off, type);
        return out;
    }

    public static ClipboardRequest parseClipboardRequest(boolean hasSelection, byte[] payload) {
        if (payload == null) throw new IllegalArgumentException("CLIPBOARD_REQUEST null");
        int off = hasSelection ? 4 : 0;
        if (payload.length < off + 4) throw new IllegalArgumentException("CLIPBOARD_REQUEST too short");
        int sel = hasSelection ? (payload[0] & 0xFF) : CLIPBOARD_SELECTION_CLIPBOARD;
        int type = SpiceProto.getI32LE(payload, off);
        return new ClipboardRequest(sel, type);
    }

    public static byte[] encodeClipboardRelease(boolean hasSelection, int selection) {
        if (!hasSelection) return new byte[0];
        return new byte[] { (byte) (selection & 0xFF), 0, 0, 0 };
    }

    public static int parseClipboardRelease(boolean hasSelection, byte[] payload) {
        if (!hasSelection) return CLIPBOARD_SELECTION_CLIPBOARD;
        if (payload == null || payload.length < 1) return CLIPBOARD_SELECTION_CLIPBOARD;
        return payload[0] & 0xFF;
    }

    public static byte[] encodeClipboardData(boolean hasSelection, int selection, int type, byte[] data) {
        int off = hasSelection ? 4 : 0;
        int dlen = data == null ? 0 : data.length;
        byte[] out = new byte[off + 4 + dlen];
        if (hasSelection) {
            out[0] = (byte) (selection & 0xFF);
        }
        SpiceProto.putI32LE(out, off, type);
        if (dlen > 0) {
            System.arraycopy(data, 0, out, off + 4, dlen);
        }
        return out;
    }

    public static ClipboardData parseClipboardData(boolean hasSelection, byte[] payload) {
        if (payload == null) throw new IllegalArgumentException("CLIPBOARD_DATA null");
        int off = hasSelection ? 4 : 0;
        if (payload.length < off + 4) throw new IllegalArgumentException("CLIPBOARD_DATA too short");
        int sel = hasSelection ? (payload[0] & 0xFF) : CLIPBOARD_SELECTION_CLIPBOARD;
        int type = SpiceProto.getI32LE(payload, off);
        int dlen = payload.length - off - 4;
        byte[] data = dlen > 0 ? Arrays.copyOfRange(payload, off + 4, payload.length) : new byte[0];
        return new ClipboardData(sel, type, data);
    }

    public static String normalizeLineEndings(String text, boolean toCrlf) {
        if (text == null || text.length() == 0) return "";
        StringBuilder sb = new StringBuilder(text.length());
        int n = text.length();
        for (int i = 0; i < n; i++) {
            char c = text.charAt(i);
            if (c == '\0') continue;
            if (c == '\r') {
                if (i + 1 < n && text.charAt(i + 1) == '\n') {
                    i++;
                }
                if (toCrlf) sb.append("\r\n");
                else sb.append('\n');
            } else if (c == '\n') {
                if (toCrlf) sb.append("\r\n");
                else sb.append('\n');
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    public static String decodeUtf8Clipboard(byte[] data) {
        if (data == null || data.length == 0) return "";
        int end = data.length;
        while (end > 0 && data[end - 1] == 0) {
            end--;
        }
        if (end == 0) return "";
        String s = new String(data, 0, end, UTF8);
        return normalizeLineEndings(s, false);
    }

    public static String sanitizeFilename(String raw) {
        if (raw == null) return "download.bin";
        int cut = Math.max(raw.lastIndexOf('/'), raw.lastIndexOf('\\'));
        String base = cut >= 0 ? raw.substring(cut + 1) : raw;

        StringBuilder sb = new StringBuilder(base.length());
        for (int i = 0; i < base.length(); i++) {
            char c = base.charAt(i);
            if (c < 0x20 || c == 0x7F) continue;
            if (isBidiControl(c)) continue;
            if (c == '<' || c == '>' || c == ':' || c == '"'
                    || c == '/' || c == '\\' || c == '|' || c == '?' || c == '*') {
                continue;
            }
            sb.append(c);
        }

        int start = 0;
        int end = sb.length();
        while (start < end && sb.charAt(start) == ' ') start++;
        while (end > start && (sb.charAt(end - 1) == ' ' || sb.charAt(end - 1) == '.')) end--;
        String clean = sb.toString().substring(start, end);

        if (clean.length() == 0 || ".".equals(clean) || "..".equals(clean)) {
            return "download.bin";
        }

        int dot = clean.indexOf('.');
        String stem = dot >= 0 ? clean.substring(0, dot) : clean;
        String upper = stem.toUpperCase(Locale.US);
        for (int i = 0; i < WIN_RESERVED.length; i++) {
            if (WIN_RESERVED[i].equals(upper)) {
                clean = "_" + clean;
                break;
            }
        }

        int dotAt = clean.lastIndexOf('.');
        String ext = dotAt > 0 && clean.length() - dotAt <= 16 ? clean.substring(dotAt) : "";
        String head = clean.substring(0, clean.length() - ext.length());
        return cutUtf8(head, MAX_NAME_BYTES - ext.getBytes(UTF8).length) + ext;
    }

    /** Cuts between characters. File systems count bytes, and a Hangul syllable takes three. */
    private static String cutUtf8(String s, int maxBytes) {
        int bytes = 0;
        int i = 0;
        while (i < s.length()) {
            int cp = s.codePointAt(i);
            bytes += cp < 0x80 ? 1 : cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
            if (bytes > maxBytes) break;
            i += Character.charCount(cp);
        }
        return s.substring(0, i);
    }

    private static boolean isBidiControl(char c) {
        return c == 0x061C
                || c == 0x200E || c == 0x200F
                || (c >= 0x202A && c <= 0x202E)
                || (c >= 0x2066 && c <= 0x2069);
    }

    public static byte[] encodeFileXferStart(int id, String filename, long sizeBytes) {
        String safe = sanitizeFilename(filename);
        String meta = "[vdagent-file-xfer]\nname=" + safe + "\nsize=" + Math.max(0L, sizeBytes) + "\n";
        byte[] metaBytes = meta.getBytes(UTF8);
        byte[] out = new byte[4 + metaBytes.length];
        SpiceProto.putI32LE(out, 0, id);
        System.arraycopy(metaBytes, 0, out, 4, metaBytes.length);
        return out;
    }

    public static FileXferStart parseFileXferStart(byte[] payload) {
        if (payload == null || payload.length < 4) return null;
        int id = SpiceProto.getI32LE(payload, 0);
        String text = new String(payload, 4, payload.length - 4, UTF8);
        String[] lines = text.split("\n");
        boolean sawHeader = false;
        String rawName = null;
        long size = -1L;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.endsWith("\r")) line = line.substring(0, line.length() - 1);
            if ("[vdagent-file-xfer]".equals(line)) {
                sawHeader = true;
            } else if (line.startsWith("name=")) {
                rawName = line.substring(5);
            } else if (line.startsWith("size=")) {
                try {
                    size = Long.parseLong(line.substring(5).trim());
                } catch (NumberFormatException ex) {
                    return null;
                }
            }
        }
        if (!sawHeader || rawName == null || size < 0L) return null;
        return new FileXferStart(id, rawName, sanitizeFilename(rawName), size);
    }

    public static byte[] encodeFileXferStatus(int id, int result) {
        byte[] out = new byte[8];
        SpiceProto.putI32LE(out, 0, id);
        SpiceProto.putI32LE(out, 4, result);
        return out;
    }

    public static FileXferStatus parseFileXferStatus(byte[] payload) {
        if (payload == null || payload.length < 8) {
            throw new IllegalArgumentException("FILE_XFER_STATUS too short");
        }
        return new FileXferStatus(SpiceProto.getI32LE(payload, 0), SpiceProto.getI32LE(payload, 4));
    }

    public static byte[] encodeFileXferData(int id, byte[] data, int off, int len) {
        if (len < 0) throw new IllegalArgumentException("negative data len");
        if (len > 0 && (data == null || off < 0 || off + len > data.length)) {
            throw new IllegalArgumentException("invalid data bounds");
        }
        byte[] out = new byte[12 + len];
        SpiceProto.putI32LE(out, 0, id);
        SpiceProto.putU64LE(out, 4, len);
        if (len > 0) {
            System.arraycopy(data, off, out, 12, len);
        }
        return out;
    }

    public static FileXferData parseFileXferData(byte[] payload) {
        if (payload == null || payload.length < 12) {
            throw new IllegalArgumentException("FILE_XFER_DATA too short");
        }
        int id = SpiceProto.getI32LE(payload, 0);
        long sz = SpiceProto.getU64LE(payload, 4);
        if (sz < 0L || sz > payload.length - 12L) {
            throw new IllegalArgumentException("FILE_XFER_DATA size mismatch: " + sz);
        }
        int len = (int) sz;
        byte[] data = len > 0 ? Arrays.copyOfRange(payload, 12, 12 + len) : new byte[0];
        return new FileXferData(id, data);
    }

    public static String statusName(int status) {
        switch (status) {
            case FILE_XFER_STATUS_CAN_SEND_DATA: return "CAN_SEND_DATA";
            case FILE_XFER_STATUS_CANCELLED: return "CANCELLED";
            case FILE_XFER_STATUS_ERROR: return "ERROR";
            case FILE_XFER_STATUS_SUCCESS: return "SUCCESS";
            case FILE_XFER_STATUS_NOT_ENOUGH_SPACE: return "NOT_ENOUGH_SPACE";
            case FILE_XFER_STATUS_SESSION_LOCKED: return "SESSION_LOCKED";
            case FILE_XFER_STATUS_AGENT_NOT_CONNECTED: return "AGENT_NOT_CONNECTED";
            case FILE_XFER_STATUS_DISABLED: return "DISABLED";
            default: return "STATUS(" + status + ")";
        }
    }
}
