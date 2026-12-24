/* SPDX-License-Identifier: MIT */
package org.retespice.core.vault;

import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.retespice.core.config.Profile;

/**
 * Saved passwords, one file per connection, in a directory that is never backed up.
 * A file is replaced in one step and its old device key is deleted only afterwards, so a crash
 * leaves either the old or the new password usable. Keys without a file are swept by prune().
 */
public final class VaultStore {
    /** Too many wrong PINs; try again after waitMs. */
    public static final class DelayException extends Exception {
        public final long waitMs;

        DelayException(long waitMs) {
            super("too many wrong PINs, wait " + (waitMs + 999L) / 1000L + " s");
            this.waitMs = waitMs;
        }
    }

    static final int FREE_FAILURES = 5;
    static final long FIRST_DELAY_MS = 30000L;
    static final long MAX_DELAY_MS = 900000L;

    private final File dir;
    private final DeviceKeys keys;
    private final SecureRandom rnd = new SecureRandom();
    /** One key derivation at a time. Never held while waiting for the file lock's owner to derive. */
    private final Object work = new Object();
    private final Object files = new Object();
    /** Device keys of seals that have no file yet; prune() must leave them alone. */
    private boolean sealing;

    public VaultStore(File dir, DeviceKeys keys) {
        this.dir = dir;
        this.keys = keys;
    }

    /** The usable record of this connection, or null when there is none for exactly this server. */
    public VaultRecord find(Profile p) {
        synchronized (files) {
            VaultRecord r = readOrNull(file(p.name, ".rec"));
            return r != null && r.matches(p) && VaultPolicy.canStore(p) ? r : null;
        }
    }

    public void save(char[] pin, Profile p, String fingerprint, String username, char[] password) throws Exception {
        synchronized (work) {
            synchronized (files) { sealing = true; }
            try {
                commit(p.name, VaultRecord.seal(keys, rnd, pin, p, fingerprint, username, password));
            } finally {
                synchronized (files) { sealing = false; }
            }
        }
    }

    private void commit(String name, VaultRecord r) throws Exception {
        synchronized (files) {
            File f = file(name, ".rec");
            VaultRecord old = readOrNull(f);
            boolean ok = false;
            try {
                if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("cannot create the vault directory");
                write(f, r.encode(), true);
                ok = true;
            } finally {
                if (!ok) keys.delete(r.alias());
            }
            file(name, ".try").delete();
            if (old != null) deleteKey(old);
        }
    }

    /** Opens the saved password. The try is counted before it is checked, so killing the app gains nothing. */
    public VaultRecord.Secret open(char[] pin, Profile p, long nowMs) throws Exception {
        synchronized (work) {
            VaultRecord r;
            int failures;
            byte[] before;
            File tries = file(p.name, ".try");
            synchronized (files) {
                r = find(p);
                if (r == null) throw new IOException("no saved password for this connection");
                long wait = waitMs(tries, nowMs);
                if (wait > 0L) throw new DelayException(wait);
                before = tries.isFile() ? read(tries, 64) : null;
                failures = failures(before) + 1;
                write(tries, (failures + " " + nowMs).getBytes(ASCII), false);
            }
            boolean counted = false;
            long t0 = System.nanoTime();
            try {
                VaultRecord.Secret s = r.open(keys, pin);
                before = null;
                return s;
            } catch (VaultRecord.WrongPinException wrong) {
                counted = true;
                // The wait starts when the answer is known: on a slow device the check itself takes long.
                long end = nowMs + (System.nanoTime() - t0) / 1000000L;
                synchronized (files) { write(tries, (failures + " " + end).getBytes(ASCII), false); }
                throw wrong;
            } finally {
                if (!counted) {
                    // Opened, or the device key failed: neither is a wrong PIN.
                    synchronized (files) {
                        if (before == null) tries.delete(); else write(tries, before, false);
                    }
                }
            }
        }
    }

    /** How long this connection still refuses a PIN. A changed clock never makes it longer than the full delay. */
    public long waitMs(Profile p, long nowMs) {
        synchronized (files) { return waitMs(file(p.name, ".try"), nowMs); }
    }

    private static long waitMs(File tries, long nowMs) {
        try {
            if (!tries.isFile()) return 0L;
            byte[] raw = read(tries, 64);
            int failures = failures(raw);
            if (failures < FREE_FAILURES) return 0L;
            long delay = Math.min(MAX_DELAY_MS, FIRST_DELAY_MS << Math.min(10, failures - FREE_FAILURES));
            String s = new String(raw, ASCII);
            long since = nowMs - Long.parseLong(s.substring(s.indexOf(' ') + 1));
            return since < 0L ? delay : Math.max(0L, delay - since);
        } catch (Exception damaged) {
            return 0L;
        }
    }

    private static int failures(byte[] raw) {
        if (raw == null) return 0;
        try {
            String s = new String(raw, ASCII);
            return Math.max(0, Integer.parseInt(s.substring(0, s.indexOf(' '))));
        } catch (RuntimeException damaged) {
            return FREE_FAILURES;
        }
    }

    /** Keeps the saved password when only the name of a connection changes. */
    public void rename(Profile from, Profile to) throws IOException {
        synchronized (files) {
            File a = file(from.name, ".rec"), b = file(to.name, ".rec");
            if (a.equals(b) || find(from) == null) return;
            VaultRecord replaced = readOrNull(b);
            if (!a.renameTo(b)) throw new IOException("cannot rename the saved password");
            File t = file(to.name, ".try");
            t.delete();
            file(from.name, ".try").renameTo(t);
            if (replaced != null) deleteKey(replaced);
        }
    }

    public void delete(Profile p) {
        synchronized (files) {
            File f = file(p.name, ".rec");
            VaultRecord r = readOrNull(f);
            if (r != null) deleteKey(r);
            f.delete();
            file(p.name, ".try").delete();
        }
    }

    /**
     * Removes passwords whose connection is gone or now points to another server, and device keys no
     * file uses. Call only with a complete list of connections. Returns how many passwords went.
     */
    public int prune(List<Profile> profiles) {
        synchronized (files) {
            File[] all = dir.listFiles();
            if (all == null || sealing) return 0;
            Set<String> keep = new HashSet<String>();
            Set<String> aliases = new HashSet<String>();
            boolean allReadable = true;
            for (int i = 0; i < profiles.size(); i++) {
                Profile p = profiles.get(i);
                File f = file(p.name, ".rec");
                if (!f.isFile()) continue;
                VaultRecord r = readOrNull(f);
                if (r == null) {
                    allReadable = false; // keep an unreadable file and every key: it may be a passing error
                } else if (r.matches(p) && VaultPolicy.canStore(p)) {
                    aliases.add(r.alias());
                } else {
                    continue;
                }
                keep.add(f.getName());
                keep.add(file(p.name, ".try").getName());
            }
            int removed = 0;
            for (int i = 0; i < all.length; i++) {
                if (keep.contains(all[i].getName())) continue;
                if (all[i].delete() && all[i].getName().endsWith(".rec")) removed++;
            }
            if (allReadable) {
                try {
                    List<String> have = keys.aliases();
                    for (int i = 0; i < have.size(); i++) {
                        String a = have.get(i);
                        if (a.startsWith(VaultRecord.ALIAS_PREFIX) && !aliases.contains(a)) keys.delete(a);
                    }
                } catch (Exception retriedNextTime) {
                    // an unused key opens nothing without its file
                }
            }
            return removed;
        }
    }

    private void deleteKey(VaultRecord r) {
        try { keys.delete(r.alias()); } catch (Exception sweptByPrune) { /* no file uses it any more */ }
    }

    private static final Charset ASCII = Charset.forName("US-ASCII");

    private File file(String name, String ext) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256")
                    .digest(name.toLowerCase(Locale.US).getBytes(Charset.forName("UTF-8")));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 16; i++) {
                sb.append(Character.forDigit(h[i] >> 4 & 15, 16)).append(Character.forDigit(h[i] & 15, 16));
            }
            return new File(dir, sb.append(ext).toString());
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static VaultRecord readOrNull(File f) {
        try {
            return f.isFile() ? VaultRecord.parse(read(f, VaultRecord.MAX_BYTES)) : null;
        } catch (IOException damaged) {
            return null;
        }
    }

    private static byte[] read(File f, int max) throws IOException {
        long n = f.length();
        if (n > max) throw new IOException("vault file too large");
        byte[] b = new byte[(int) n];
        DataInputStream in = new DataInputStream(new FileInputStream(f));
        try { in.readFully(b); } finally { in.close(); }
        return b;
    }

    /** @param flush waits for the disk, for data a power cut must not lose; a killed app loses neither kind */
    private static void write(File f, byte[] data, boolean flush) throws IOException {
        File tmp = new File(f.getPath() + ".tmp");
        boolean ok = false;
        try {
            FileOutputStream out = new FileOutputStream(tmp);
            try {
                out.write(data);
                if (flush) out.getFD().sync();
            } finally {
                out.close();
            }
            if (!java.util.Arrays.equals(data, read(tmp, VaultRecord.MAX_BYTES))) throw new IOException("vault write check failed");
            if (!tmp.renameTo(f)) throw new IOException("cannot replace the vault file");
            ok = true;
        } finally {
            if (!ok) tmp.delete();
        }
    }
}
