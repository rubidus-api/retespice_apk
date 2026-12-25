/* SPDX-License-Identifier: MIT */
package org.retespice.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.retespice.core.agent.AgentChannel;
import org.retespice.core.agent.VdAgent;
import org.retespice.core.config.GlobalSettings;
import org.retespice.core.diag.LogRing;
import org.retespice.core.input.InputSender;
import org.retespice.core.input.InputTracker;
import org.retespice.core.proto.SpiceChannel;
import org.retespice.core.proto.SpiceProto;

/** Files, clipboard and input queue of a session: RFC 0005, stage 3 (T065, T066). */
final class AgentInputTests {

    private static final Charset UTF8 = Charset.forName("UTF-8");

    private AgentInputTests() {}

    static void runAll(DisplayCodecTests.Checker c) throws Exception {
        File dir = Files.createTempDirectory("retespice-agent").toFile();
        try {
            testUpload(c);
            testDownload(c, new File(dir, "a"));
            testDownloadLimits(c, new File(dir, "b"));
        } finally {
            SafetyTests.deleteTree(dir);
        }
        testNames(c);
        testChangedSettings(c);
        testLargeClipboard(c);
        testAgentNeverBlocksTheUi(c);
        testStalledInput(c);
        testInputOverflow(c);
        testDroppableInput(c);
    }

    // ------------------------------------------------------------------ T065: agent

    /** Plays the guest. Its answers reach the agent on one thread, as on the Main channel. */
    private static final class Guest implements AgentChannel.Link, AgentChannel.Host {
        final LinkedBlockingQueue<Runnable> main = new LinkedBlockingQueue<Runnable>();
        final List<String> notices = Collections.synchronizedList(new ArrayList<String>());
        final List<Integer> types = Collections.synchronizedList(new ArrayList<Integer>());
        final List<Integer> offers = Collections.synchronizedList(new ArrayList<Integer>());
        final ByteArrayOutputStream file = new ByteArrayOutputStream();
        final GlobalSettings settings = new GlobalSettings();
        final AgentChannel agent;
        volatile long fileSize = -1L;
        volatile int maxWaiting;
        volatile int lastStatus = -1;
        volatile String clipboard;
        volatile boolean tooLarge;
        volatile boolean served;
        volatile boolean refillTokens = true;
        volatile boolean stallTokens;
        private final VdAgent.RxStream rx = new VdAgent.RxStream();

        Guest(File dir) {
            settings.fileXferEnabled = true;
            settings.clipboardMode = "both";
            agent = new AgentChannel(this, this, settings, new LogRing(500), dir);
            thread(new Runnable() {
                @Override public void run() {
                    try { while (true) main.take().run(); } catch (InterruptedException ignored) {}
                }
            });
            thread(new Runnable() {
                @Override public void run() {
                    try { agent.runSender(); } catch (InterruptedException ignored) {}
                }
            });
            main.add(new Runnable() { @Override public void run() { agent.connected(10); } });
            await(new Cond() { @Override public boolean ok() { return types.contains(VdAgent.MAX_CLIPBOARD); } });
        }

        void tell(final int type, final byte[] payload) {
            main.add(new Runnable() {
                @Override public void run() {
                    try {
                        for (byte[] part : VdAgent.packAndChunk(type, 0L, payload)) agent.receive(part);
                    } catch (IOException ignored) {}
                }
            });
        }

        @Override public void start(int tokens) {}
        @Override public void tokens(int count) throws IOException {
            while (stallTokens) {
                try { Thread.sleep(5); } catch (InterruptedException e) { throw new IOException("closed"); }
            }
        }

        @Override public void data(byte[] chunk) {
            maxWaiting = Math.max(maxWaiting, main.size());
            rx.feed(chunk, 0, chunk.length, new VdAgent.RxStream.MessageHandler() {
                @Override public void onMessage(int type, long opaque, byte[] payload) { got(type, payload); }
            });
            if (refillTokens) agent.addTokens(1);
        }

        private void got(int type, byte[] payload) {
            types.add(type);
            if (type == VdAgent.FILE_XFER_START) {
                VdAgent.FileXferStart s = VdAgent.parseFileXferStart(payload);
                fileSize = s.sizeBytes;
                tell(VdAgent.FILE_XFER_STATUS,
                        VdAgent.encodeFileXferStatus(s.id, VdAgent.FILE_XFER_STATUS_CAN_SEND_DATA));
            } else if (type == VdAgent.FILE_XFER_DATA) {
                VdAgent.FileXferData d = VdAgent.parseFileXferData(payload);
                file.write(d.data, 0, d.data.length);
                if (file.size() == fileSize) {
                    tell(VdAgent.FILE_XFER_STATUS,
                            VdAgent.encodeFileXferStatus(d.id, VdAgent.FILE_XFER_STATUS_SUCCESS));
                }
            } else if (type == VdAgent.FILE_XFER_STATUS) {
                lastStatus = VdAgent.parseFileXferStatus(payload).result;
            }
        }

        @Override public void onAgentState(boolean connected) {}
        @Override public void onGuestClipboard(String text) { clipboard = text; }
        @Override public void onGuestClipboardTooLarge() { tooLarge = true; }
        @Override public void onClipboardServed() { served = true; }
        @Override public void onFileOffer(int id, String name, long size) { offers.add(id); }
        @Override public void onNotice(String message) { notices.add(message); }

        boolean noticed(final String part) {
            return await(new Cond() {
                @Override public boolean ok() { return notices.toString().contains(part); }
            });
        }
    }

    private interface Cond { boolean ok(); }

    private static boolean await(Cond c) {
        long end = System.nanoTime() + 20000000000L;
        while (!c.ok()) {
            if (System.nanoTime() > end) return false;
            try { Thread.sleep(2); } catch (InterruptedException e) { return false; }
        }
        return true;
    }

    private static Thread thread(Runnable r) {
        Thread t = new Thread(r, "agent-test");
        t.setDaemon(true);
        t.start();
        return t;
    }

    private static byte[] random(int n) {
        byte[] b = new byte[n];
        new Random(n).nextBytes(b);
        return b;
    }

    private static void testUpload(DisplayCodecTests.Checker c) throws Exception {
        final byte[] big = random(16 * 1024 * 1024);
        final Guest g = new Guest(null);
        final int[] read = new int[1];
        final int[] ahead = new int[1];
        InputStream in = new ByteArrayInputStream(big) {
            @Override public synchronized int read(byte[] b, int off, int len) {
                int n = super.read(b, off, Math.min(len, 1000));
                read[0] += n;
                ahead[0] = Math.max(ahead[0], read[0] - g.file.size());
                return n;
            }
        };
        c.check("a 16 MiB upload starts", g.agent.upload("big.bin", big.length, in));
        c.check("the guest reports success", g.noticed("Uploaded: big.bin"));
        c.check("all 16 MiB arrive unchanged", Arrays.equals(big, g.file.toByteArray()));
        c.check("the file is read only as fast as it is taken, ahead " + ahead[0], ahead[0] < 256 * 1024);

        g.file.reset();
        c.check("an empty upload starts", g.agent.upload("empty", 0L, new ByteArrayInputStream(new byte[0])));
        c.check("an empty file is one empty block", await(new Cond() {
            @Override public boolean ok() { return g.types.get(g.types.size() - 1) == VdAgent.FILE_XFER_DATA; }
        }));

        g.file.reset();
        g.agent.upload("short", 100000L, new ByteArrayInputStream(new byte[5000]));
        c.check("a file that shrinks fails with a message", g.noticed("Upload failed (the file is shorter"));
        c.check("and the guest hears of it", await(new Cond() {
            @Override public boolean ok() { return g.lastStatus == VdAgent.FILE_XFER_STATUS_CANCELLED; }
        }));

        final Guest stuck = new Guest(null);
        stuck.refillTokens = false;
        Thread t = thread(new Runnable() {
            @Override public void run() {
                try {
                    stuck.agent.upload("stuck", big.length, new ByteArrayInputStream(big));
                } catch (InterruptedException ignored) {}
            }
        });
        Thread.sleep(100);
        stuck.main.add(new Runnable() { @Override public void run() { stuck.agent.disconnected(); } });
        t.join(5000);
        c.check("an upload ends with the agent", !t.isAlive() && stuck.noticed("Upload failed (agent disconnected)"));
        g.agent.close();
        stuck.agent.close();
    }

    private static void sendFile(Guest g, int id, String name, long size, byte[] data) {
        g.tell(VdAgent.FILE_XFER_START, VdAgent.encodeFileXferStart(id, name, size));
        for (int at = 0; at < data.length; at += 60000) {
            g.tell(VdAgent.FILE_XFER_DATA,
                    VdAgent.encodeFileXferData(id, data, at, Math.min(60000, data.length - at)));
        }
    }

    private static void testDownload(DisplayCodecTests.Checker c, File dir) throws Exception {
        dir.mkdirs();
        File stale = new File(dir, ".recv-7-1");
        Files.write(stale.toPath(), new byte[3]);
        Guest g = new Guest(dir);
        g.settings.downloadPolicy = "auto";
        byte[] big = random(16 * 1024 * 1024);
        sendFile(g, 1, "big.bin", big.length, big);
        c.check("a 16 MiB download is saved", g.noticed("Saved: big.bin"));
        c.check("all of it is unchanged", Arrays.equals(big, Files.readAllBytes(new File(dir, "big.bin").toPath())));
        c.check("parts of an earlier run are gone", !stale.exists());

        StringBuilder name = new StringBuilder();
        for (int i = 0; i < 180; i++) name.append('\uD55C');
        sendFile(g, 2, name + ".txt", 3, new byte[3]);
        c.check("a long Hangul name is saved", g.noticed("Saved: \uD55C"));
        sendFile(g, 3, "big.bin", 4, new byte[4]);
        c.check("an existing name is kept", g.noticed("Saved: big (1).bin")
                && new File(dir, "big.bin").length() == big.length);

        sendFile(g, 4, "cut.bin", 100000, new byte[60000]);
        g.tell(VdAgent.FILE_XFER_DATA, VdAgent.encodeFileXferData(4, new byte[0], 0, 0));
        c.check("an early end is a failure", g.noticed("Save failed: cut.bin (incomplete"));
        c.check("nothing of it is left", !new File(dir, "cut.bin").exists() && dir.list().length == 3);

        g.agent.close();
        File notDir = new File(dir, "big.bin");
        Guest bad = new Guest(notDir);
        bad.settings.downloadPolicy = "auto";
        sendFile(bad, 5, "x", 1, new byte[1]);
        c.check("a folder that cannot be made is a failure", bad.noticed("Save failed: x"));
        bad.agent.close();
    }

    private static void testDownloadLimits(DisplayCodecTests.Checker c, File dir) throws Exception {
        final Guest g = new Guest(dir);
        g.settings.downloadPolicy = "ask";
        for (int i = 1; i <= 50; i++) g.tell(VdAgent.FILE_XFER_START, VdAgent.encodeFileXferStart(i, "f" + i, 10));
        c.check("the guest hears that there are too many", await(new Cond() {
            @Override public boolean ok() {
                // Counting walks the list, and the agent's thread adds to it.
                synchronized (g.types) { return Collections.frequency(g.types, VdAgent.FILE_XFER_STATUS) == 46; }
            }
        }));
        c.checkEq("four files wait for an answer", 4, g.offers.size());
        c.checkEq("they can be asked again", 4, g.agent.openOffers().size());
        g.agent.answerOffer(1, true);
        g.agent.answerOffer(2, false);
        c.checkEq("answered ones are not", 2, g.agent.openOffers().size());
        g.tell(VdAgent.FILE_XFER_DATA, VdAgent.encodeFileXferData(1, new byte[4], 0, 4));
        c.check("data arrives under a temporary name", await(new Cond() {
            @Override public boolean ok() { return new File(g0(g)).list() != null && new File(g0(g)).list().length == 1; }
            private String g0(Guest x) { return dirOf; }
            private final String dirOf = dir.getPath();
        }));
        g.agent.close();
        c.checkEq("closing deletes the unfinished file", 0, dir.list().length);
    }

    /** T077: a change reaches the agent when it is told, not while the user is still changing it. */
    private static void testChangedSettings(DisplayCodecTests.Checker c) throws Exception {
        Guest g = new Guest(null);
        GlobalSettings mine = g.settings.copy();
        g.agent.useSettings(mine.copy());
        c.check("Files are taken", g.agent.takesFiles());
        mine.fileXferEnabled = false;
        c.check("A change nobody told about has no effect", g.agent.takesFiles());
        g.agent.useSettings(mine.copy());
        c.check("A change that was told has", !g.agent.takesFiles());
        g.agent.close();
    }

    private static void testNames(DisplayCodecTests.Checker c) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 300; i++) sb.append("\uD83D\uDE00");
        String[] raw = { sb + ".jpeg", sb.toString(), "a" + sb, repeat("\uAC00", 400) + ".txt", repeat("x", 400) };
        boolean ok = true;
        for (String r : raw) {
            String s = VdAgent.sanitizeFilename(r);
            byte[] b = s.getBytes(UTF8);
            ok &= b.length <= 180 && b.length > 170 && s.equals(new String(b, UTF8));
        }
        c.check("long names fit the file system and are not cut inside a character", ok);
        c.check("the extension stays", VdAgent.sanitizeFilename(raw[0]).endsWith(".jpeg")
                && VdAgent.sanitizeFilename(raw[3]).endsWith("\uAC00.txt"));
        c.checkEq("short names stay", "\uBCF4\uACE0\uC11C.pdf", VdAgent.sanitizeFilename("\uBCF4\uACE0\uC11C.pdf"));
    }

    private static String repeat(String s, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) sb.append(s);
        return sb.toString();
    }

    private static void testLargeClipboard(DisplayCodecTests.Checker c) {
        final Guest g = new Guest(null);
        g.tell(VdAgent.CLIPBOARD, VdAgent.encodeClipboardData(true, 0, VdAgent.CLIPBOARD_UTF8_TEXT,
                new byte[3 * 1024 * 1024]));
        c.check("a clipboard over 1 MiB is reported", await(new Cond() {
            @Override public boolean ok() { return g.tooLarge; }
        }));
        final String text = repeat("\uD55C\uAE00", 100000);
        g.tell(VdAgent.CLIPBOARD, VdAgent.encodeClipboardData(true, 0, VdAgent.CLIPBOARD_UTF8_TEXT,
                text.getBytes(UTF8)));
        c.check("the next one arrives complete", await(new Cond() {
            @Override public boolean ok() { return g.clipboard != null; }
        }) && text.equals(g.clipboard));
        g.agent.pushClipboard("hello");
        g.tell(VdAgent.CLIPBOARD_REQUEST, VdAgent.encodeClipboardRequest(true, 0, VdAgent.CLIPBOARD_UTF8_TEXT));
        c.check("our clipboard is served", await(new Cond() {
            @Override public boolean ok() { return g.served; }
        }));
        g.agent.close();
    }

    private static void testAgentNeverBlocksTheUi(DisplayCodecTests.Checker c) throws Exception {
        final Guest g = new Guest(null);
        g.stallTokens = true; // the Main channel thread hangs in a write
        for (int i = 0; i < 6; i++) g.tell(VdAgent.CLIPBOARD_RELEASE, new byte[4]);
        await(new Cond() { @Override public boolean ok() { return g.main.isEmpty(); } });
        Thread ui = thread(new Runnable() {
            @Override public void run() {
                g.agent.pushClipboard("x");
                g.agent.sendMonitors(1280, 720, true);
                g.agent.openOffers();
                g.agent.answerOffer(1, true);
                g.agent.close();
            }
        });
        ui.join(1000);
        c.check("the UI never waits for the network", !ui.isAlive());
        g.stallTokens = false;
    }

    // ------------------------------------------------------------------ T066: input

    /** An Inputs channel whose server reads only while it is open. */
    private static final class Server implements SpiceChannel.SpiceTransport, InputSender.Listener {
        final ByteArrayOutputStream sent = new ByteArrayOutputStream();
        final SpiceChannel ch = new SpiceChannel(this, 0);
        final InputSender in = new InputSender(ch, new LogRing(20), this);
        final Thread thread = thread(in);
        private boolean stalled = true;
        volatile int lost;

        synchronized void open() { stalled = false; notifyAll(); }
        @Override public void onInputsLost() { lost++; }
        @Override public InputStream in() { return new ByteArrayInputStream(new byte[0]); }
        @Override public OutputStream out() {
            return new OutputStream() {
                @Override public void write(int b) throws IOException { write(new byte[] { (byte) b }, 0, 1); }
                @Override public void write(byte[] b, int off, int len) throws IOException {
                    synchronized (Server.this) {
                        try { while (stalled) Server.this.wait(); }
                        catch (InterruptedException e) { throw new IOException("closed"); }
                        sent.write(b, off, len);
                    }
                }
            };
        }
        @Override public String tlsSummary() { return ""; }
        @Override public void setReadTimeout(int ms) {}
        @Override public void close() {}

        /** Closes and replays what the guest saw: {messages, wheel presses, key downs, still held}. */
        int[] finish() throws InterruptedException {
            Thread.sleep(50);
            while (queued(in) > 0) Thread.sleep(5);
            in.close();
            thread.join(5000);
            byte[] b = sent.toByteArray();
            int[] r = new int[4];
            InputTracker held = new InputTracker();
            for (int at = 0; at < b.length; ) {
                int type = SpiceProto.getU16LE(b, at + 8);
                int len = (int) SpiceProto.getU32LE(b, at + 10);
                at += SpiceProto.FULL_HEADER_SIZE;
                r[0]++;
                if (type == SpiceProto.MSGC_INPUTS_KEY_DOWN) {
                    r[2]++;
                    held.onKey(SpiceProto.getI32LE(b, at), true);
                } else if (type == SpiceProto.MSGC_INPUTS_KEY_UP) {
                    held.onKey(SpiceProto.getI32LE(b, at) & 0x7F, false);
                } else if (type == SpiceProto.MSGC_INPUTS_MOUSE_PRESS) {
                    if (b[at] == SpiceProto.MOUSE_BUTTON_UP) r[1]++;
                    else held.onMouseButton(b[at], true);
                } else if (type == SpiceProto.MSGC_INPUTS_MOUSE_RELEASE && b[at] != SpiceProto.MOUSE_BUTTON_UP) {
                    held.onMouseButton(b[at], false);
                }
                at += len;
            }
            r[3] = held.drainKeys().length + held.drainButtonsMask();
            return r;
        }
    }

    private static int queued(InputSender in) {
        try {
            java.lang.reflect.Method m = InputSender.class.getDeclaredMethod("queued");
            m.setAccessible(true);
            return (Integer) m.invoke(in);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void testStalledInput(DisplayCodecTests.Checker c) throws Exception {
        Server s = new Server();
        for (int i = 0; i < 400; i++) {
            s.in.key(0x10 + i % 8, true);
            s.in.moveTo(i, i, 0);
            s.in.key(0x10 + i % 8, false);
        }
        s.open();
        int[] r = s.finish();
        c.checkEq("400 key presses survive a stalled server", 400, r[2]);
        c.checkEq("none stays down", 0, r[3]);
        c.check("moves merge, messages " + r[0], r[0] < 820);
    }

    private static void testInputOverflow(DisplayCodecTests.Checker c) throws Exception {
        Server s = new Server();
        s.open();
        s.in.key(0x1D, true);
        s.in.button(SpiceProto.MOUSE_BUTTON_LEFT, true);
        while (queued(s.in) > 0) Thread.sleep(5);
        Thread.sleep(50);
        synchronized (s) { s.stalled = true; }
        for (int i = 0; i < 5000; i++) s.in.key(0x20 + i % 5, i % 2 == 0);
        s.in.key(0x1D, false); // even if this were lost, the key must come up
        c.check("the queue has a limit, waiting " + queued(s.in), queued(s.in) <= InputSender.HARD_LIMIT + 1);
        s.open();
        while (queued(s.in) > 0) Thread.sleep(5);
        Thread.sleep(50);
        c.check("an overflow releases the held button", s.in.tracker.buttonsMask() == 0 && s.in.activeButtons() == 0);
        c.checkEq("after an overflow nothing stays down", 0, s.finish()[3]);
        c.checkEq("closing is not a lost channel", 0, s.lost);
    }

    private static void testDroppableInput(DisplayCodecTests.Checker c) throws Exception {
        Server s = new Server();
        s.in.key(0x10, true);
        for (int i = 0; i < 3000; i++) {
            s.in.enqueueDroppable(new InputSender.Command() {
                @Override public void send(SpiceChannel ch) {}
            });
        }
        c.check("repeats stop at the soft limit", queued(s.in) <= InputSender.SOFT_LIMIT);
        s.in.key(0x10, false);
        s.in.wheel(1);
        s.in.wheel(1);
        s.open();
        int[] r = s.finish();
        c.checkEq("the release still arrives", 0, r[3]);
        s = new Server();
        for (int i = 0; i < 3000; i++) s.in.wheel(1);
        s.open();
        r = s.finish();
        c.check("wheel steps merge, presses " + r[1], r[1] >= 1 && r[1] <= 64);
    }
}
