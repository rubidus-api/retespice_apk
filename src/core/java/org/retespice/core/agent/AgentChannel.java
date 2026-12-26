/* SPDX-License-Identifier: MIT */
package org.retespice.core.agent;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;

import org.retespice.core.config.GlobalSettings;
import org.retespice.core.diag.LogRing;

/**
 * The guest agent of one session: clipboard, resolution and files.
 *
 * Three kinds of threads use it. The Main channel thread calls connected(), disconnected(), addTokens()
 * and receive(). One thread stays in runSender(). Every upload has a thread of its own in upload().
 * The lock covers state only: nobody holds it while using the network or the disk, so the UI can call
 * everything else at any time.
 */
public final class AgentChannel {

    public static final int MAX_FILES = 4;
    public static final long MAX_DOWNLOAD_BYTES = 16L * 1024L * 1024L;
    public static final int MAX_GUEST_CLIPBOARD = 1024 * 1024;
    private static final int MAX_WAITING_CHUNKS = 8192;
    /** An upload adds its next block only below this, so other messages never wait long behind a file. */
    private static final int UPLOAD_WAITING_CHUNKS = 48;
    private static final Charset UTF8 = Charset.forName("UTF-8");

    /** Sends on the Main channel. */
    public interface Link {
        void start(int tokens) throws IOException;
        void data(byte[] chunk) throws IOException;
        void tokens(int count) throws IOException;
    }

    /** Called without the lock, on the threads named above. */
    public interface Host {
        void onAgentState(boolean connected);
        void onGuestClipboard(String text);
        void onGuestClipboardTooLarge();
        /** The text of the last pushClipboard() went out to the guest. */
        void onClipboardServed();
        void onFileOffer(int id, String name, long size);
        void onNotice(String message);
    }

    public static final class Offer {
        public final int id;
        public final String name;
        public final long size;
        Offer(IncomingFile f) { id = f.id; name = f.name; size = f.size; }
    }

    private static final class Chunk {
        final byte[] data;
        final Runnable after;
        Chunk(byte[] data, Runnable after) { this.data = data; this.after = after; }
    }

    private static final class Upload {
        final int id;
        final String name;
        boolean canSend;
        boolean ended;
        Upload(int id, String name) { this.id = id; this.name = name; }
    }

    private final Object lock = new Object();
    private final Link link;
    private final Host host;
    private volatile GlobalSettings settings;
    private final LogRing log;
    private final File receivedDir;

    /* Main channel thread only */
    private final VdAgent.RxStream rx = new VdAgent.RxStream(MAX_GUEST_CLIPBOARD);
    private int rxConsumed;

    /* guarded by lock */
    private final LinkedList<Chunk> waiting = new LinkedList<Chunk>();
    private final Map<Integer, Upload> uploads = new HashMap<Integer, Upload>();
    private final Map<Integer, IncomingFile> downloads = new HashMap<Integer, IncomingFile>();
    private long tokens;
    private int[] guestCaps;
    private int nextFileId = 1;
    private int sentW, sentH;
    private int forcedW, forcedH, forcedTries;
    private long forcedMs;
    private boolean closed;

    private volatile boolean connected;
    private volatile String hostClipboard = "";

    /** settings must not change any more; useSettings() brings a new copy. */
    public AgentChannel(Link link, Host host, GlobalSettings settings, LogRing log, File receivedDir) {
        this.link = link;
        this.host = host;
        this.settings = settings;
        this.log = log;
        this.receivedDir = receivedDir;
    }

    public boolean isConnected() { return connected; }

    /** From any thread. Takes effect with the next message. */
    public void useSettings(GlobalSettings copy) { settings = copy; }

    /** The guest takes files and the user allows it. */
    public boolean takesFiles() { return connected && settings.fileXferEnabled; }

    // ------------------------------------------------------------------ Main channel thread

    public void connected(int initialTokens) {
        synchronized (lock) { connected = false; }
        endTransfers("agent restarted");
        rx.reset();
        rxConsumed = 0;
        synchronized (lock) {
            if (closed) return;
            resetLocked();
            connected = true;
            tokens = initialTokens > 0 ? initialTokens : VdAgent.DEFAULT_RX_TOKENS;
        }
        try {
            link.start(VdAgent.DEFAULT_RX_TOKENS);
        } catch (IOException ex) {
            log.append("[vdagent] AGENT_START tx failed: " + ex.getMessage());
            return;
        }
        announce(true);
        send(VdAgent.MAX_CLIPBOARD, VdAgent.encodeMaxClipboard(VdAgent.DEFAULT_MAX_CLIPBOARD), null);
        log.append("Main: vdagent connected (tokens=" + initialTokens + ")");
        GlobalSettings st = settings;
        if (st.forceResolution) forceResolution(st.forcedWidth, st.forcedHeight);
        host.onAgentState(true);
    }

    public void disconnected() {
        synchronized (lock) {
            connected = false;
            resetLocked();
            lock.notifyAll();
        }
        rx.reset();
        rxConsumed = 0;
        endTransfers("agent disconnected");
        log.append("Main: vdagent disconnected");
        host.onAgentState(false);
    }

    private void resetLocked() {
        waiting.clear();
        tokens = 0L;
        guestCaps = null;
        sentW = sentH = 0;
        forcedW = forcedH = forcedTries = 0;
        forcedMs = 0L;
    }

    public void addTokens(long count) {
        synchronized (lock) {
            tokens = Math.min(Integer.MAX_VALUE, tokens + count);
            lock.notifyAll();
        }
    }

    public void receive(byte[] chunk) throws IOException {
        try {
            rx.feed(chunk, 0, chunk.length, new VdAgent.RxStream.MessageHandler() {
                @Override public void onMessage(int type, long opaque, byte[] payload) {
                    try {
                        handle(type, payload);
                    } catch (RuntimeException ex) {
                        log.append("[vdagent] RX msg=" + type + " error: " + ex.getMessage());
                    }
                }
            });
        } catch (IllegalArgumentException ex) {
            log.append("[vdagent] Corrupt stream: " + ex.getMessage());
        }
        if (++rxConsumed >= 5) {
            int refill = rxConsumed;
            rxConsumed = 0;
            link.tokens(refill);
        }
    }

    private void handle(int type, byte[] payload) {
        switch (type) {
            case VdAgent.ANNOUNCE_CAPABILITIES: {
                VdAgent.AnnounceCaps ac = VdAgent.parseAnnounceCaps(payload);
                synchronized (lock) { guestCaps = ac.caps; }
                if (ac.request) announce(false);
                log.append("[vdagent] guest caps received (req=" + ac.request + ")");
                break;
            }
            case VdAgent.CLIPBOARD_GRAB: {
                if (!guestMayCopy()) break;
                boolean sel = guestHasSelection();
                VdAgent.ClipboardGrab grab = VdAgent.parseClipboardGrab(sel, payload);
                if (grab.hasType(VdAgent.CLIPBOARD_UTF8_TEXT)) {
                    send(VdAgent.CLIPBOARD_REQUEST, VdAgent.encodeClipboardRequest(
                            sel, grab.selection, VdAgent.CLIPBOARD_UTF8_TEXT), null);
                }
                break;
            }
            case VdAgent.CLIPBOARD: {
                if (!guestMayCopy()) break;
                if (payload == null) {
                    log.append("[vdagent] Guest clipboard ignored, larger than " + MAX_GUEST_CLIPBOARD + " bytes");
                    host.onGuestClipboardTooLarge();
                    break;
                }
                VdAgent.ClipboardData cd = VdAgent.parseClipboardData(guestHasSelection(), payload);
                if (cd.type == VdAgent.CLIPBOARD_UTF8_TEXT) {
                    host.onGuestClipboard(VdAgent.decodeUtf8Clipboard(cd.data));
                }
                break;
            }
            case VdAgent.CLIPBOARD_REQUEST: {
                if (!hostMayCopy()) break;
                boolean sel = guestHasSelection();
                VdAgent.ClipboardRequest req = VdAgent.parseClipboardRequest(sel, payload);
                if (req.type == VdAgent.CLIPBOARD_UTF8_TEXT) {
                    byte[] text = VdAgent.normalizeLineEndings(hostClipboard, guestWantsCrlf()).getBytes(UTF8);
                    send(VdAgent.CLIPBOARD, VdAgent.encodeClipboardData(
                            sel, req.selection, VdAgent.CLIPBOARD_UTF8_TEXT, text), new Runnable() {
                        @Override public void run() { host.onClipboardServed(); }
                    });
                }
                break;
            }
            case VdAgent.FILE_XFER_STATUS:
                handleUploadStatus(VdAgent.parseFileXferStatus(payload));
                break;
            case VdAgent.FILE_XFER_START:
                handleOffer(VdAgent.parseFileXferStart(payload));
                break;
            case VdAgent.FILE_XFER_DATA:
                handleFileData(VdAgent.parseFileXferData(payload));
                break;
            default:
                break;
        }
    }

    // ------------------------------------------------------------------ files from the guest

    private void handleOffer(VdAgent.FileXferStart fs) {
        if (fs == null) return;
        GlobalSettings st = settings;
        if (!st.fileXferEnabled || "off".equals(st.downloadPolicy)) {
            sendStatus(fs.id, VdAgent.FILE_XFER_STATUS_DISABLED);
            return;
        }
        if (fs.sizeBytes < 0L || fs.sizeBytes > MAX_DOWNLOAD_BYTES) {
            sendStatus(fs.id, VdAgent.FILE_XFER_STATUS_NOT_ENOUGH_SPACE);
            return;
        }
        IncomingFile f = new IncomingFile(receivedDir, fs.id, fs.safeName, fs.sizeBytes);
        boolean first;
        boolean full;
        synchronized (lock) {
            first = downloads.isEmpty();
            full = downloads.size() >= MAX_FILES || downloads.containsKey(Integer.valueOf(fs.id));
            if (!full) downloads.put(Integer.valueOf(fs.id), f);
        }
        if (full) {
            sendStatus(fs.id, VdAgent.FILE_XFER_STATUS_CANCELLED);
            log.append("[vdagent] Incoming file refused, " + MAX_FILES + " are waiting");
            return;
        }
        if (first) deleteLeftovers();
        if ("auto".equals(settings.downloadPolicy)) answerOffer(fs.id, true);
        else host.onFileOffer(f.id, f.name, f.size);
    }

    /** Parts of files that a killed app left behind. */
    private void deleteLeftovers() {
        File[] all = receivedDir == null ? null : receivedDir.listFiles();
        for (int i = 0; all != null && i < all.length; i++) {
            if (all[i].getName().startsWith(IncomingFile.TMP_PREFIX) && all[i].isFile()) all[i].delete();
        }
    }

    /** Offers without an answer, for a screen that opens later. */
    public List<Offer> openOffers() {
        List<Offer> out = new ArrayList<Offer>();
        synchronized (lock) {
            for (IncomingFile f : downloads.values()) {
                if (!f.accepted) out.add(new Offer(f));
            }
        }
        return out;
    }

    public void answerOffer(int id, boolean accept) {
        synchronized (lock) {
            IncomingFile f = downloads.get(Integer.valueOf(id));
            if (f == null || f.accepted) return;
            if (accept) f.accepted = true;
            else downloads.remove(Integer.valueOf(id));
        }
        int status = accept ? VdAgent.FILE_XFER_STATUS_CAN_SEND_DATA : VdAgent.FILE_XFER_STATUS_CANCELLED;
        sendStatus(id, status);
        log.append("[vdagent] Incoming file id=" + id + " -> " + VdAgent.statusName(status));
    }

    private void handleFileData(VdAgent.FileXferData fd) {
        IncomingFile f;
        synchronized (lock) {
            f = downloads.get(Integer.valueOf(fd.id));
            if (f == null || !f.accepted) return;
        }
        try {
            File saved = f.write(fd.data);
            if (saved == null) return;
            forgetDownload(f);
            sendStatus(f.id, VdAgent.FILE_XFER_STATUS_SUCCESS);
            notice("Saved: " + saved.getName());
        } catch (IOException ex) {
            forgetDownload(f);
            f.abort();
            sendStatus(f.id, VdAgent.FILE_XFER_STATUS_ERROR);
            notice("Save failed: " + f.name + " (" + ex.getMessage() + ")");
        }
    }

    private void forgetDownload(IncomingFile f) {
        synchronized (lock) { downloads.remove(Integer.valueOf(f.id)); }
    }

    // ------------------------------------------------------------------ files to the guest

    /**
     * Sends a file and returns once all of it is on its way, or the guest or the connection ended it.
     * Reads only as fast as the guest takes the data. The caller closes the stream.
     *
     * @return false when the transfer could not start
     */
    public boolean upload(String filename, long size, InputStream in) throws InterruptedException {
        Upload up;
        synchronized (lock) {
            if (!connected || !settings.fileXferEnabled || uploads.size() >= MAX_FILES) return false;
            up = new Upload(nextFileId++, VdAgent.sanitizeFilename(filename));
            uploads.put(Integer.valueOf(up.id), up);
        }
        log.append("[vdagent] FILE_XFER_START id=" + up.id + " (" + size + " B)");
        send(VdAgent.FILE_XFER_START, VdAgent.encodeFileXferStart(up.id, up.name, size), null);
        synchronized (lock) {
            while (!up.canSend && !up.ended) lock.wait();
        }
        try {
            byte[] block = new byte[VdAgent.FILE_XFER_DATA_CHUNK];
            long left = size;
            do {
                int n = (int) Math.min(block.length, left);
                int got = 0;
                while (got < n) {
                    int r = in.read(block, got, n - got);
                    if (r < 0) throw new IOException("the file is shorter than announced");
                    got += r;
                }
                left -= n;
                // An empty file is one empty block.
                List<byte[]> chunks = VdAgent.packAndChunk(VdAgent.FILE_XFER_DATA, 0L,
                        VdAgent.encodeFileXferData(up.id, block, 0, n));
                synchronized (lock) {
                    while (!up.ended && waiting.size() >= UPLOAD_WAITING_CHUNKS) lock.wait();
                    if (up.ended) return true;
                    addLocked(chunks, null);
                }
            } while (left > 0L);
        } catch (IOException | RuntimeException ex) { // a document provider throws SecurityException and others
            uploadFailed(up, ex);
        }
        return true;
    }

    private void uploadFailed(Upload up, Exception ex) {
        boolean mine;
        synchronized (lock) {
            mine = !up.ended;
            up.ended = true;
            uploads.remove(Integer.valueOf(up.id));
        }
        if (mine) {
            sendStatus(up.id, VdAgent.FILE_XFER_STATUS_CANCELLED);
            notice("Upload failed (" + ex.getMessage() + "): " + up.name);
        }
    }

    private void handleUploadStatus(VdAgent.FileXferStatus st) {
        Upload up;
        synchronized (lock) {
            up = uploads.get(Integer.valueOf(st.id));
            if (up == null) return;
            if (st.result == VdAgent.FILE_XFER_STATUS_CAN_SEND_DATA) {
                up.canSend = true;
                lock.notifyAll();
                return;
            }
            up.ended = true;
            uploads.remove(Integer.valueOf(st.id));
            lock.notifyAll();
        }
        notice(st.result == VdAgent.FILE_XFER_STATUS_SUCCESS ? "Uploaded: " + up.name
                : "Upload failed (" + VdAgent.statusName(st.result) + "): " + up.name);
    }

    private void notice(String msg) {
        log.append("[vdagent] " + msg);
        host.onNotice(msg);
    }

    private void endTransfers(String why) {
        List<Upload> up;
        List<IncomingFile> down;
        synchronized (lock) {
            up = new ArrayList<Upload>(uploads.values());
            down = new ArrayList<IncomingFile>(downloads.values());
            for (Upload u : up) u.ended = true;
            uploads.clear();
            downloads.clear();
            lock.notifyAll();
        }
        for (IncomingFile f : down) f.abort();
        if (why == null) return;
        for (Upload u : up) notice("Upload failed (" + why + "): " + u.name);
        for (IncomingFile f : down) {
            if (f.accepted) notice("Save failed: " + f.name + " (" + why + ")");
        }
    }

    // ------------------------------------------------------------------ clipboard and resolution

    private boolean guestMayCopy() {
        String mode = settings.clipboardMode;
        return !"off".equals(mode) && !"host_to_guest".equals(mode);
    }

    private boolean hostMayCopy() {
        String mode = settings.clipboardMode;
        return !"off".equals(mode) && !"guest_to_host".equals(mode);
    }

    public boolean canPushClipboard() { return connected && hostMayCopy(); }

    public boolean pushClipboard(String text) {
        if (!canPushClipboard()) return false;
        hostClipboard = text == null ? "" : text;
        send(VdAgent.CLIPBOARD_GRAB, VdAgent.encodeClipboardGrab(guestHasSelection(),
                VdAgent.CLIPBOARD_SELECTION_CLIPBOARD, new int[] { VdAgent.CLIPBOARD_UTF8_TEXT }), null);
        log.append("[vdagent] CLIPBOARD_GRAB (" + hostClipboard.length() + " chars)");
        return true;
    }

    private boolean guestHasSelection() {
        synchronized (lock) {
            return guestCaps == null || VdAgent.hasCap(guestCaps, VdAgent.CAP_CLIPBOARD_SELECTION);
        }
    }

    private boolean guestWantsCrlf() {
        synchronized (lock) {
            return guestCaps != null
                    && VdAgent.hasCap(guestCaps, VdAgent.CAP_GUEST_LINEEND_CRLF)
                    && !VdAgent.hasCap(guestCaps, VdAgent.CAP_GUEST_LINEEND_LF);
        }
    }

    public boolean sendMonitors(int width, int height, boolean force) {
        int w = Math.max(GlobalSettings.FORCED_W_MIN, Math.min(GlobalSettings.FORCED_W_MAX, width));
        int h = Math.max(GlobalSettings.FORCED_H_MIN, Math.min(GlobalSettings.FORCED_H_MAX, height));
        synchronized (lock) {
            if (!connected) return false;
            if (!force && w == sentW && h == sentH) return true;
            sentW = w;
            sentH = h;
        }
        send(VdAgent.MONITORS_CONFIG, VdAgent.encodeSingleMonitor(w, h), null);
        log.append("[vdagent] MONITORS_CONFIG " + w + "x" + h);
        return true;
    }

    /** Asks for a size and lets guestSizeChanged() repeat it when the guest leaves it. */
    public boolean forceResolution(int w, int h) {
        synchronized (lock) {
            forcedW = w;
            forcedH = h;
            forcedTries = 0;
            forcedMs = System.nanoTime() / 1000000L;
        }
        return sendMonitors(w, h, true);
    }

    public void guestSizeChanged(int w, int h) {
        GlobalSettings st = settings;
        if (!connected || !st.forceResolution) return;
        int fw = st.forcedWidth;
        int fh = st.forcedHeight;
        synchronized (lock) {
            if (w == fw && h == fh) {
                forcedTries = 0;
                return;
            }
            if (fw != forcedW || fh != forcedH) {
                forcedW = fw;
                forcedH = fh;
                forcedTries = 0;
            }
            long now = System.nanoTime() / 1000000L;
            if (forcedTries >= 3 || forcedMs != 0L && now - forcedMs < 2000L) return;
            forcedTries++;
            forcedMs = now;
        }
        log.append("[vdagent] Re-sending forced resolution " + fw + "x" + fh);
        sendMonitors(fw, fh, true);
    }

    // ------------------------------------------------------------------ sending

    private void announce(boolean request) {
        send(VdAgent.ANNOUNCE_CAPABILITIES, VdAgent.encodeAnnounceCaps(request,
                new int[] { VdAgent.clientCapsWord(settings.fileXferEnabled) }), null);
    }

    private void sendStatus(int id, int status) {
        send(VdAgent.FILE_XFER_STATUS, VdAgent.encodeFileXferStatus(id, status), null);
    }

    /** @param after runs on the sending thread once the last part is out */
    private void send(int type, byte[] payload, Runnable after) {
        List<byte[]> chunks = VdAgent.packAndChunk(type, 0L, payload);
        synchronized (lock) {
            if (!connected) return;
            if (waiting.size() + chunks.size() <= MAX_WAITING_CHUNKS) {
                addLocked(chunks, after);
                return;
            }
        }
        log.append("[vdagent] TX queue limit reached; dropping msg type=" + type);
    }

    /** All parts of a message in one go: the guest cannot read mixed messages. */
    private void addLocked(List<byte[]> chunks, Runnable after) {
        for (int i = 0; i < chunks.size(); i++) {
            waiting.addLast(new Chunk(chunks.get(i), i == chunks.size() - 1 ? after : null));
        }
        lock.notifyAll();
    }

    /** Runs until close(). Sends one part for every token the guest gives. */
    public void runSender() throws InterruptedException {
        while (true) {
            Chunk next;
            synchronized (lock) {
                while (!closed && (!connected || tokens <= 0L || waiting.isEmpty())) lock.wait();
                if (closed) return;
                next = waiting.removeFirst();
                tokens--;
                lock.notifyAll();
            }
            try {
                link.data(next.data);
            } catch (IOException ex) {
                // The Main channel is gone; its own thread ends the session.
                log.append("[vdagent] AGENT_DATA tx failed: " + ex.getMessage());
                return;
            }
            if (next.after != null) next.after.run();
        }
    }

    /** Ends every thread that waits here and deletes unfinished files. */
    public void close() {
        synchronized (lock) {
            closed = true;
            connected = false;
            waiting.clear();
            lock.notifyAll();
        }
        endTransfers(null);
    }
}
