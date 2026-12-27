/* SPDX-License-Identifier: MIT */
package org.retespice.core;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.retespice.core.config.AppStore;
import org.retespice.core.config.ConfigStore;
import org.retespice.core.config.GlobalSettings;
import org.retespice.core.config.ImportPlan;
import org.retespice.core.config.Profile;
import org.retespice.core.diag.LogRing;
import org.retespice.core.display.DisplayBudget;
import org.retespice.core.display.DisplayState;
import org.retespice.core.proto.ServerConnector;
import org.retespice.core.proto.SpiceChannel;
import org.retespice.core.proto.SpiceProto;
import org.retespice.core.webdav.WebDavServer;

/** Connecting and stored data: RFC 0005, stages 4 and 5 (T067, T068, T075, T077). */
final class ConnectStoreTests {

    private static final Charset UTF8 = Charset.forName("UTF-8");

    private ConnectStoreTests() {}

    static void runAll(DisplayCodecTests.Checker c) throws Exception {
        testConnect(c);
        testCancelAndLimit(c);
        testNotice(c);
        File dir = Files.createTempDirectory("retespice-store").toFile();
        try {
            testStore(c, new File(dir, "a"));
            testImport(c, new File(dir, "b"));
            testLeftovers(c, new File(dir, "c"));
        } finally {
            SafetyTests.deleteTree(dir);
            testCopies(c);
    }
        testInputLimits(c);
        testIdleClients(c);
    }

    // ------------------------------------------------------------------ T067: connecting

    private static ServerConnector.Request request(int port, String password) {
        ServerConnector.Request r = new ServerConnector.Request();
        r.host = "127.0.0.1";
        r.port = port;
        r.useTls = false;
        r.password = password.toCharArray();
        r.budget = DisplayBudget.forHeapMb(64);
        r.playback = r.record = r.webdav = true;
        return r;
    }

    private static void testConnect(DisplayCodecTests.Checker c) throws Exception {
        final E2eSpiceServer server = new E2eSpiceServer(0, "pw");
        Thread t = new Thread("test-server") {
            @Override public void run() {
                try { server.runForever(); } catch (Exception ignored) {}
            }
        };
        t.setDaemon(true);
        t.start();
        LogRing log = new LogRing(64);
        ServerConnector connector = new ServerConnector(request(server.port(), "pw"), log);
        ServerConnector.Connection con = connector.connect();
        connector.close();
        boolean alive = true;
        try {
            con.main.sendAgentStart(1);
            con.main.setReadTimeout(5000);
            con.main.readMsg(new SpiceChannel.MsgHeader());
        } catch (IOException ex) {
            alive = false;
        }
        c.check("Connect: a cancel that comes too late leaves the connection alone", alive);
        c.check("Connect: main, display, inputs and cursor are open",
                con.main != null && con.display != null && con.inputs != null && con.cursor != null);
        c.check("Connect: a channel the server does not offer stays out",
                con.playback == null && con.record == null && con.webdav == null);
        c.checkEq("Connect: session id", 7777L, con.init.sessionId);
        con.close();

        server.newsBeforeChannels = true;
        con = new ServerConnector(request(server.port(), "pw"), log).connect();
        c.checkEq("Connect: the agent that starts before the channels are listed is known", "1 9",
                con.init.agentConnected + " " + con.init.agentTokens);
        c.check("Connect: and so is a change of the mouse mode",
                con.init.supportedMouseModes == SpiceProto.MOUSE_MODE_SERVER
                        && con.init.currentMouseMode == SpiceProto.MOUSE_MODE_SERVER && !con.clientMouseRequested);
        con.close();
        server.newsBeforeChannels = false;

        String error = null;
        try {
            new ServerConnector(request(server.port(), "wrong"), log).connect();
        } catch (IOException ex) {
            error = ex.getMessage();
        }
        c.check("Connect: a wrong password is refused", error != null && error.indexOf("PERMISSION_DENIED") >= 0);
    }

    /** A server that takes the connection and never answers. */
    private static void testCancelAndLimit(DisplayCodecTests.Checker c) throws Exception {
        final ServerSocket silent = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
        final int[] accepted = new int[1];
        final int[] gone = new int[1];
        Thread t = new Thread("test-silent") {
            @Override public void run() {
                try {
                    while (true) {
                        Socket s = silent.accept();
                        synchronized (gone) { accepted[0]++; gone.notifyAll(); }
                        try { while (s.getInputStream().read() >= 0) { /* until the client leaves */ } }
                        catch (IOException reset) { /* also a way to leave */ }
                        synchronized (gone) { gone[0]++; gone.notifyAll(); }
                    }
                } catch (IOException closed) { /* the test ends */ }
            }
        };
        t.setDaemon(true);
        t.start();
        try {
            for (int tls = 0; tls < 2; tls++) {
                ServerConnector.Request r = request(silent.getLocalPort(), "pw");
                r.useTls = tls == 1;
                final ServerConnector con = new ServerConnector(r, new LogRing(8));
                final int before;
                synchronized (gone) { before = accepted[0]; }
                Thread stop = new Thread() {
                    @Override public void run() {
                        // Only once the server has the connection: a slow computer needs its time to get there.
                        synchronized (gone) {
                            try { while (accepted[0] <= before) gone.wait(5000L); } catch (InterruptedException ignored) {}
                        }
                        con.close();
                    }
                };
                stop.start();
                long t0 = System.nanoTime();
                Exception got = null;
                try { con.connect(); } catch (IOException ex) { got = ex; }
                long ms = (System.nanoTime() - t0) / 1000000L;
                c.check("Cancel ends a waiting attempt at once, TLS " + r.useTls,
                        got instanceof ServerConnector.CancelledException && ms < 1500L);

                r.limitMs = 300;
                t0 = System.nanoTime();
                got = null;
                try { new ServerConnector(r, new LogRing(8)).connect(); } catch (IOException ex) { got = ex; }
                ms = (System.nanoTime() - t0) / 1000000L;
                c.check("The limit ends the whole attempt, TLS " + r.useTls,
                        got instanceof java.net.SocketTimeoutException && ms >= 250L && ms < 1500L);
            }
            ServerConnector early = new ServerConnector(request(silent.getLocalPort(), "pw"), new LogRing(8));
            early.close();
            Exception got = null;
            try { early.connect(); } catch (IOException ex) { got = ex; }
            c.check("Cancel before the start connects to nothing", got instanceof ServerConnector.CancelledException);
            synchronized (gone) {
                long end = System.currentTimeMillis() + 2000L;
                while ((gone[0] < accepted[0] || gone[0] < 4) && System.currentTimeMillis() < end) gone.wait(100L);
                // The limit may end an attempt before it has a connection.
                c.checkEq("Every socket of an ended attempt is closed", accepted[0], gone[0]);
            }
        } finally {
            silent.close();
        }
    }

    private static void testNotice(DisplayCodecTests.Checker c) throws Exception {
        SpiceChannel ch = new SpiceChannel(new SpiceChannel.SpiceTransport() {
            @Override public java.io.InputStream in() { return new java.io.ByteArrayInputStream(new byte[0]); }
            @Override public java.io.OutputStream out() { return new java.io.ByteArrayOutputStream(); }
            @Override public String tlsSummary() { return ""; }
            @Override public void setReadTimeout(int ms) {}
            @Override public void close() {}
        }, 0);
        LogRing log = new LogRing(8);
        ch.setNoticeLog(log);
        byte[] text = "keyboard channel\nis insecure".getBytes(UTF8);
        byte[] body = new byte[24 + text.length + 1];
        SpiceProto.putU32LE(body, 8, 1);
        SpiceProto.putU32LE(body, 20, text.length);
        System.arraycopy(text, 0, body, 24, text.length);
        SpiceChannel.MsgHeader h = new SpiceChannel.MsgHeader();
        h.type = SpiceProto.MSG_NOTIFY;
        SpiceChannel.SubMsgHandler none = new SpiceChannel.SubMsgHandler() {
            @Override public void onSubMsg(int type, byte[] b) {}
        };
        ch.dispatchMsg(h, body, none);
        c.check("Notice of the server is logged on one line",
                log.snapshotText().endsWith("Server warning (0): keyboard channel is insecure"));
        SpiceProto.putU32LE(body, 20, 0xFFFFFFFFL);
        ch.dispatchMsg(h, body, none);
        ch.dispatchMsg(h, new byte[5], none);
        c.checkEq("Notice with a wrong length does no harm", 2, log.size());
    }

    // ------------------------------------------------------------------ T068: store and import

    private static Profile profile(String name, String host, boolean tls) {
        return new Profile(name, host, 5900, tls, "", "");
    }

    private static void put(File f, String text) throws IOException {
        f.getParentFile().mkdirs();
        FileOutputStream out = new FileOutputStream(f);
        try { out.write(text.getBytes(UTF8)); } finally { out.close(); }
    }

    private static void testStore(DisplayCodecTests.Checker c, File dir) throws Exception {
        dir.mkdirs();
        LogRing log = new LogRing(16);
        AppStore s = new AppStore(dir, log);
        Profile a = profile("A", "a.example", true);
        Profile b = profile("B", "b.example", true);
        c.checkEq("Store: new", AppStore.Put.SAVED, s.put(a, null));
        c.checkEq("Store: second", AppStore.Put.SAVED, s.put(b, null));
        c.checkEq("Store: a new one cannot take a used name", AppStore.Put.NAME_TAKEN,
                s.put(profile("b", "evil", false), null));
        c.checkEq("Store: a rename cannot take a used name", AppStore.Put.NAME_TAKEN,
                s.put(profile("B", "a.example", true), a));
        c.check("Store: both are still there", s.profiles.size() == 2 && s.profiles.get(1) == b);
        Profile renamed = profile("a2", "a.example", true);
        c.checkEq("Store: rename", AppStore.Put.SAVED, s.put(renamed, a));
        c.check("Store: a rename keeps the place", s.profiles.get(0) == renamed);
        s.settings.webdavReadonly = false;
        s.save();
        String fp = new String(new char[31]).replace("\0", "AB:") + "CD";
        c.check("Store: trust is kept", s.trust(b, fp));

        AppStore again = new AppStore(dir, log);
        c.check("Store: read back", again.profiles.size() == 2 && !again.settings.webdavReadonly
                && fp.equals(again.pin(b)));
        again.move(again.profiles.get(1), -1);
        c.checkEq("Store: moved", "B", again.profiles.get(0).name);

        for (int i = again.profiles.size(); i < Profile.MAX_PROFILES; i++) again.put(profile("n" + i, "h", true), null);
        c.checkEq("Store: full", AppStore.Put.FULL, again.put(profile("more", "h", true), null));

        put(new File(dir, "retespice.ini"), "[x]\nhost=\0\n");
        AppStore bad = new AppStore(dir, log);
        boolean refused = false;
        try { bad.save(); } catch (IOException ex) { refused = true; }
        c.check("Store: an unreadable file is not overwritten", refused && bad.iniProtected()
                && new File(dir, "retespice.ini").length() == 11L);
    }

    private static void testImport(DisplayCodecTests.Checker c, File dir) throws Exception {
        put(new File(dir, "retespice.ini"), "[A]\nhost=a.example\nport=5900\ntls=1\n\n"
                + "[same]\nhost=s\nport=5900\ntls=1\n\n[broken]\nhost=x\nport=nope\n");
        AppStore s = new AppStore(dir, new LogRing(8));
        ImportPlan p = s.planImport("[a]\nhost=evil\nport=5900\ntls=0\n\n[same]\nhost=s\nport=5900\ntls=1\n\n"
                + "[new]\nhost=n\nport=5900\ntls=0\n\n[broken]\nhost=y\nport=1\n\n[odd]\nhost=z\nport=nope\n");
        c.check("Import: the changed connection and the lost TLS are named", p.changed.size() == 1
                && p.changed.get(0).before.host.equals("a.example") && p.changed.get(0).turnsTlsOff());
        c.check("Import: asks first", p.needsConsent());
        c.check("Import: new, same and left out are told apart", p.added.size() == 1 && p.unchanged == 1
                && p.skipped.toString().equals("[broken, odd]") && p.count() == 2);
        c.checkEq("Import: a plan changes nothing", "a.example", s.profiles.get(0).host);
        s.apply(p);
        s.save();
        AppStore back = new AppStore(dir, new LogRing(8));
        c.check("Import: applied", back.profiles.size() == 3 && back.profiles.get(0).host.equals("evil")
                && back.unreadable.toString().equals("[broken]"));
        c.check("Import: nothing to ask about a new connection only",
                !back.planImport("[other]\nhost=o\nport=5900\ntls=1\n").needsConsent());

        back.settings.scaleMode = "1:1";
        back.apply(back.planImport("[settings]\nrenderer=canvas\nscale_mode=fit\n"));
        back.save();
        AppStore drawn = new AppStore(dir, new LogRing(8));
        c.check("Import: the renderer of the file is used, other settings and connections stay",
                drawn.settings.renderer.equals("canvas") && drawn.settings.scaleMode.equals(back.settings.scaleMode)
                && !drawn.settings.scaleMode.equals("fit") && drawn.profiles.size() == 3);
        drawn.apply(drawn.planImport("[settings]\nscale_mode=fit\n"));
        c.checkEq("Import: a file without a renderer keeps the choice", "canvas", drawn.settings.renderer);
        drawn.apply(drawn.planImport("[settings]\nrenderer=auto\n"));
        c.checkEq("Import: renderer=auto goes back", "auto", drawn.settings.renderer);

        StringBuilder many = new StringBuilder();
        for (int i = 0; i < 31; i++) many.append("[m").append(i).append("]\nhost=h\nport=5900\ntls=1\n\n");
        ImportPlan full = back.planImport(many.toString());
        c.check("Import: what does not fit is counted as left out",
                full.added.size() == 29 && full.skipped.size() == 2 && full.needsConsent());

        File fresh = new File(dir, "fresh");
        fresh.mkdirs();
        AppStore first = new AppStore(fresh, new LogRing(8));
        first.apply(first.planImport("; my note\n[z]\nhost=h\nport=5900\ntls=1\ncustom=1\n"));
        c.check("Import: a first import keeps comments and unknown keys",
                first.text().indexOf("; my note") >= 0 && first.text().indexOf("custom=1") >= 0);
    }

    private static void testInputLimits(DisplayCodecTests.Checker c) {
        c.check("Host with = or # is refused", profile("a", "x=y", true).validate() != null
                && profile("a", "#x", true).validate() != null && profile("a", "fe80::1%wlan0", true).validate() == null);
        GlobalSettings g = new GlobalSettings();
        g.webdavDir = "/sdcard/x\nwebdav_readonly=0";
        List<Profile> none = new ArrayList<Profile>();
        c.check("A line break in a setting adds no setting",
                ConfigStore.parseKeep(ConfigStore.formatNew(none, g)).settings.webdavReadonly);
        c.check("Export knows secrets", ConfigStore.hasSecrets("[a]\nPassword = x\n")
                && ConfigStore.hasSecrets("[a]\nwg_conf_sealed=abc\n")
                && !ConfigStore.hasSecrets("[a]\npassword=\nhost=token\n"));
    }

    // ------------------------------------------------------------------ T075: what stays behind

    private static File old(File f) throws IOException {
        put(f, "x");
        if (!f.setLastModified(System.currentTimeMillis() - 2L * 86400000L)) throw new IOException("mtime");
        return f;
    }

    private static void testLeftovers(DisplayCodecTests.Checker c, File dir) throws Exception {
        File tmp = old(new File(dir, "s/sub/.retespice-tmp-123"));
        File kept = old(new File(dir, "s/sub/.retespice-old-123"));
        File user = old(new File(dir, "s/.retespice-tmp-notes.txt"));
        File young = new File(dir, "s/.retespice-tmp-9");
        put(young, "x");
        File outside = old(new File(dir, "out/.retespice-tmp-1"));
        Files.createSymbolicLink(new File(dir, "s/link").toPath(), outside.getParentFile().toPath());
        c.checkEq("Leftovers: one file goes", 1, Leftovers.clean(new File(dir, "s"), Leftovers.SHARED));
        c.check("Leftovers: only an old temporary file goes", !tmp.exists() && kept.exists() && user.exists()
                && young.exists() && outside.exists());

        File used = old(new File(dir, "ca/ca-1.pem"));
        File unused = old(new File(dir, "ca/ca-2.pem"));
        File foreign = old(new File(dir, "ca/mine.pem"));
        Leftovers.cleanCa(new File(dir, "ca"), "[a]\nca_path=/data/x/ca/ca-1.pem\n");
        c.check("Leftovers: only a CA file nobody uses goes", used.exists() && !unused.exists() && foreign.exists());
    }

    private static void testIdleClients(DisplayCodecTests.Checker c) throws Exception {
        File dir = Files.createTempDirectory("retespice-idle").toFile();
        try {
            final List<Long> closed = new ArrayList<Long>();
            WebDavServer w = new WebDavServer(new WebDavServer.LocalFileBackend(dir), true, new WebDavServer.TxCallback() {
                @Override public void onTxMuxFrame(byte[] f) {
                    if (SpiceProto.getU16LE(f, 8) == 0) closed.add(SpiceProto.getU64LE(f, 0));
                }
            });
            byte[] part = "GET ".getBytes(UTF8);
            for (int i = 1; i <= WebDavServer.MAX_CLIENTS + 1; i++) w.onFrame(i, part, part.length);
            c.checkEq("Shared folder: a ninth client is refused while eight are busy", "[9]", closed.toString());
            closed.clear();
            w.idleLimitMs = 100L;
            Thread.sleep(150L);
            w.onFrame(3, part, part.length);
            w.onFrame(10, part, part.length);
            c.checkEq("Shared folder: idle clients make place, a busy one stays",
                    "[1, 2, 4, 5, 6, 7, 8]", closed.toString());
        } finally {
            SafetyTests.deleteTree(dir);
        }
    }

    /** T077: other threads work with copies, so a copy that misses a field would lose a setting without a word. */
    private static void testCopies(DisplayCodecTests.Checker c) throws Exception {
        GlobalSettings a = new GlobalSettings();
        fill(a);
        for (String ff : GlobalSettings.FORM_FACTORS) fill(a.layoutFor(ff));
        GlobalSettings b = a.copy();
        c.checkEq("Settings copy has every field", "", difference(a, b));
        for (String ff : GlobalSettings.FORM_FACTORS) {
            c.checkEq("Layout copy has every field, " + ff, "", difference(a.layoutFor(ff), b.layoutFor(ff)));
            c.check("Layout copy is its own object, " + ff, a.layoutFor(ff) != b.layoutFor(ff));
        }
        DisplayState.DisplayStats s = new DisplayState.DisplayStats();
        fill(s);
        Arrays.fill(s.streamFramesByCodec, 7L);
        Arrays.fill(s.streamErrorsByCodec, 8L);
        c.checkEq("Statistics copy has every field", "", difference(s, s.copy()));
    }

    /** Gives every changeable field a value that is not its default. */
    private static void fill(Object o) throws Exception {
        for (Field f : o.getClass().getFields()) {
            if (Modifier.isFinal(f.getModifiers())) continue;
            if (f.getType() == boolean.class) f.setBoolean(o, !f.getBoolean(o));
            else if (f.getType() == int.class) f.setInt(o, f.getInt(o) + 3);
            else if (f.getType() == long.class) f.setLong(o, f.getLong(o) + 3L);
            else if (f.getType() == String.class) f.set(o, f.get(o) + "x");
            else if (f.getType() == ThemeMode.class) f.set(o, ThemeMode.DARK);
            else throw new AssertionError("new kind of field: " + f);
        }
    }

    private static String difference(Object a, Object b) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (Field f : a.getClass().getFields()) {
            if (Modifier.isStatic(f.getModifiers())) continue;
            Object x = f.get(a), y = f.get(b);
            if (x instanceof long[] ? Arrays.equals((long[]) x, (long[]) y) : x.equals(y)) continue;
            if (x instanceof GlobalSettings.FormFactorLayout) continue; // compared on its own
            sb.append(f.getName()).append(' ');
        }
        return sb.toString();
    }
}
