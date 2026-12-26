/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.app.ActivityManager;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.reteget.core.tls.X509Cert;
import org.retespice.core.Leftovers;
import org.retespice.core.Version;
import org.retespice.core.config.AppStore;
import org.retespice.core.config.GlobalSettings;
import org.retespice.core.config.Profile;
import org.retespice.core.diag.LogRing;
import org.retespice.core.display.DisplayBudget;
import org.retespice.core.proto.PemCerts;
import org.retespice.core.proto.ServerConnector;
import org.retespice.core.proto.SpiceTls;
import org.retespice.core.vault.VaultRecord;
import org.retespice.core.vault.VaultStore;
import org.retespice.core.video.VideoNegotiator;

/**
 * One attempt to connect, from the password to a running session. Owns the password and the PIN and wipes
 * them. The screen hears the result once, and only while it is in front; after cancel it hears nothing and
 * a session that came up anyway is closed.
 */
final class ConnectTask implements Runnable {

    /** Called on the UI thread. */
    interface Host {
        void onConnected();
        void onFailed(Profile p, String why, boolean openAccess);
        /** The saved password was not sent, because another certificate answered. */
        void onSavedPasswordWithheld(Profile p);
        void onCertificateQuestion(Profile p, SpiceTls.PinRequiredException question, Trust trust);
        void onPasswordSaved(boolean saved);
        /** The user trusts the certificate: starts the next attempt, which owns both secrets. */
        void connect(Profile p, String username, char[] password, char[] savePin);
    }

    /** Holds the password while the user looks at a certificate. Exactly one method must be called. */
    interface Trust {
        void yes();
        void no();
    }

    /** What every attempt needs from the app. */
    static final class App {
        final Context context;
        final AppStore store;
        final LogRing log;
        final VaultStore vault;
        final List<X509Cert> roots;

        private static App instance;

        /** UI thread. */
        static App get(Context c) {
            if (instance == null) instance = new App(c.getApplicationContext());
            return instance;
        }

        private App(Context context) {
            this.context = context;
            log = new LogRing(512);
            log.append(Version.displayTitle() + " started (Android " + Build.VERSION.RELEASE
                    + " API " + Build.VERSION.SDK_INT + ")");
            roots = loadRoots();
            store = new AppStore(context.getFilesDir(), log);
            vault = VaultKeys.store(context);
            cleanUp();
        }

        private List<X509Cert> loadRoots() {
            try {
                InputStream in = context.getResources().openRawResource(R.raw.trusted_roots);
                try {
                    List<X509Cert> certs = PemCerts.parsePemCertificates(readAll(in, Integer.MAX_VALUE));
                    log.append("Loaded " + certs.size() + " bundled root CA certificates");
                    return certs;
                } finally {
                    in.close();
                }
            } catch (Exception e) {
                log.append("Failed to load bundled roots: " + e.getMessage());
                return new ArrayList<X509Cert>();
            }
        }

        private void cleanUp() {
            if (store.iniProtected()) return; // which CA files are in use is not known
            final String ini = store.text();
            new Thread("retespice-cleanup") {
                @Override public void run() {
                    File files = context.getFilesDir();
                    int n = Leftovers.cleanCa(new File(files, "ca"), ini)
                            + Leftovers.clean(new File(files, "received"), Leftovers.RECEIVED);
                    if (n > 0) log.append("Deleted " + n + " unused file(s)");
                }
            }.start();
        }
    }

    static final int MAX_PEM_BYTES = 256 * 1024;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final App app;
    private final Profile p;
    private final String username;
    private final char[] password;
    private final char[] savePin;
    private final VaultRecord saved;
    private final SpiceTls.CertBinding certs;
    private final ServerConnector.Request request = new ServerConnector.Request();
    private final ServerConnector connector;
    private GlobalSettings settings;

    /* UI thread */
    private Host host;
    private boolean inFront = true;
    private Result pending;

    /**
     * @param savePin saves the password under this PIN once every channel is in; null does not save
     * @param saved   the record the password came from, or null when it was typed
     */
    ConnectTask(App app, Host host, Profile p, String username, char[] password, char[] savePin, VaultRecord saved) {
        this.app = app;
        this.host = host;
        this.p = p.copy();
        this.username = username;
        this.password = password;
        this.savePin = savePin;
        this.saved = saved;
        this.certs = !p.useTls || savePin == null && saved == null ? null
                : new SpiceTls.CertBinding(saved == null ? null : saved.fingerprint);
        this.connector = new ServerConnector(request, app.log);
    }

    void start() {
        settings = app.store.settings.copy(); // the screen may change them meanwhile
        request.pin = p.useTls ? app.store.pin(p) : null;
        new Thread(this, "retespice-connect").start();
    }

    void cancel() {
        host = null;
        connector.close();
        Result r = pending;
        pending = null;
        if (r != null) r.discard();
    }

    /** A result that comes while the screen is behind another app waits until it is back. */
    void setInFront(boolean front) {
        inFront = front;
        if (front && pending != null) deliver(pending);
    }

    private abstract static class Result {
        abstract void tell(Host h);
        /** Nobody is there to hear it. */
        void discard() {}
    }

    private void post(final Result r) {
        ui.post(new Runnable() {
            @Override public void run() { deliver(r); }
        });
    }

    private void deliver(Result r) {
        pending = null;
        if (host == null) {
            r.discard();
        } else if (!inFront) {
            pending = r;
        } else {
            Host h = host;
            host = null;
            r.tell(h);
        }
    }

    @Override public void run() {
        ServerConnector.Connection con = null;
        SpiceSession session = null;
        try {
            File sharedDir = fillRequest();
            con = connector.connect();
            if (savePin != null) savePassword();
            session = createSession(con, sharedDir);
            SpiceSession.setActive(session);
            session.start();
            app.log.append("Connected " + p.name + " (" + con.display.tlsSummary()
                    + ", auth=" + con.main.authMech()
                    + ", inputs=" + (con.inputs != null)
                    + ", cursor=" + (con.cursor != null)
                    + ", playback=" + (con.playback != null)
                    + ", record=" + (con.record != null)
                    + ", webdav=" + (con.webdav != null) + ")");
            final SpiceSession up = session;
            post(new Result() {
                @Override void tell(Host h) { h.onConnected(); }
                @Override void discard() { up.close(); }
            });
        } catch (ServerConnector.CancelledException ex) {
            app.log.append("Connecting to " + p.host + ":" + p.port + " cancelled");
        } catch (final Throwable ex) {
            if (session != null) session.close();
            else if (con != null) con.close();
            report(ex);
        } finally {
            wipe(password);
            wipe(savePin);
        }
    }

    private File fillRequest() throws IOException {
        boolean canRecord = Build.VERSION.SDK_INT < 23 || PermissionModern.hasRecordAudio(app.context);
        File sharedDir = null;
        if (settings.webdavEnabled) {
            String dir = settings.webdavDir;
            sharedDir = dir.length() > 0 ? new File(dir) : new File(app.context.getFilesDir(), "shared");
            if (!sharedDir.exists()) sharedDir.mkdirs();
        }
        int decoders = Build.VERSION.SDK_INT >= 16 ? MediaCodecModern.probeDecodableMask() : 0;
        app.log.append("[Video] Probed decoders: " + VideoNegotiator.maskText(decoders));
        ServerConnector.Request r = request;
        r.host = p.host;
        r.port = p.port;
        r.useTls = p.useTls;
        r.username = username;
        r.password = password;
        r.anchors = p.useTls ? anchors() : null;
        r.certs = certs;
        r.playback = settings.audioPlaybackEnabled;
        r.opus = r.playback && Build.VERSION.SDK_INT >= 21 && OpusModern.probeOpusDecoder();
        r.record = settings.audioRecordEnabled && canRecord;
        r.webdav = sharedDir != null;
        r.videoDecoders = decoders;
        r.streamReport = settings.streamReport;
        r.compression = settings.preferredCompression;
        ActivityManager am = (ActivityManager) app.context.getSystemService(Context.ACTIVITY_SERVICE);
        r.budget = DisplayBudget.forHeapMb(am != null ? am.getMemoryClass() : 64);
        return sharedDir;
    }

    private List<X509Cert> anchors() throws IOException {
        if (p.caPath.length() == 0) return app.roots;
        File f = new File(p.caPath);
        if (!f.exists()) throw new IOException("CA PEM not found: " + p.caPath);
        InputStream in = new FileInputStream(f);
        try {
            return PemCerts.parsePemCertificates(readAll(in, MAX_PEM_BYTES));
        } finally {
            in.close();
        }
    }

    private static byte[] readAll(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        for (int n = in.read(buf); n >= 0; n = in.read(buf)) {
            out.write(buf, 0, n);
            if (out.size() > maxBytes) throw new IOException("file exceeds " + maxBytes + " bytes");
        }
        return out.toByteArray();
    }

    private void savePassword() {
        boolean kept = false;
        try {
            app.vault.save(savePin, p, certs == null ? "" : certs.fingerprint(), username, password);
            kept = true;
        } catch (Exception ex) {
            app.log.append("Password not saved: " + ex.getClass().getSimpleName());
        }
        final boolean ok = kept;
        ui.post(new Runnable() {
            @Override public void run() { if (host != null) host.onPasswordSaved(ok); }
        });
    }

    private SpiceSession createSession(ServerConnector.Connection c, File sharedDir) {
        Runnable persist = new Runnable() {
            @Override public void run() {
                try { app.store.save(); } catch (IOException ex) { /* the store has logged it */ }
            }
        };
        SpiceSession s = new SpiceSession(p, app.store.settings, app.log, request.budget,
                c.main, c.display, c.inputs, c.cursor, c.playback, c.record, c.webdav,
                c.webdav != null ? sharedDir : null, c.init, c.channels, persist,
                request.videoDecoders, new File(app.context.getFilesDir(), "received"));
        if (c.clientMouseRequested) s.inputs.clientMouseRequested();
        s.openAccess = openAccess();
        return s;
    }

    private boolean openAccess() { return password.length == 0 && username.length() == 0; }

    private void report(Throwable ex) {
        final SpiceTls.PinRequiredException question = SpiceTls.findPinException(ex);
        if (saved != null && (question != null || SpiceTls.isCertBindingFailure(ex))) {
            app.log.append("Saved password withheld: certificate of " + p.host + ":" + p.port + " changed");
            post(new Result() {
                @Override void tell(Host h) { h.onSavedPasswordWithheld(p); }
            });
            return;
        }
        if (question != null) {
            app.log.append("TLS cert prompt for " + p.host + ":" + p.port + " changed=" + question.changed);
            final Retry retry = new Retry(password.clone(), savePin == null ? null : savePin.clone());
            post(new Result() {
                @Override void tell(Host h) {
                    retry.host = h;
                    h.onCertificateQuestion(p, question, retry);
                }
                @Override void discard() { retry.no(); }
            });
            return;
        }
        final boolean open = openAccess();
        final String why = ex instanceof OutOfMemoryError ? "out of memory"
                : ex instanceof ServerConnector.NoDisplayException
                ? app.context.getString(R.string.toast_no_display_channel) : String.valueOf(ex.getMessage());
        app.log.append("Connect failed (" + p.host + ":" + p.port + "): " + why);
        post(new Result() {
            @Override void tell(Host h) { h.onFailed(p, why, open); }
        });
    }

    private final class Retry implements Trust {
        private final char[] pw;
        private final char[] pin;
        Host host;

        Retry(char[] pw, char[] pin) {
            this.pw = pw;
            this.pin = pin;
        }

        @Override public void yes() {
            host.connect(p, username, pw, pin);
        }

        @Override public void no() {
            wipe(pw);
            wipe(pin);
        }
    }

    private static void wipe(char[] secret) {
        if (secret != null) Arrays.fill(secret, '\0');
    }
}
