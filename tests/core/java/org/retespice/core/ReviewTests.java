/* SPDX-License-Identifier: MIT */
package org.retespice.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

import org.retespice.core.agent.AgentChannel;
import org.retespice.core.agent.VdAgent;
import org.retespice.core.codec.CodecException;
import org.retespice.core.codec.GlzDict;
import org.retespice.core.config.ConfigStore;
import org.retespice.core.config.GlobalSettings;
import org.retespice.core.config.Profile;
import org.retespice.core.diag.LogRing;
import org.retespice.core.display.DisplayBudget;
import org.retespice.core.display.DisplayState;
import org.retespice.core.display.OverlayRegion;
import org.retespice.core.input.InputSender;
import org.retespice.core.proto.SpiceChannel;
import org.retespice.core.proto.SpiceProto;
import org.retespice.core.webdav.WebDavServer;

/** What the second review of the whole code base found: RFC 0007 (T083 to T086). */
final class ReviewTests {

    private ReviewTests() {}

    static void runAll(DisplayCodecTests.Checker c) throws Exception {
        testPointerOrder(c);
        testSettingsFile(c);
        testAgent(c);
        testServerLimits(c);
    }

    // ------------------------------------------------------------------ T083: pointer order

    /** An Inputs channel that records what is sent; closed at first, as with a slow server. */
    private static final class Inputs implements SpiceChannel.SpiceTransport, InputSender.Listener {
        private final ByteArrayOutputStream sent = new ByteArrayOutputStream();
        private boolean open;
        final InputSender in = new InputSender(new SpiceChannel(this, 0), new LogRing(20), this);

        @Override public void onInputsLost() {}
        @Override public InputStream in() { return new ByteArrayInputStream(new byte[0]); }
        @Override public OutputStream out() {
            return new OutputStream() {
                @Override public void write(int b) throws IOException { write(new byte[] { (byte) b }, 0, 1); }
                @Override public void write(byte[] b, int off, int len) throws IOException {
                    synchronized (Inputs.this) {
                        try { while (!open) Inputs.this.wait(); }
                        catch (InterruptedException e) { throw new IOException("closed"); }
                        sent.write(b, off, len);
                    }
                }
            };
        }
        @Override public String tlsSummary() { return ""; }
        @Override public void setReadTimeout(int ms) {}
        @Override public void close() {}

        /** Sends everything that waits and names the messages in order. */
        String order() throws InterruptedException {
            Thread t = new Thread(in, "review-test");
            t.setDaemon(true);
            synchronized (this) { open = true; notifyAll(); }
            t.start();
            Thread.sleep(400);
            in.close();
            t.join(5000);
            StringBuilder out = new StringBuilder();
            byte[] b = sent.toByteArray();
            for (int at = 0; at < b.length; at += SpiceProto.FULL_HEADER_SIZE + (int) SpiceProto.getU32LE(b, at + 10)) {
                int type = SpiceProto.getU16LE(b, at + 8);
                int body = at + SpiceProto.FULL_HEADER_SIZE;
                if (type == SpiceProto.MSGC_INPUTS_MOUSE_MOTION) out.append("motion").append(SpiceProto.getI32LE(b, body));
                else if (type == SpiceProto.MSGC_INPUTS_MOUSE_POSITION) out.append("at").append(SpiceProto.getI32LE(b, body));
                else if (type == SpiceProto.MSGC_INPUTS_MOUSE_PRESS) out.append("press").append(b[body]);
                else if (type == SpiceProto.MSGC_INPUTS_MOUSE_RELEASE) out.append("release").append(b[body]);
                else out.append("other").append(type);
                out.append(' ');
            }
            return out.toString().trim();
        }
    }

    private static void testPointerOrder(DisplayCodecTests.Checker c) throws Exception {
        Inputs s = new Inputs();
        s.in.moveBy(30, 0);
        s.in.moveBy(12, 0);
        s.in.button(SpiceProto.MOUSE_BUTTON_LEFT, true);
        s.in.moveBy(5, 0);
        s.in.button(SpiceProto.MOUSE_BUTTON_LEFT, false);
        c.checkEq("a click comes after the relative motion before it", "motion42 press1 motion5 release1", s.order());
        s = new Inputs();
        s.in.moveTo(7, 0, 0);
        s.in.wheel(1);
        s.in.moveTo(9, 0, 0);
        s.in.button(SpiceProto.MOUSE_BUTTON_LEFT, true);
        s.in.button(SpiceProto.MOUSE_BUTTON_LEFT, false);
        c.checkEq("the wheel turns where the pointer was", "at7 press4 release4 at9 press1 release1", s.order());
        s = new Inputs();
        s.in.key(0x1D, true);
        c.check("a pressed key counts before it is sent", s.in.isPressed(0x1D) && !s.in.tracker.isKeyDown(0x1D));
        s.in.releaseAll();
        c.check("and no more once all are released", !s.in.isPressed(0x1D));
    }

    // ------------------------------------------------------------------ T084: settings file

    private static ConfigStore.ParseResult rewrite(String ini, boolean tls, boolean mute) {
        ConfigStore.ParseResult r = ConfigStore.parseKeep(ini);
        r.settings.audioPlaybackEnabled = !mute;
        for (Profile p : r.profiles) p.useTls = tls;
        return ConfigStore.parseKeep(ConfigStore.updateInPlace(ini, r.profiles, r.settings, new HashSet<String>()));
    }

    private static void testSettingsFile(DisplayCodecTests.Checker c) {
        for (String ini : new String[] { "[settings]\n", "[settings]", "[settings]\n# mine\n\n[a]\nhost=h\n" }) {
            c.check("a [settings] section without keys keeps a change: " + ini.replace('\n', '|'),
                    !rewrite(ini, true, true).settings.audioPlaybackEnabled);
        }
        String twice = "[a]\nhost=h\nport=5900\ntls=0\nuse_tls=0\n";
        c.check("TLS switched on stays on with an older key in the file", rewrite(twice, true, false).profiles.get(0).useTls);
        String old = "[a]\nhost=h\nport=5900\nuse_tls=0\n";
        c.check("TLS switched on replaces the older key", rewrite(old, true, false).profiles.get(0).useTls);
        ConfigStore.ParseResult bom = ConfigStore.parseKeep("\uFEFF[a]\r\nhost=h\r\nport=5900\r\n");
        c.checkEq("a file with a byte order mark keeps its first connection", 1, bom.profiles.size());
        String marked = "\uFEFF[settings]\naudio_playback_enabled=1\n";
        c.check("and its settings", !rewrite(marked, true, true).settings.audioPlaybackEnabled);
    }

    // ------------------------------------------------------------------ T085: agent

    private static final class Guest implements AgentChannel.Link, AgentChannel.Host {
        final List<Integer> status = Collections.synchronizedList(new ArrayList<Integer>());
        final List<String> notices = Collections.synchronizedList(new ArrayList<String>());
        final GlobalSettings settings = new GlobalSettings();
        final AgentChannel agent;
        private final VdAgent.RxStream rx = new VdAgent.RxStream();

        Guest(File dir) {
            settings.fileXferEnabled = true;
            settings.downloadPolicy = "auto";
            agent = new AgentChannel(this, this, settings, new LogRing(100), dir);
            Thread t = new Thread(new Runnable() {
                @Override public void run() {
                    try { agent.runSender(); } catch (InterruptedException ignored) {}
                }
            }, "review-test");
            t.setDaemon(true);
            t.start();
            agent.connected(1000);
        }

        void tell(int type, byte[] payload) throws IOException {
            for (byte[] part : VdAgent.packAndChunk(type, 0L, payload)) agent.receive(part);
        }

        @Override public void start(int tokens) {}
        @Override public void tokens(int count) {}
        @Override public void data(byte[] chunk) {
            rx.feed(chunk, 0, chunk.length, new VdAgent.RxStream.MessageHandler() {
                @Override public void onMessage(int type, long opaque, byte[] payload) {
                    try {
                        if (type == VdAgent.FILE_XFER_START) {
                            tell(VdAgent.FILE_XFER_STATUS, VdAgent.encodeFileXferStatus(
                                    VdAgent.parseFileXferStart(payload).id, VdAgent.FILE_XFER_STATUS_CAN_SEND_DATA));
                        } else if (type == VdAgent.FILE_XFER_STATUS) {
                            status.add(VdAgent.parseFileXferStatus(payload).result);
                        }
                    } catch (IOException e) {
                        throw new IllegalStateException(e);
                    }
                }
            });
        }
        @Override public void onAgentState(boolean connected) {}
        @Override public void onGuestClipboard(String text) {}
        @Override public void onGuestClipboardTooLarge() {}
        @Override public void onClipboardServed() {}
        @Override public void onFileOffer(int id, String name, long size) {}
        @Override public void onNotice(String message) { notices.add(message); }
    }

    private static void testAgent(DisplayCodecTests.Checker c) throws Exception {
        File dir = Files.createTempDirectory("retespice-review").toFile();
        try {
            Guest g = new Guest(dir);
            InputStream refused = new InputStream() {
                @Override public int read() { throw new SecurityException("permission gone"); }
            };
            boolean started = true;
            for (int i = 0; i < AgentChannel.MAX_FILES + 1; i++) {
                try {
                    started = g.agent.upload("f" + i, 10, refused);
                } catch (SecurityException asBefore) {
                    /* the caller shows it */
                }
            }
            Thread.sleep(200);
            c.check("a file that cannot be read gives its place back", started);
            c.checkEq("the guest is told every time", Collections.nCopies(AgentChannel.MAX_FILES + 1,
                    VdAgent.FILE_XFER_STATUS_CANCELLED), new ArrayList<Integer>(g.status));

            for (int id = 21; id <= 22; id++) {
                g.tell(VdAgent.FILE_XFER_START, VdAgent.encodeFileXferStart(id, ".recv-notes" + id, 3));
                g.tell(VdAgent.FILE_XFER_DATA, VdAgent.encodeFileXferData(id, new byte[] { 1, 2, 3 }, 0, 3));
            }
            c.checkEq("a file named like our temporary files is kept", 2, dir.list().length);
            g.agent.close();
        } finally {
            SafetyTests.deleteTree(dir);
        }
        final int[] most = new int[1];
        VdAgent.RxStream rx = new VdAgent.RxStream();
        byte[] big = VdAgent.packMessage(VdAgent.FILE_XFER_START, 0L, new byte[4 * 1024 * 1024]);
        byte[] next = VdAgent.packMessage(VdAgent.ANNOUNCE_CAPABILITIES, 0L, new byte[8]);
        final int[] small = new int[1];
        VdAgent.RxStream.MessageHandler h = new VdAgent.RxStream.MessageHandler() {
            @Override public void onMessage(int type, long opaque, byte[] payload) {
                if (payload != null) most[0] = Math.max(most[0], payload.length);
                if (type == VdAgent.ANNOUNCE_CAPABILITIES) small[0]++;
            }
        };
        rx.feed(big, 0, big.length, h);
        rx.feed(next, 0, next.length, h);
        c.check("a control message of 4 MiB is not stored, largest " + most[0], most[0] <= 65536);
        c.checkEq("the message after it is read", 1, small[0]);
    }

    // ------------------------------------------------------------------ T086: limits for the server

    private static byte[] fill(int w, int h, int n, boolean apart) {
        byte[] b = new byte[25 + 16 * n + 20];
        SpiceProto.putI32LE(b, 12, h);
        SpiceProto.putI32LE(b, 16, w);
        b[20] = SpiceProto.CLIP_RECTS;
        SpiceProto.putU32LE(b, 21, n);
        for (int i = 0; i < n; i++) {
            int at = 25 + 16 * i;
            SpiceProto.putI32LE(b, at, apart ? i / 64 * 2 : 0);
            SpiceProto.putI32LE(b, at + 4, apart ? i % 64 * 2 : 0);
            SpiceProto.putI32LE(b, at + 8, apart ? i / 64 * 2 + 1 : h);
            SpiceProto.putI32LE(b, at + 12, apart ? i % 64 * 2 + 1 : w);
        }
        int at = 25 + 16 * n;
        b[at] = SpiceProto.BRUSH_SOLID;
        SpiceProto.putI32LE(b, at + 1, 0x123456);
        SpiceProto.putU16LE(b, at + 5, SpiceProto.ROPD_OP_PUT);
        return b;
    }

    private static void testServerLimits(DisplayCodecTests.Checker c) throws Exception {
        int w = 1920, h = 1080;
        DisplayState d = new DisplayState(DisplayBudget.forHeapMb(256));
        byte[] s = new byte[20];
        SpiceProto.putU32LE(s, 4, w);
        SpiceProto.putU32LE(s, 8, h);
        SpiceProto.putU32LE(s, 12, SpiceProto.SURFACE_FMT_32_xRGB);
        SpiceProto.putU32LE(s, 16, SpiceProto.SURFACE_FLAG_PRIMARY);
        d.handleMsg(SpiceProto.MSG_DISPLAY_SURFACE_CREATE, s);
        d.handleMsg(SpiceProto.MSG_DISPLAY_DRAW_FILL, fill(w, h, 4096, true));
        int drawn = 0;
        for (int p : d.primarySurface().pixels) if ((p & 0xFFFFFF) == 0x123456) drawn++;
        c.checkEq("4,096 separate clip rectangles are drawn", 4096, drawn);
        boolean refused = false;
        long t0 = System.nanoTime();
        try {
            d.handleMsg(SpiceProto.MSG_DISPLAY_DRAW_FILL, fill(w, h, 4096, false));
        } catch (CodecException e) {
            refused = true;
        }
        c.check("the whole screen 4,096 times in one draw is refused, ms="
                + (System.nanoTime() - t0) / 1000000L, refused);

        DisplayState.Rect[] whole = { new DisplayState.Rect(0, 0, h, w) };
        DisplayState.Rect[] holes = new DisplayState.Rect[4096];
        for (int i = 0; i < holes.length; i++) {
            int x = i % 64 * 20, y = i / 64 * 10;
            holes[i] = new DisplayState.Rect(y, x, y + 5, x + 10);
        }
        c.check("cutting thousands of holes stops at the limit", OverlayRegion.subtract(whole, holes, 32) == null);
        c.check("a few holes are cut", OverlayRegion.subtract(whole, Arrays.copyOf(holes, 1), 32).length == 2);
        c.checkEq("an area beyond 31 bits", 1L << 62, OverlayRegion.area(
                new DisplayState.Rect[] { new DisplayState.Rect(-1 << 30, -1 << 30, 1 << 30, 1 << 30) }));

        GlzDict dict = new GlzDict(4000);
        dict.put(5, new int[100], 10, 10);
        dict.put(5, new int[2000], 40, 50);
        c.check("an image too large for the dictionary does not leave the one before it", dict.find(5) == null);

        String xml = WebDavServer.xmlEscape("a\u0001b\uD800c\uFFFF\uD83D\uDE00&");
        c.checkEq("a file name cannot break the XML of its folder", "a\uFFFDb\uFFFDc\uFFFD\uD83D\uDE00&amp;", xml);
    }
}
