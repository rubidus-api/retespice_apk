/* SPDX-License-Identifier: MIT */
package org.retespice.core.webdav;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.Charset;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

import org.retespice.core.Quiet;
import org.retespice.core.proto.SpiceProto;

/**
 * Pure-Java in-process WebDAV server over SPICE Port/WebDAV mux (CH_WEBDAV = 11).
 * Zero android.* imports; matches rubraspice/src/core/rs_webdav.h & rs_webdav.c.
 */
public final class WebDavServer {

    private static final Charset UTF8 = Charset.forName("UTF-8");

    public static final String PORT_NAME = "org.spice-space.webdav.0";
    public static final int MUX_HDR_BYTES = 10;
    public static final int MUX_MAX_PAYLOAD = 65535;
    public static final int TX_CHUNK = 32768;
    public static final int MAX_CLIENTS = 8;
    private static final int MAX_DRAINING = 32;
    public static final int HDR_MAX = 16384;
    public static final int LIST_CAP = 4096;
    public static final long MAX_PUT_BYTES = 128L * 1024L * 1024L;

    public enum ShareState {
        OFF,
        WAITING,
        ACTIVE_RO,
        ACTIVE_RW
    }

    public static ShareState shareState(boolean cfgEnabled, String cfgDir, boolean connected, boolean activeReadonly) {
        if (connected) {
            return activeReadonly ? ShareState.ACTIVE_RO : ShareState.ACTIVE_RW;
        }
        if (cfgEnabled && cfgDir != null && cfgDir.trim().length() > 0) {
            return ShareState.WAITING;
        }
        return ShareState.OFF;
    }

    public static final class PortInit {
        public final String name;
        public final boolean opened;

        public PortInit(String name, boolean opened) {
            this.name = name;
            this.opened = opened;
        }
    }

    public static PortInit parsePortInit(byte[] body) {
        if (body == null || body.length < 9) {
            throw new IllegalArgumentException("PORT_INIT too short");
        }
        long nameSize = SpiceProto.getU32LE(body, 0);
        long offset = SpiceProto.getU32LE(body, 4);
        boolean opened = (body[8] != 0);
        if (nameSize == 0L) {
            return new PortInit("", opened);
        }
        if (offset < 9L || offset > body.length || nameSize > body.length - offset) {
            throw new IllegalArgumentException("PORT_INIT out of bounds");
        }
        int end = (int) (offset + nameSize);
        int start = (int) offset;
        while (end > start && body[end - 1] == 0) {
            end--;
        }
        return new PortInit(new String(body, start, end - start, UTF8), opened);
    }

    public interface FrameCallback {
        void onFrame(long clientId, byte[] payload, int len) throws IOException;
    }

    public interface TxCallback {
        void onTxMuxFrame(byte[] muxFrame) throws IOException;
    }

    /** Streaming 10-byte mux header (clientId i64 LE + size u16 LE) demuxer. */
    public static final class MuxDemux {
        private final byte[] hdr = new byte[MUX_HDR_BYTES];
        private int hdrHave;
        private long curClientId;
        private int expectedSize;
        private final byte[] payload = new byte[MUX_MAX_PAYLOAD];
        private int payloadHave;

        public void reset() {
            hdrHave = 0;
            curClientId = 0L;
            expectedSize = 0;
            payloadHave = 0;
        }

        public void feed(byte[] chunk, int off, int len, FrameCallback cb) throws IOException {
            if (chunk == null || len <= 0) return;
            int pos = off;
            int end = off + len;
            while (pos < end) {
                if (hdrHave < MUX_HDR_BYTES) {
                    int take = Math.min(MUX_HDR_BYTES - hdrHave, end - pos);
                    System.arraycopy(chunk, pos, hdr, hdrHave, take);
                    hdrHave += take;
                    pos += take;
                    if (hdrHave < MUX_HDR_BYTES) break;
                    curClientId = SpiceProto.getU64LE(hdr, 0);
                    expectedSize = SpiceProto.getU16LE(hdr, 8);
                    payloadHave = 0;
                    if (expectedSize == 0) {
                        hdrHave = 0;
                        long cid = curClientId;
                        curClientId = 0L;
                        if (cb != null) cb.onFrame(cid, payload, 0);
                        continue;
                    }
                }
                int take = Math.min(expectedSize - payloadHave, end - pos);
                if (take > 0) {
                    System.arraycopy(chunk, pos, payload, payloadHave, take);
                    payloadHave += take;
                    pos += take;
                }
                if (payloadHave == expectedSize) {
                    long cid = curClientId;
                    int sz = expectedSize;
                    hdrHave = 0;
                    curClientId = 0L;
                    expectedSize = 0;
                    payloadHave = 0;
                    if (cb != null) cb.onFrame(cid, payload, sz);
                }
            }
        }
    }

    public static byte[] encodeMuxFrame(long clientId, byte[] payload, int off, int len) {
        if (len < 0 || len > MUX_MAX_PAYLOAD) {
            throw new IllegalArgumentException("invalid mux payload len: " + len);
        }
        byte[] out = new byte[MUX_HDR_BYTES + len];
        SpiceProto.putU64LE(out, 0, clientId);
        SpiceProto.putU16LE(out, 8, len);
        if (len > 0) {
            System.arraycopy(payload, off, out, MUX_HDR_BYTES, len);
        }
        return out;
    }

    private static int hexVal(char ch) {
        if (ch >= '0' && ch <= '9') return ch - '0';
        if (ch >= 'a' && ch <= 'f') return 10 + (ch - 'a');
        if (ch >= 'A' && ch <= 'F') return 10 + (ch - 'A');
        return -1;
    }

    private static boolean isWindowsReserved(String seg) {
        int dot = seg.indexOf('.');
        String base = dot >= 0 ? seg.substring(0, dot) : seg;
        int end = base.length();
        while (end > 0 && base.charAt(end - 1) == ' ') end--;
        String up = base.substring(0, end).toUpperCase(Locale.US);
        if ("CON".equals(up) || "PRN".equals(up) || "AUX".equals(up) || "NUL".equals(up)) return true;
        if (up.length() == 4 && (up.startsWith("COM") || up.startsWith("LPT"))) {
            char d = up.charAt(3);
            return d >= '0' && d <= '9';
        }
        return false;
    }

    public static String normalizePath(String uriPath) {
        if (uriPath == null) throw new IllegalArgumentException("null path");
        int rawEnd = 0;
        while (rawEnd < uriPath.length()) {
            char ch = uriPath.charAt(rawEnd);
            if (ch == '?' || ch == '#') break;
            if (ch == '\\') throw new SecurityException("backslash forbidden");
            rawEnd++;
            if (rawEnd > 2048) throw new IllegalArgumentException("path too long");
        }
        byte[] raw = uriPath.substring(0, rawEnd).getBytes(UTF8);
        ByteArrayOutputStream decBytes = new ByteArrayOutputStream(raw.length);
        for (int i = 0; i < raw.length; i++) {
            int b = raw[i] & 0xFF;
            if (b == '%') {
                if (i + 2 >= raw.length) throw new IllegalArgumentException("truncated percent escape");
                int hi = hexVal((char) (raw[i + 1] & 0xFF));
                int lo = hexVal((char) (raw[i + 2] & 0xFF));
                if (hi < 0 || lo < 0) throw new IllegalArgumentException("invalid percent escape");
                b = (hi << 4) | lo;
                i += 2;
            }
            if (b < 0x20 || b == 0x7F || b == '\\') {
                throw new SecurityException("forbidden char in path");
            }
            decBytes.write(b);
        }
        String decoded = new String(decBytes.toByteArray(), UTF8);
        StringBuilder out = new StringBuilder();
        int pos = 0;
        int dlen = decoded.length();
        while (pos < dlen) {
            while (pos < dlen && decoded.charAt(pos) == '/') pos++;
            if (pos >= dlen) break;
            int start = pos;
            while (pos < dlen && decoded.charAt(pos) != '/') pos++;
            String seg = decoded.substring(start, pos);
            if (".".equals(seg)) continue;
            if ("..".equals(seg)) throw new SecurityException("path traversal forbidden");
            for (int k = 0; k < seg.length(); k++) {
                char sc = seg.charAt(k);
                if (sc == ':' || sc == '*' || sc == '?' || sc == '"'
                        || sc == '<' || sc == '>' || sc == '|') {
                    throw new SecurityException("illegal filename character");
                }
            }
            char last = seg.charAt(seg.length() - 1);
            if (last == '.' || last == ' ') {
                throw new SecurityException("trailing dot or space forbidden");
            }
            if (isWindowsReserved(seg)) {
                throw new SecurityException("reserved device name forbidden");
            }
            if (out.length() > 0) out.append('/');
            out.append(seg);
        }
        return out.toString();
    }

    public static String extractDestPath(String destHeader) {
        if (destHeader == null) throw new IllegalArgumentException("null Destination");
        String p = destHeader.trim();
        String low = p.toLowerCase(Locale.US);
        if (low.startsWith("http://") || low.startsWith("https://")) {
            int start = low.startsWith("https://") ? 8 : 7;
            int slash = p.indexOf('/', start);
            p = slash >= 0 ? p.substring(slash) : "/";
        }
        return normalizePath(p);
    }

    public static String xmlEscape(String src) {
        if (src == null) return "";
        StringBuilder sb = new StringBuilder(src.length());
        for (int i = 0; i < src.length(); i++) {
            char c = src.charAt(i);
            if (c == '&') sb.append("&amp;");
            else if (c == '<') sb.append("&lt;");
            else if (c == '>') sb.append("&gt;");
            else if (c == '"') sb.append("&quot;");
            else if (c == '\'') sb.append("&apos;");
            else if (Character.isHighSurrogate(c) && i + 1 < src.length() && Character.isLowSurrogate(src.charAt(i + 1))) {
                sb.append(c).append(src.charAt(++i));
            } else if (c < 0x20 && c != '\t' && c != '\n' && c != '\r' || Character.isHighSurrogate(c) || Character.isLowSurrogate(c) || c >= 0xFFFE) {
                sb.append('\uFFFD'); // not allowed in XML; one such name would hide the whole folder
            } else sb.append(c);
        }
        return sb.toString();
    }

    public static String uriEncodePath(String relPath, boolean isDir) {
        StringBuilder sb = new StringBuilder();
        sb.append('/');
        if (relPath != null && relPath.length() > 0) {
            byte[] utf = relPath.getBytes(UTF8);
            for (int i = 0; i < utf.length; i++) {
                int b = utf[i] & 0xFF;
                boolean safe = (b >= 'A' && b <= 'Z') || (b >= 'a' && b <= 'z')
                        || (b >= '0' && b <= '9')
                        || b == '-' || b == '_' || b == '.' || b == '~' || b == '/';
                if (safe) {
                    sb.append((char) b);
                } else {
                    sb.append('%');
                    sb.append(HEX_UP[(b >>> 4) & 0xF]);
                    sb.append(HEX_UP[b & 0xF]);
                }
            }
            if (isDir && sb.charAt(sb.length() - 1) != '/') {
                sb.append('/');
            }
        }
        return sb.toString();
    }

    private static final char[] HEX_UP = "0123456789ABCDEF".toCharArray();

    public static String formatHttpDate(long unixSeconds) {
        SimpleDateFormat sdf = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US);
        sdf.setTimeZone(TimeZone.getTimeZone("GMT"));
        return sdf.format(new Date(unixSeconds * 1000L));
    }

    public static final class Entry {
        public final String name;
        public final boolean isDir;
        public final long size;
        public final long mtimeUnix;

        public Entry(String name, boolean isDir, long size, long mtimeUnix) {
            this.name = name;
            this.isDir = isDir;
            this.size = size;
            this.mtimeUnix = mtimeUnix;
        }
    }

    public static final class FsException extends IOException {
        public final int status;

        public FsException(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    public interface WriteHandle {
        void write(byte[] data, int off, int len) throws IOException;
        void close(boolean commit) throws IOException;
    }

    public interface FsBackend {
        Entry stat(String relPath) throws IOException;
        List<Entry> listDir(String relPath, int cap) throws IOException;
        int readRange(String relPath, long offset, byte[] buf, int off, int want) throws IOException;
        WriteHandle openWrite(String relPath, boolean[] outExisted) throws IOException;
        void mkdir(String relPath) throws IOException;
        void remove(String relPath) throws IOException;
        void move(String srcRel, String dstRel, boolean overwrite) throws IOException;
        void copy(String srcRel, String dstRel, boolean overwrite) throws IOException;
    }

    /** Sandboxed local directory backend verifying canonical paths remain inside rootDir. */
    public static final class LocalFileBackend implements FsBackend {
        private static final String TMP_PREFIX = ".retespice-tmp-";
        /** Holds what is being replaced. Not hidden or cleaned up: after a crash it is the only copy. */
        private static final String OLD_PREFIX = ".retespice-old-";

        private final File rootDir;
        private final String rootCanon;
        private Boolean ignoresCase;

        public LocalFileBackend(File rootDir) throws IOException {
            if (rootDir == null) throw new IllegalArgumentException("rootDir required");
            if (!rootDir.exists() && !rootDir.mkdirs()) {
                throw new IOException("cannot create shared dir: " + rootDir);
            }
            this.rootDir = rootDir.getCanonicalFile();
            this.rootCanon = this.rootDir.getPath();
        }

        public File rootDir() {
            return rootDir;
        }

        private File resolve(String relPath) throws IOException {
            File cand = (relPath == null || relPath.length() == 0)
                    ? rootDir
                    : new File(rootDir, relPath.replace('/', File.separatorChar));
            String cPath = cand.getCanonicalPath();
            String prefix = rootCanon.endsWith(File.separator) ? rootCanon : (rootCanon + File.separator);
            if (!cPath.equals(rootCanon) && !cPath.startsWith(prefix)) {
                throw new FsException(403, "path escapes shared root");
            }
            return new File(cPath);
        }

        /** Like resolve, but a symbolic link in the last place stays the link itself. */
        private File resolveEntry(String relPath) throws IOException {
            int slash = relPath.lastIndexOf('/');
            return new File(resolve(slash < 0 ? "" : relPath.substring(0, slash)), relPath.substring(slash + 1));
        }

        private static boolean isLink(File f) throws IOException {
            File real = new File(f.getParentFile().getCanonicalFile(), f.getName());
            return !real.getCanonicalFile().equals(real.getAbsoluteFile());
        }

        private static File sibling(File f, String prefix) {
            return new File(f.getParentFile(), prefix + System.nanoTime());
        }

        /** Shared storage of Android treats "A" and "a" as one name. */
        private boolean ignoresCase(File dir) throws IOException {
            if (ignoresCase == null) {
                File probe = sibling(new File(dir, "x"), TMP_PREFIX + "a");
                if (!probe.createNewFile()) throw new FsException(500, "cannot write to the folder");
                try {
                    ignoresCase = Boolean.valueOf(new File(dir, probe.getName().toUpperCase(Locale.US)).exists());
                } finally {
                    probe.delete();
                }
            }
            return ignoresCase.booleanValue();
        }

        /** True when one path is the other or lies inside it. */
        public static boolean overlaps(String a, String b, boolean ignoreCase) {
            String x = a + File.separator;
            String y = b + File.separator;
            return x.regionMatches(ignoreCase, 0, y, 0, Math.min(x.length(), y.length()));
        }

        private static Entry toEntry(String name, File f) {
            boolean dir = f.isDirectory();
            return new Entry(name, dir, dir ? 0L : f.length(), f.lastModified() / 1000L);
        }

        @Override
        public Entry stat(String relPath) throws IOException {
            File f = resolve(relPath);
            if (!f.exists()) throw new FsException(404, "not found");
            String name = (relPath == null || relPath.length() == 0) ? "" : f.getName();
            return toEntry(name, f);
        }

        @Override
        public List<Entry> listDir(String relPath, int cap) throws IOException {
            File dir = resolve(relPath);
            if (!dir.exists()) throw new FsException(404, "not found");
            if (!dir.isDirectory()) throw new FsException(405, "not a directory");
            File[] files = dir.listFiles();
            List<Entry> out = new ArrayList<Entry>();
            if (files == null) return out;
            Arrays.sort(files);
            for (int i = 0; i < files.length && out.size() < cap; i++) {
                String n = files[i].getName();
                if (n.startsWith(TMP_PREFIX)) continue;
                out.add(toEntry(n, files[i]));
            }
            return out;
        }

        @Override
        public int readRange(String relPath, long offset, byte[] buf, int off, int want) throws IOException {
            File f = resolve(relPath);
            if (!f.exists()) throw new FsException(404, "not found");
            if (f.isDirectory()) throw new FsException(405, "is a directory");
            RandomAccessFile raf = null;
            try {
                raf = new RandomAccessFile(f, "r");
                raf.seek(offset);
                int n = raf.read(buf, off, want);
                return n < 0 ? 0 : n;
            } finally {
                Quiet.close(raf);
            }
        }

        @Override
        public WriteHandle openWrite(String relPath, boolean[] outExisted) throws IOException {
            final File dst = resolve(relPath);
            if (dst.isDirectory()) throw new FsException(405, "target is directory");
            File parent = dst.getParentFile();
            if (parent == null || !parent.exists() || !parent.isDirectory()) {
                throw new FsException(409, "parent directory missing");
            }
            if (outExisted != null && outExisted.length > 0) {
                outExisted[0] = dst.exists();
            }
            final File tmp = sibling(dst, TMP_PREFIX);
            final FileOutputStream fos = new FileOutputStream(tmp);
            return new WriteHandle() {
                private boolean closed;
                @Override public void write(byte[] data, int off, int len) throws IOException {
                    fos.write(data, off, len);
                }
                @Override public void close(boolean commit) throws IOException {
                    if (closed) return;
                    closed = true;
                    boolean ok = false;
                    try {
                        fos.close();
                        if (commit) {
                            if (dst.isDirectory()) throw new FsException(405, "target is directory");
                            replace(tmp, dst);
                            ok = true;
                        }
                    } finally {
                        if (!ok) tmp.delete();
                    }
                }
            };
        }

        @Override
        public void mkdir(String relPath) throws IOException {
            File f = resolve(relPath);
            if (f.exists()) throw new FsException(405, "already exists");
            File parent = f.getParentFile();
            if (parent == null || !parent.exists()) throw new FsException(409, "parent missing");
            if (!f.mkdir()) throw new FsException(500, "mkdir failed");
        }

        @Override
        public void remove(String relPath) throws IOException {
            File f = resolveEntry(relPath);
            if (!f.exists() && !isLink(f)) throw new FsException(404, "not found");
            if (!deleteRecursive(f)) throw new FsException(500, "delete failed");
        }

        @Override
        public void move(String srcRel, String dstRel, boolean overwrite) throws IOException {
            File src = resolveEntry(srcRel);
            File dst = resolveEntry(dstRel);
            if (!src.exists()) throw new FsException(404, "source not found");
            if (!src.getName().equals(dst.getName()) && src.getName().equalsIgnoreCase(dst.getName())
                    && src.getParentFile().equals(dst.getParentFile()) && ignoresCase(dst.getParentFile())) {
                /* One file, new spelling. Renaming it directly reports success and does nothing. */
                File via = sibling(dst, OLD_PREFIX);
                if (!src.renameTo(via)) throw new FsException(500, "rename failed");
                if (!via.renameTo(dst)) {
                    via.renameTo(src);
                    throw new FsException(500, "rename failed");
                }
                return;
            }
            checkTarget(src, dst, overwrite);
            if (replaceByRename(src, dst)) return;
            File tmp = sibling(dst, TMP_PREFIX);
            copyInto(src, tmp, dst);
            if (!deleteRecursive(src)) throw new FsException(500, "copied, but the source could not be deleted");
        }

        @Override
        public void copy(String srcRel, String dstRel, boolean overwrite) throws IOException {
            File src = resolve(srcRel);
            File dst = resolveEntry(dstRel);
            if (!src.exists()) throw new FsException(404, "source not found");
            checkTarget(src, dst, overwrite);
            copyInto(src, sibling(dst, TMP_PREFIX), dst);
        }

        private void checkTarget(File src, File dst, boolean overwrite) throws IOException {
            File parent = dst.getParentFile();
            if (!parent.isDirectory()) throw new FsException(409, "parent directory missing");
            if (overlaps(src.getPath(), dst.getPath(), ignoresCase(parent))) {
                throw new FsException(403, "source and destination overlap");
            }
            if (dst.exists() && !overwrite) throw new FsException(412, "destination exists");
        }

        private static void copyInto(File src, File tmp, File dst) throws IOException {
            boolean ok = false;
            try {
                copyRecursive(src, tmp);
                replace(tmp, dst);
                ok = true;
            } finally {
                if (!ok) deleteRecursive(tmp);
            }
        }

        private static void replace(File ready, File dst) throws IOException {
            if (!replaceByRename(ready, dst)) throw new FsException(500, "cannot replace the destination");
        }

        /** Puts ready in the place of dst. When this fails, both are still where they were. */
        private static boolean replaceByRename(File ready, File dst) throws IOException {
            boolean dirs = ready.isDirectory() || dst.isDirectory();
            if ((!dirs || !dst.exists()) && ready.renameTo(dst)) return true;
            if (!dst.exists()) return false;
            File old = sibling(dst, OLD_PREFIX);
            if (!dst.renameTo(old)) return false;
            if (ready.renameTo(dst)) {
                deleteRecursive(old);
                return true;
            }
            if (!old.renameTo(dst)) throw new FsException(500, "the old file is now " + old.getName());
            return false;
        }

        /** Deletes a symbolic link itself, never what it points to. */
        private static boolean deleteRecursive(File f) throws IOException {
            if (f.isDirectory() && !isLink(f)) {
                File[] children = f.listFiles();
                if (children != null) {
                    for (int i = 0; i < children.length; i++) {
                        if (!deleteRecursive(children[i])) return false;
                    }
                }
            }
            return f.delete();
        }

        private static void copyRecursive(File src, File dst) throws IOException {
            if (src.isDirectory()) {
                if (!dst.mkdir()) throw new FsException(500, "mkdir failed");
                File[] children = src.listFiles();
                if (children == null) throw new FsException(403, "cannot read a folder");
                for (int i = 0; i < children.length; i++) {
                    if (isLink(children[i])) throw new FsException(403, "symbolic links are not copied");
                    copyRecursive(children[i], new File(dst, children[i].getName()));
                }
            } else {
                copyFile(src, dst);
            }
        }

        private static void copyFile(File src, File dst) throws IOException {
            FileInputStream in = null;
            FileOutputStream out = null;
            try {
                in = new FileInputStream(src);
                out = new FileOutputStream(dst);
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    if (n > 0) out.write(buf, 0, n);
                }
                out.close(); /* a full disk may show up only here */
            } finally {
                Quiet.close(in);
                Quiet.close(out);
            }
        }
    }

    private static final class ClientSlot {
        boolean active;
        long clientId;
        final ByteArrayOutputStream hdrBuf = new ByteArrayOutputStream();
        boolean headSent;
        /** The body of an upload is still coming in, whether or not it is wanted. */
        boolean bodyPending;
        boolean inPut;
        long usedNanos;
        boolean putExisted;
        boolean putChunked;
        int chunkState; /* 0=size line, 1=data, 2=post-data CRLF, 3=trailers */
        long putRemaining;
        long putWritten;
        WriteHandle putHandle;
        final char[] lineBuf = new char[64];
        int lineLen;
        int trailerLineLen;
        int trailerTotal;
        boolean trailerPrevCr;

        void reset() {
            if (putHandle != null) {
                try {
                    putHandle.close(false);
                } catch (IOException gone) {
                    /* the upload is given up; its temporary file is deleted anyway */
                }
                putHandle = null;
            }
            active = false;
            clientId = 0L;
            hdrBuf.reset();
            headSent = false;
            bodyPending = false;
            inPut = false;
            putExisted = false;
            putChunked = false;
            chunkState = 0;
            putRemaining = 0L;
            putWritten = 0L;
            lineLen = 0;
            trailerLineLen = 0;
            trailerTotal = 0;
            trailerPrevCr = false;
        }
    }

    private final FsBackend fs;
    private final boolean readonly;
    private final TxCallback txCb;
    private final ClientSlot[] clients = new ClientSlot[MAX_CLIENTS];
    private final byte[] ioBuf = new byte[16384];
    /** Clients whose upload was refused and whose remaining frames are thrown away. */
    private final LinkedHashSet<Long> draining = new LinkedHashSet<Long>();
    /** Without a frame for this long, a client loses its place when another one needs it. */
    public long idleLimitMs = 5L * 60L * 1000L;
    private long lockSeq;
    private long reqCount;

    public WebDavServer(FsBackend fs, boolean readonly, TxCallback txCb) {
        this.fs = fs;
        this.readonly = readonly;
        this.txCb = txCb;
        for (int i = 0; i < MAX_CLIENTS; i++) {
            clients[i] = new ClientSlot();
        }
    }
    public long requestCount() { return reqCount; }

    public void closeAll() {
        draining.clear();
        for (int i = 0; i < MAX_CLIENTS; i++) {
            if (clients[i].active || clients[i].putHandle != null) {
                clients[i].reset();
            }
        }
    }

    private ClientSlot findOrAlloc(long cid, boolean create) {
        ClientSlot empty = null;
        for (int i = 0; i < MAX_CLIENTS; i++) {
            if (clients[i].active && clients[i].clientId == cid) {
                if (create) clients[i].usedNanos = System.nanoTime();
                return clients[i];
            }
            if (!clients[i].active && empty == null) empty = clients[i];
        }
        if (!create || empty == null) return null;
        empty.reset();
        empty.active = true;
        empty.clientId = cid;
        empty.usedNanos = System.nanoTime();
        return empty;
    }

    /** A guest that never closes its connections would otherwise use up all places for good. */
    private void closeIdleClients() throws IOException {
        for (int i = 0; i < MAX_CLIENTS; i++) {
            ClientSlot c = clients[i];
            if (c.active && (System.nanoTime() - c.usedNanos) / 1000000L >= idleLimitMs) closeClient(c);
        }
    }

    /** The channel to the guest failed; everything else is answered to the one client. */
    private static final class ChannelException extends IOException {
        private static final long serialVersionUID = 1L;
        ChannelException(IOException cause) {
            super(cause.getMessage(), cause);
        }
    }

    /** @throws IOException only when the answer could not be sent */
    public void onFrame(long clientId, byte[] payload, int len) throws IOException {
        if (len == 0) {
            draining.remove(Long.valueOf(clientId));
            ClientSlot c = findOrAlloc(clientId, false);
            if (c != null) c.reset();
            return;
        }
        if (draining.contains(Long.valueOf(clientId))) return;
        try {
            handleFrame(clientId, payload, len);
        } catch (ChannelException ex) {
            throw ex;
        } catch (IOException ex) {
            fail(clientId, ex);
        } catch (RuntimeException ex) {
            fail(clientId, ex);
        }
    }

    private void fail(long clientId, Exception ex) throws IOException {
        ClientSlot c = findOrAlloc(clientId, false);
        if (c == null) return;
        if (c.headSent) {
            closeClient(c);
            return;
        }
        int status = 500;
        String msg = String.valueOf(ex.getMessage());
        if (ex instanceof FsException) status = ((FsException) ex).status;
        else if (msg.indexOf("ENOSPC") >= 0 || msg.indexOf("No space left") >= 0) status = 507;
        sendSimple(c, status, statusReason(status), null, "");
    }

    private void handleFrame(long clientId, byte[] payload, int len) throws IOException {
        ClientSlot c = findOrAlloc(clientId, true);
        if (c == null) {
            closeIdleClients();
            c = findOrAlloc(clientId, true);
        }
        if (c == null) {
            sendMux(clientId, null, 0, 0);
            return;
        }
        if (c.inPut) {
            feedPutBytes(c, payload, 0, len);
            return;
        }
        int space = HDR_MAX - c.hdrBuf.size();
        int take = Math.min(len, Math.max(0, space));
        if (take > 0) c.hdrBuf.write(payload, 0, take);
        int extraOff = take;
        int extraLen = len - take;

        byte[] hb = c.hdrBuf.toByteArray();
        int hdrEnd = findCrlfCrlf(hb);
        if (hdrEnd < 0) {
            if (hb.length >= HDR_MAX || extraLen > 0) {
                sendSimple(c, 431, "Request Header Fields Too Large", null, "");
            }
            return;
        }
        dispatchRequest(c, hb, hdrEnd, payload, extraOff, extraLen);
    }

    private static int findCrlfCrlf(byte[] buf) {
        for (int i = 0; i + 4 <= buf.length; i++) {
            if (buf[i] == '\r' && buf[i + 1] == '\n' && buf[i + 2] == '\r' && buf[i + 3] == '\n') {
                return i + 4;
            }
        }
        return -1;
    }

    private static String findHeader(String hdrs, String name) {
        String[] lines = hdrs.split("\n");
        String prefix = name.toLowerCase(Locale.US) + ":";
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.endsWith("\r")) line = line.substring(0, line.length() - 1);
            if (line.length() >= prefix.length()
                    && line.substring(0, prefix.length()).toLowerCase(Locale.US).equals(prefix)) {
                return line.substring(prefix.length()).trim();
            }
        }
        return null;
    }

    private void dispatchRequest(ClientSlot c, byte[] hb, int hdrEnd,
                                 byte[] extraBuf, int extraOff, int extraLen) throws IOException {
        reqCount++;
        String headText = new String(hb, 0, hdrEnd, UTF8);
        int nl = headText.indexOf('\n');
        if (nl < 0) {
            sendSimple(c, 400, "Bad Request", null, "");
            return;
        }
        String rline = headText.substring(0, nl).trim();
        String[] parts = rline.split(" +");
        if (parts.length < 3) {
            sendSimple(c, 400, "Bad Request", null, "");
            return;
        }
        String method = parts[0].toUpperCase(Locale.US);
        String target = parts[1];
        String hdrs = headText.substring(nl + 1);

        String rel;
        try {
            if ("*".equals(target) && "OPTIONS".equals(method)) {
                rel = "";
            } else {
                rel = extractDestPath(target);
            }
        } catch (SecurityException ex) {
            sendSimple(c, 403, "Forbidden", "Content-Type: text/plain\r\n", "Invalid path\n");
            return;
        } catch (IllegalArgumentException ex) {
            sendSimple(c, 400, "Bad Request", null, "");
            return;
        }

        if ("OPTIONS".equals(method)) {
            String allow = readonly
                    ? "DAV: 1, 2\r\nMS-Author-Via: DAV\r\nAllow: OPTIONS, HEAD, GET, PROPFIND\r\n"
                    : "DAV: 1, 2\r\nMS-Author-Via: DAV\r\nAllow: OPTIONS, HEAD, GET, PROPFIND, PROPPATCH, MKCOL, PUT, DELETE, MOVE, COPY, LOCK, UNLOCK\r\n";
            sendSimple(c, 200, "OK", allow, "");
            return;
        }
        if ("PROPFIND".equals(method)) {
            handlePropfind(c, rel, findHeader(hdrs, "Depth"));
            return;
        }
        if ("GET".equals(method) || "HEAD".equals(method)) {
            handleGetHead(c, rel, "HEAD".equals(method), findHeader(hdrs, "Range"));
            return;
        }
        if (readonly) {
            c.bodyPending = "PUT".equals(method);
            sendSimple(c, 403, "Forbidden", "Content-Type: text/plain\r\n", "Share is read-only\n");
            return;
        }
        if ("PROPPATCH".equals(method)) {
            String href = xmlEscape(uriEncodePath(rel, false));
            String xml = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                    + "<D:multistatus xmlns:D=\"DAV:\"><D:response><D:href>" + href + "</D:href>"
                    + "<D:propstat><D:prop/><D:status>HTTP/1.1 200 OK</D:status></D:propstat>"
                    + "</D:response></D:multistatus>";
            sendSimple(c, 207, "Multi-Status", "Content-Type: application/xml; charset=\"utf-8\"\r\n", xml);
            return;
        }
        if ("LOCK".equals(method)) {
            boolean created = false;
            try {
                fs.stat(rel);
            } catch (FsException ex) {
                if (ex.status == 404 && rel.length() > 0) {
                    boolean[] exArr = new boolean[1];
                    WriteHandle wh = fs.openWrite(rel, exArr);
                    wh.close(true);
                    created = !exArr[0];
                } else {
                    sendSimple(c, ex.status, statusReason(ex.status), null, "");
                    return;
                }
            }
            long tok = ++lockSeq;
            String extra = "Content-Type: application/xml; charset=\"utf-8\"\r\n"
                    + "Lock-Token: <opaquelocktoken:retespice-" + tok + ">\r\n";
            String body = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                    + "<D:prop xmlns:D=\"DAV:\"><D:lockdiscovery><D:activelock>"
                    + "<D:locktype><D:write/></D:locktype>"
                    + "<D:lockscope><D:exclusive/></D:lockscope>"
                    + "<D:depth>0</D:depth><D:timeout>Second-3600</D:timeout>"
                    + "<D:locktoken><D:href>opaquelocktoken:retespice-" + tok + "</D:href></D:locktoken>"
                    + "</D:activelock></D:lockdiscovery></D:prop>";
            sendSimple(c, created ? 201 : 200, created ? "Created" : "OK", extra, body);
            return;
        }
        if ("UNLOCK".equals(method)) {
            sendSimple(c, 204, "No Content", null, "");
            return;
        }
        if ("MKCOL".equals(method)) {
            if (rel.length() == 0) {
                sendSimple(c, 405, "Method Not Allowed", null, "");
                return;
            }
            fs.mkdir(rel);
            sendSimple(c, 201, "Created", null, "");
            return;
        }
        if ("DELETE".equals(method)) {
            if (rel.length() == 0) {
                sendSimple(c, 403, "Forbidden", "Content-Type: text/plain\r\n", "Cannot delete root\n");
                return;
            }
            fs.remove(rel);
            sendSimple(c, 204, "No Content", null, "");
            return;
        }
        if ("MOVE".equals(method) || "COPY".equals(method)) {
            if (rel.length() == 0) {
                sendSimple(c, 403, "Forbidden", null, "");
                return;
            }
            String dh = findHeader(hdrs, "Destination");
            if (dh == null) {
                sendSimple(c, 400, "Bad Request", null, "");
                return;
            }
            String dstRel;
            try {
                dstRel = extractDestPath(dh);
                if (dstRel.length() == 0) throw new SecurityException("root dest");
            } catch (Exception ex) {
                sendSimple(c, 403, "Forbidden", null, "");
                return;
            }
            String ovh = findHeader(hdrs, "Overwrite");
            boolean overwrite = (ovh == null || !"F".equalsIgnoreCase(ovh));
            boolean dstExisted = true;
            try {
                fs.stat(dstRel);
            } catch (FsException ex) {
                if (ex.status != 404) throw ex;
                dstExisted = false;
            }
            if ("MOVE".equals(method)) fs.move(rel, dstRel, overwrite);
            else fs.copy(rel, dstRel, overwrite);
            sendSimple(c, dstExisted ? 204 : 201, dstExisted ? "No Content" : "Created", null, "");
            return;
        }
        if ("PUT".equals(method)) {
            c.bodyPending = true;
            if (rel.length() == 0) {
                sendSimple(c, 405, "Method Not Allowed", null, "");
                return;
            }
            String te = findHeader(hdrs, "Transfer-Encoding");
            String clStr = findHeader(hdrs, "Content-Length");
            boolean chunked = (te != null && te.toLowerCase(Locale.US).indexOf("chunked") >= 0);
            if (chunked && clStr != null) {
                sendSimple(c, 400, "Bad Request", null, "");
                return;
            }
            long clen = 0L;
            if (!chunked && clStr != null) {
                try {
                    clen = Long.parseLong(clStr);
                    if (clen < 0L) throw new NumberFormatException();
                    if (clen > MAX_PUT_BYTES) {
                        sendSimple(c, 413, "Payload Too Large", null, "");
                        return;
                    }
                } catch (NumberFormatException ex) {
                    sendSimple(c, 400, "Bad Request", null, "");
                    return;
                }
            }
            boolean[] existed = new boolean[1];
            WriteHandle wh = fs.openWrite(rel, existed);
            String exp = findHeader(hdrs, "Expect");
            if (exp != null && "100-continue".equalsIgnoreCase(exp)) {
                byte[] cont = "HTTP/1.1 100 Continue\r\n\r\n".getBytes(UTF8);
                sendMux(c.clientId, cont, 0, cont.length);
            }
            c.inPut = true;
            c.putHandle = wh;
            c.putExisted = existed[0];
            c.putChunked = chunked;
            c.chunkState = 0;
            c.lineLen = 0;
            c.trailerLineLen = 0;
            c.trailerTotal = 0;
            c.trailerPrevCr = false;
            c.putRemaining = clen;
            c.putWritten = 0L;
            c.hdrBuf.reset();

            if (!chunked && clen == 0L) {
                finishPut(c);
                return;
            }
            int remInHdr = hb.length - hdrEnd;
            if (remInHdr > 0) {
                feedPutBytes(c, hb, hdrEnd, remInHdr);
            }
            if (extraLen > 0 && c.active && c.inPut) {
                feedPutBytes(c, extraBuf, extraOff, extraLen);
            }
            return;
        }
        sendSimple(c, 405, "Method Not Allowed", null, "");
    }

    private void handlePropfind(ClientSlot c, String rel, String depthHdr) throws IOException {
        Entry self = fs.stat(rel);
        int depth = 1;
        if (depthHdr != null) {
            if ("0".equals(depthHdr)) depth = 0;
            else if ("1".equals(depthHdr)) depth = 1;
            else {
                sendSimple(c, 403, "Forbidden", "Content-Type: text/plain\r\n", "Depth infinity forbidden\n");
                return;
            }
        }
        StringBuilder xml = new StringBuilder();
        xml.append("<?xml version=\"1.0\" encoding=\"utf-8\"?><D:multistatus xmlns:D=\"DAV:\">");
        appendPropfindEntry(xml, rel, self);
        if (depth == 1 && self.isDir) {
            List<Entry> children = fs.listDir(rel, LIST_CAP);
            for (int i = 0; i < children.size(); i++) {
                Entry e = children.get(i);
                String childRel = rel.length() == 0 ? e.name : (rel + "/" + e.name);
                appendPropfindEntry(xml, childRel, e);
            }
        }
        xml.append("</D:multistatus>");
        byte[] xb = xml.toString().getBytes(UTF8);
        String hdr = "HTTP/1.1 207 Multi-Status\r\n"
                + "Content-Type: application/xml; charset=\"utf-8\"\r\n"
                + "Content-Length: " + xb.length + "\r\n"
                + "Connection: close\r\n\r\n";
        byte[] hb = hdr.getBytes(UTF8);
        c.headSent = true;
        sendMux(c.clientId, hb, 0, hb.length);
        sendMuxChunked(c.clientId, xb);
        closeClient(c);
    }

    private static void appendPropfindEntry(StringBuilder xml, String relPath, Entry e) {
        String href = xmlEscape(uriEncodePath(relPath, e.isDir));
        String name = xmlEscape(e.name.length() == 0 ? "/" : e.name);
        String date = formatHttpDate(e.mtimeUnix);
        xml.append("<D:response><D:href>").append(href).append("</D:href><D:propstat><D:prop>");
        xml.append("<D:displayname>").append(name).append("</D:displayname>");
        if (e.isDir) {
            xml.append("<D:resourcetype><D:collection/></D:resourcetype>");
        } else {
            xml.append("<D:resourcetype/>")
               .append("<D:getcontentlength>").append(e.size).append("</D:getcontentlength>")
               .append("<D:getcontenttype>application/octet-stream</D:getcontenttype>")
               .append("<D:getetag>\"").append(Long.toHexString(e.size))
               .append('-').append(Long.toHexString(e.mtimeUnix)).append("\"</D:getetag>");
        }
        xml.append("<D:getlastmodified>").append(date).append("</D:getlastmodified>")
           .append("</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>");
    }

    private void handleGetHead(ClientSlot c, String rel, boolean isHead, String rangeHdr) throws IOException {
        Entry st = fs.stat(rel);
        if (st.isDir) {
            sendSimple(c, 405, "Method Not Allowed", "Allow: OPTIONS, PROPFIND, MKCOL, DELETE\r\n", "");
            return;
        }
        long rstart = 0L;
        long rend = st.size > 0L ? (st.size - 1L) : 0L;
        boolean partial = false;
        if (rangeHdr != null && rangeHdr.length() > 0) {
            long[] out = parseRange(rangeHdr, st.size);
            if (out == null) {
                sendSimple(c, 416, "Range Not Satisfiable", "Content-Range: bytes */" + st.size + "\r\n", "");
                return;
            }
            rstart = out[0];
            rend = out[1];
            partial = true;
        }
        long sendLen = st.size == 0L ? 0L : (rend - rstart + 1L);
        String date = formatHttpDate(st.mtimeUnix);
        StringBuilder hdr = new StringBuilder();
        hdr.append(partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
        hdr.append("Content-Type: application/octet-stream\r\n");
        hdr.append("Accept-Ranges: bytes\r\n");
        hdr.append("Last-Modified: ").append(date).append("\r\n");
        if (partial) {
            hdr.append("Content-Range: bytes ").append(rstart).append('-').append(rend)
               .append('/').append(st.size).append("\r\n");
        }
        hdr.append("Content-Length: ").append(sendLen).append("\r\n");
        hdr.append("Connection: close\r\n\r\n");
        byte[] hb = hdr.toString().getBytes(UTF8);
        c.headSent = true;
        sendMux(c.clientId, hb, 0, hb.length);
        if (!isHead && sendLen > 0L) {
            long cur = rstart;
            long rem = sendLen;
            while (rem > 0L) {
                int want = (int) Math.min(ioBuf.length, rem);
                int got = fs.readRange(rel, cur, ioBuf, 0, want);
                if (got <= 0) break;
                sendMux(c.clientId, ioBuf, 0, got);
                cur += got;
                rem -= got;
            }
        }
        closeClient(c);
    }

    private static long[] parseRange(String hdr, long fileSize) {
        if (fileSize == 0L) return null;
        if (hdr.length() < 7 || !hdr.substring(0, 6).equalsIgnoreCase("bytes=")) return null;
        String spec = hdr.substring(6).trim();
        int dash = spec.indexOf('-');
        if (dash < 0 || spec.indexOf(',', dash + 1) >= 0) return null;
        try {
            if (dash == 0) {
                long suffix = Long.parseLong(spec.substring(1).trim());
                if (suffix <= 0L) return null;
                long s = suffix >= fileSize ? 0L : (fileSize - suffix);
                return new long[] { s, fileSize - 1L };
            }
            long start = Long.parseLong(spec.substring(0, dash).trim());
            if (start < 0L || start >= fileSize) return null;
            String endStr = spec.substring(dash + 1).trim();
            long end = endStr.length() == 0 ? (fileSize - 1L) : Long.parseLong(endStr);
            if (end < start) return null;
            if (end >= fileSize) end = fileSize - 1L;
            return new long[] { start, end };
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private void finishPut(ClientSlot c) throws IOException {
        WriteHandle wh = c.putHandle;
        boolean existed = c.putExisted;
        c.putHandle = null;
        c.inPut = false;
        c.bodyPending = false;
        c.putChunked = false;
        wh.close(true);
        if (existed) sendSimple(c, 204, "No Content", null, "");
        else sendSimple(c, 201, "Created", null, "");
    }

    private void feedPutBytes(ClientSlot c, byte[] data, int off, int len) throws IOException {
        if (!c.putChunked) {
            int take = (int) Math.min(len, c.putRemaining);
            if (take > 0) {
                c.putHandle.write(data, off, take);
                c.putRemaining -= take;
                c.putWritten += take;
            }
            if (c.putRemaining == 0L) {
                finishPut(c);
            }
            return;
        }
        int pos = off;
        int end = off + len;
        while (pos < end) {
            if (c.chunkState == 0 || c.chunkState == 2) {
                char ch = (char) (data[pos++] & 0xFF);
                if (ch == '\n') {
                    int ln = c.lineLen;
                    if (ln == 0 || c.lineBuf[ln - 1] != '\r') {
                        sendSimple(c, 400, "Bad Request", null, "");
                        return;
                    }
                    String line = new String(c.lineBuf, 0, ln - 1);
                    c.lineLen = 0;
                    if (c.chunkState == 2) {
                        if (line.length() != 0) {
                            sendSimple(c, 400, "Bad Request", null, "");
                            return;
                        }
                        c.chunkState = 0;
                        continue;
                    }
                    int semi = line.indexOf(';');
                    if (semi >= 0) line = line.substring(0, semi);
                    line = line.trim();
                    long sz;
                    try {
                        sz = Long.parseLong(line, 16);
                        if (sz < 0L || sz > MAX_PUT_BYTES || c.putWritten > MAX_PUT_BYTES - sz) {
                            throw new NumberFormatException();
                        }
                    } catch (NumberFormatException ex) {
                        sendSimple(c, 400, "Bad Request", null, "");
                        return;
                    }
                    if (sz == 0L) {
                        c.chunkState = 3;
                        c.trailerLineLen = 0;
                        c.trailerTotal = 0;
                        c.trailerPrevCr = false;
                        continue;
                    }
                    c.putRemaining = sz;
                    c.chunkState = 1;
                } else if (c.lineLen < c.lineBuf.length) {
                    c.lineBuf[c.lineLen++] = ch;
                } else {
                    sendSimple(c, 400, "Bad Request", null, "");
                    return;
                }
            } else if (c.chunkState == 3) {
                char ch = (char) (data[pos++] & 0xFF);
                if (++c.trailerTotal > 4096) {
                    sendSimple(c, 431, "Request Header Fields Too Large", null, "");
                    return;
                }
                if (ch == '\n') {
                    if (!c.trailerPrevCr) {
                        sendSimple(c, 400, "Bad Request", null, "");
                        return;
                    }
                    if (c.trailerLineLen == 0) {
                        finishPut(c);
                        return;
                    }
                    c.trailerLineLen = 0;
                    c.trailerPrevCr = false;
                } else if (ch == '\r') {
                    if (c.trailerPrevCr) {
                        sendSimple(c, 400, "Bad Request", null, "");
                        return;
                    }
                    c.trailerPrevCr = true;
                } else {
                    if (c.trailerPrevCr) {
                        sendSimple(c, 400, "Bad Request", null, "");
                        return;
                    }
                    c.trailerLineLen++;
                }
            } else {
                int take = (int) Math.min(end - pos, c.putRemaining);
                if (take > 0) {
                    c.putHandle.write(data, pos, take);
                    pos += take;
                    c.putRemaining -= take;
                    c.putWritten += take;
                }
                if (c.putRemaining == 0L) {
                    c.chunkState = 2;
                    c.lineLen = 0;
                }
            }
        }
    }

    private void sendSimple(ClientSlot c, int code, String reason, String extraHdrs, String body) throws IOException {
        byte[] bb = (body == null || body.length() == 0) ? new byte[0] : body.getBytes(UTF8);
        StringBuilder hdr = new StringBuilder();
        hdr.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n");
        if (extraHdrs != null && extraHdrs.length() > 0) hdr.append(extraHdrs);
        hdr.append("Content-Length: ").append(bb.length).append("\r\n");
        hdr.append("Connection: close\r\n\r\n");
        byte[] hb = hdr.toString().getBytes(UTF8);
        c.headSent = true;
        sendMux(c.clientId, hb, 0, hb.length);
        if (bb.length > 0) sendMuxChunked(c.clientId, bb);
        closeClient(c);
    }

    private void sendMuxChunked(long clientId, byte[] data) throws IOException {
        int pos = 0;
        while (pos < data.length) {
            int n = Math.min(TX_CHUNK, data.length - pos);
            sendMux(clientId, data, pos, n);
            pos += n;
        }
    }

    private void sendMux(long clientId, byte[] data, int off, int len) throws IOException {
        if (txCb != null) {
            try {
                txCb.onTxMuxFrame(encodeMuxFrame(clientId, data, off, len));
            } catch (IOException ex) {
                throw new ChannelException(ex);
            }
        }
    }

    private void closeClient(ClientSlot c) throws IOException {
        long cid = c.clientId;
        if (c.bodyPending) {
            if (draining.size() >= MAX_DRAINING) draining.remove(draining.iterator().next());
            draining.add(Long.valueOf(cid));
        }
        c.reset();
        sendMux(cid, null, 0, 0);
    }

    private static String statusReason(int code) {
        switch (code) {
            case 400: return "Bad Request";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            case 409: return "Conflict";
            case 412: return "Precondition Failed";
            case 413: return "Payload Too Large";
            case 416: return "Range Not Satisfiable";
            case 507: return "Insufficient Storage";
            default: return "Internal Server Error";
        }
    }
}
