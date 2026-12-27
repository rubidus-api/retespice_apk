/* SPDX-License-Identifier: MIT */
package org.retespice.core.config;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.retespice.core.AtomicFiles;
import org.retespice.core.diag.LogRing;

/**
 * The saved connections, settings and trusted certificates. One per process: with one per screen, an
 * older screen would write its own old list over newer changes. The list belongs to the UI thread.
 */
public final class AppStore {

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final int MAX_PINS_BYTES = 256 * 1024;

    public enum Put { SAVED, NAME_TAKEN, FULL }

    public final List<Profile> profiles = new ArrayList<Profile>();
    /** Sections this version cannot read. They stay in the file until the user deletes them. */
    public final List<String> unreadable = new ArrayList<String>();
    public final GlobalSettings settings;

    private final File iniFile;
    private final File pinsFile;
    private final LogRing log;
    private final Set<String> dropped = new HashSet<String>();
    private String text = "";
    private boolean iniProtected;
    private TlsPinStore pins = new TlsPinStore();
    private boolean pinsProtected;

    public AppStore(File dir, LogRing log) {
        this.iniFile = new File(dir, "retespice.ini");
        this.pinsFile = new File(dir, "tls_pins.txt");
        this.log = log;
        GlobalSettings loaded = new GlobalSettings();
        if (iniFile.exists()) {
            try {
                ConfigStore.ParseResult pr = ConfigStore.parseKeep(read(iniFile, ConfigStore.MAX_FILE_BYTES));
                profiles.addAll(pr.profiles);
                unreadable.addAll(pr.keptUnreadableSections);
                loaded = pr.settings;
                text = pr.originalText;
            } catch (Exception e) {
                iniProtected = true;
                log.append("INI load error (file protected from overwrite): " + e.getMessage());
            }
        }
        settings = loaded;
        if (pinsFile.exists()) {
            try {
                pins = TlsPinStore.parse(read(pinsFile, MAX_PINS_BYTES));
            } catch (Exception e) {
                /* Kept on disk: overwriting it would make changed certificates look like new servers. */
                pinsProtected = true;
                log.append("TLS pin store load error (file protected from overwrite): " + e.getMessage());
            }
        }
    }

    /** True when the file could not be read and is therefore never written. */
    public boolean iniProtected() { return iniProtected; }
    public boolean pinsProtected() { return pinsProtected; }

    /** The file as it would be written now. */
    public synchronized String text() {
        return text.length() == 0 ? ConfigStore.formatNew(profiles, settings)
                : ConfigStore.updateInPlace(text, profiles, settings, dropped);
    }

    public synchronized void save() throws IOException { write(text()); }

    private void write(String next) throws IOException {
        if (iniProtected) throw new IOException("the connection file could not be read and is protected");
        try {
            AtomicFiles.write(iniFile, next.getBytes(UTF8), true);
        } catch (IOException e) {
            log.append("INI save failed: " + e.getMessage());
            throw e;
        }
        text = next;
        dropped.clear();
    }

    /**
     * Changes the list only; call save next.
     * @param edited the entry np takes the place of, or null for a new one
     */
    public Put put(Profile np, Profile edited) {
        Profile other = ImportPlan.find(profiles, np.name);
        if (other != null && other != edited || ImportPlan.contains(unreadable, np.name)) return Put.NAME_TAKEN;
        int at = edited == null ? -1 : profiles.indexOf(edited);
        if (at >= 0) {
            profiles.set(at, np);
        } else {
            if (profiles.size() >= Profile.MAX_PROFILES) return Put.FULL;
            profiles.add(np);
        }
        return Put.SAVED;
    }

    public synchronized void dropUnreadable(String name) {
        unreadable.remove(name);
        dropped.add(name);
    }

    /** Writes the new order first; the list changes only when the file did. */
    public synchronized void move(Profile p, int dir) throws IOException {
        String moved = ConfigStore.moveProfile(text(), p.name, dir);
        List<Profile> order = ConfigStore.parseKeep(moved).profiles;
        write(moved);
        profiles.clear();
        profiles.addAll(order);
    }

    public ImportPlan planImport(String fileText) {
        return new ImportPlan(profiles, unreadable, ConfigStore.parseKeep(fileText));
    }

    /** Changes the list, and the renderer if the file names one; call save next. */
    public synchronized void apply(ImportPlan plan) {
        plan.apply(profiles);
        if (plan.file.hasRenderer) settings.renderer = plan.file.settings.renderer;
        if (text.length() == 0 && !iniProtected) {
            text = plan.file.originalText; // a first import keeps its comments and unknown keys
            unreadable.addAll(plan.file.keptUnreadableSections);
        }
    }

    public synchronized String pin(Profile p) { return pins.get(p.host, p.port); }

    /** @return false when it holds only until the app closes */
    public synchronized boolean trust(Profile p, String fingerprint) {
        pins.put(p.host, p.port, fingerprint);
        if (pinsProtected) return false;
        try {
            AtomicFiles.write(pinsFile, pins.format().getBytes(UTF8), true);
            return true;
        } catch (IOException e) {
            log.append("TLS pin store save error: " + e.getMessage());
            return false;
        }
    }

    private static String read(File f, int maxBytes) throws IOException {
        if (f.length() > maxBytes) throw new IOException("file exceeds " + maxBytes + " bytes");
        InputStream in = new FileInputStream(f);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int n = in.read(buf); n >= 0; n = in.read(buf)) out.write(buf, 0, n);
            return new String(out.toByteArray(), UTF8);
        } finally {
            in.close();
        }
    }
}
