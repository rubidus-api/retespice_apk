/* SPDX-License-Identifier: MIT */
package org.retespice.core.vault;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.reteget.core.tls.CertificatePolicy;
import org.reteget.core.tls.X509Cert;
import org.retespice.core.config.Profile;
import org.retespice.core.proto.SpiceTls;

/** Password vault (R2.7). All secrets are made at run time. */
public final class VaultTests {
    public interface Checker {
        void check(String name, boolean cond);
        void checkEq(String name, Object expected, Object actual);
    }

    private static final class FakeKeys implements DeviceKeys {
        final Map<String, byte[]> keys = new TreeMap<String, byte[]>();
        boolean broken;

        @Override public synchronized void create(String alias) {
            byte[] k = new byte[32];
            new SecureRandom().nextBytes(k);
            keys.put(alias, k);
        }
        @Override public synchronized byte[] hmac(String alias, byte[] data) throws Exception {
            if (broken) throw new IllegalStateException("keystore busy");
            if (!keys.containsKey(alias)) throw new KeyLostException("no key");
            Mac m = Mac.getInstance("HmacSHA256");
            m.init(new SecretKeySpec(keys.get(alias), "HmacSHA256"));
            return m.doFinal(data);
        }
        @Override public synchronized void delete(String alias) { keys.remove(alias); }
        @Override public synchronized List<String> aliases() { return new ArrayList<String>(keys.keySet()); }
    }

    private static final String FP;
    static {
        StringBuilder sb = new StringBuilder("AB");
        for (int i = 1; i < 32; i++) sb.append(":CD");
        FP = sb.toString();
    }

    private VaultTests() {}

    private static char[] digits(int n) {
        SecureRandom r = new SecureRandom();
        char[] c = new char[n];
        for (int i = 0; i < n; i++) c[i] = (char) ('0' + r.nextInt(10));
        return c;
    }

    private static Profile profile(String name, String host, boolean tls) {
        return new Profile(name, host, 5900, tls, "", "");
    }

    private static String open(VaultStore v, char[] pin, Profile p, long now) {
        try {
            VaultRecord.Secret s = v.open(pin, p, now);
            return s.username + "/" + new String(s.password);
        } catch (Exception e) {
            return e.getClass().getSimpleName();
        }
    }

    private static File only(File dir, String ext) {
        File found = null;
        for (File f : dir.listFiles()) if (f.getName().endsWith(ext)) found = f;
        return found;
    }

    public static void runAll(Checker c) throws Exception {
        policy(c);
        File root = new File("/dev/shm").canWrite() // a busy disk makes every flush take seconds
                ? Files.createTempDirectory(new File("/dev/shm").toPath(), "vault").toFile()
                : Files.createTempDirectory("vault").toFile();
        try {
            parallel(c, root);
        } finally {
            for (File d : root.listFiles()) {
                for (File f : d.listFiles()) f.delete();
                d.delete();
            }
            root.delete();
        }
    }

    /** The groups share nothing, and the key derivation makes each of them slow. */
    private static void parallel(final Checker out, final File root) throws Exception {
        final Checker c = new Checker() {
            @Override public void check(String name, boolean cond) { synchronized (out) { out.check(name, cond); } }
            @Override public void checkEq(String name, Object e, Object a) { synchronized (out) { out.checkEq(name, e, a); } }
        };
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(4);
        try {
            List<java.util.concurrent.Future<Void>> runs = new ArrayList<java.util.concurrent.Future<Void>>();
            for (int i = 0; i < 4; i++) {
                final int group = i;
                runs.add(pool.submit(new java.util.concurrent.Callable<Void>() {
                    @Override public Void call() throws Exception {
                        if (group == 0) format(c);
                        else if (group == 1) store(c, new File(root, "a"));
                        else if (group == 2) delay(c, new File(root, "b"));
                        else changes(c, new File(root, "c"));
                        return null;
                    }
                }));
            }
            for (java.util.concurrent.Future<Void> r : runs) r.get();
        } finally {
            pool.shutdownNow();
        }
    }

    private static void policy(Checker c) {
        for (int n = 0; n <= 21; n++) {
            c.checkEq("PIN of " + n + " digits", n >= 6 && n <= 19, VaultPolicy.isValidPin(digits(n)));
        }
        c.check("largest 19-digit PIN", VaultPolicy.isValidPin("9999999999999999999".toCharArray()));
        for (String bad : new String[] { "12345 ", "+123456", "-123456", "12345a", "\uFF11\uFF12\uFF13\uFF14\uFF15\uFF16" }) {
            c.check("PIN refused: " + bad, !VaultPolicy.isValidPin(bad.toCharArray()));
        }
        for (String h : new String[] { "10.0.0.1", "10.255.255.255", "172.16.0.1", "172.31.9.9", "192.168.1.20",
                "127.0.0.1", "::1", "fd12:3456::7", "fe80::1", "fe80::1%wlan0" }) {
            c.check("private " + h, VaultPolicy.isPrivateAddress(h));
        }
        for (String h : new String[] { "", "11.0.0.1", "172.15.0.1", "172.32.0.1", "192.169.1.1", "8.8.8.8", "169.254.1.1",
                "10.1", "10.0.0.256", "010.0.0.1", "192.168.1.1.example.com", "10.0.0.1 ", "nas.local", "localhost",
                "2001:db8::1", "::ffff:8.8.8.8", "::", "fe80", "a:b", "192.168.1.1:80", "%:1" }) {
            c.check("not private " + h, !VaultPolicy.isPrivateAddress(h));
        }
        c.check("TLS to a name may be stored", VaultPolicy.canStore(profile("a", "vm.example", true)));
        c.check("plaintext to a name may not", !VaultPolicy.canStore(profile("a", "vm.example", false)));
        c.check("plaintext to a private address may", VaultPolicy.canStore(profile("a", "192.168.0.9", false)));
    }

    /** Rebuilds the key with a separate PBKDF2 loop and the JDK's own AES-GCM. */
    private static void format(Checker c) throws Exception {
        FakeKeys keys = new FakeKeys();
        char[] pin = digits(19);
        pin[0] = '0';
        Profile p = profile("a", "VM.example", true);
        VaultRecord r = VaultRecord.seal(keys, new SecureRandom(), pin, p, FP, "\uC0AC\uC6A9\uC790", "p\u00E4ss \uC554\uD638".toCharArray());
        byte[] raw = r.encode();
        byte[] id = Arrays.copyOfRange(raw, 8, 24), salt = Arrays.copyOfRange(raw, 24, 56), nonce = Arrays.copyOfRange(raw, 56, 68);
        int box = raw.length - (4 + 256 + 256 + 16);
        Mac m = Mac.getInstance("HmacSHA256");
        m.init(new SecretKeySpec(new String(pin).getBytes("US-ASCII"), "HmacSHA256"));
        m.update(salt);
        byte[] u = m.doFinal(new byte[] { 0, 0, 0, 1 }), t = u.clone();
        for (int i = 1; i < 600000; i++) {
            u = m.doFinal(u);
            for (int k = 0; k < 32; k++) t[k] ^= u[k];
        }
        m.init(new SecretKeySpec(keys.keys.values().iterator().next(), "HmacSHA256"));
        m.update("retespice vault v1 kek".getBytes("US-ASCII"));
        m.update(id);
        Cipher g = Cipher.getInstance("AES/GCM/NoPadding");
        g.init(Cipher.DECRYPT_MODE, new SecretKeySpec(m.doFinal(t), "AES"), new GCMParameterSpec(128, nonce));
        g.updateAAD(raw, 0, box);
        byte[] plain = g.doFinal(raw, box, raw.length - box);
        c.checkEq("independent decryption", "\uC0AC\uC6A9\uC790p\u00E4ss \uC554\uD638",
                new String(plain, 4, plain[0] + plain[2], "UTF-8"));
        String latin = new String(raw, "ISO-8859-1");
        c.check("no secret in the record", !latin.contains(new String(pin)) && !latin.contains("ss "));
        c.checkEq("record size does not show the password length", raw.length, VaultRecord.seal(keys, new SecureRandom(),
                pin, p, FP, "", new char[] { 'x' }).encode().length);

        // One flipped bit in every field: magic, iterations, id, salt, nonce, tls, port, host, fingerprint, box, tag.
        int[] at = { 0, 7, 8, 24, 56, 68, 70, 73, 90, box, raw.length - 1 };
        int opened = 0;
        for (int i = 0; i < at.length; i++) {
            byte[] bad = raw.clone();
            bad[at[i]] ^= 1;
            try {
                VaultRecord.parse(bad).open(keys, pin);
                opened++;
            } catch (Exception refused) { /* expected */ }
        }
        c.checkEq("altered records opened", 0, opened);
        int parsed = 0;
        for (int n = 0; n < raw.length; n += 13) {
            try { VaultRecord.parse(Arrays.copyOf(raw, n)); parsed++; } catch (java.io.IOException refused) { /* expected */ }
        }
        try { VaultRecord.parse(Arrays.copyOf(raw, raw.length + 1)); parsed++; } catch (java.io.IOException refused) { /* expected */ }
        c.checkEq("cut or extended records accepted", 0, parsed);

        int before = keys.keys.size();
        boolean refused = false;
        try {
            VaultRecord.seal(keys, new SecureRandom(), pin, p, FP, "", new char[300]);
        } catch (java.io.IOException tooLong) { refused = true; }
        c.check("too long password refused, no key left", refused && keys.keys.size() == before);
        refused = false;
        try { VaultRecord.seal(keys, new SecureRandom(), pin, p, "", "", new char[] { 'x' }); }
        catch (IllegalArgumentException noCert) { refused = true; }
        c.check("TLS password needs a certificate", refused && keys.keys.size() == before);
    }

    private static void store(Checker c, File dir) throws Exception {
        FakeKeys keys = new FakeKeys();
        VaultStore v = new VaultStore(dir, keys);
        Profile a = profile("A", "10.0.0.5", false), b = profile("B", "vm.example", true);
        char[] pinA = "012345".toCharArray(), pinB = digits(8);
        c.check("nothing stored at first", v.find(a) == null);
        v.save(pinA, a, "", "", "one".toCharArray());
        v.save(pinB, b, FP, "user", "two".toCharArray());
        c.checkEq("each connection opens with its own PIN", "/one user/two", open(v, pinA, a, 0) + " " + open(v, pinB, b, 0));
        c.checkEq("the other connection's PIN does not", "WrongPinException", open(v, pinB, a, 0));
        c.checkEq("leading zero counts", "WrongPinException", open(v, "12345".toCharArray(), a, 0));
        c.checkEq("two keys", 2, keys.keys.size());
        VaultStore again = new VaultStore(dir, keys);
        c.checkEq("opens after a restart", "/one", open(again, pinA, a, 0));
        c.checkEq("another device's keys do not open it", "KeyLostException", open(new VaultStore(dir, new FakeKeys()), pinA, a, 0));
        c.checkEq("fingerprint kept", FP, v.find(b).fingerprint);

        char[] pin2 = digits(6);
        pin2[0] = '9';
        v.save(pin2, a, "", "", "new".toCharArray());
        c.checkEq("replaced: new PIN, old PIN, keys", "/new WrongPinException 2",
                open(v, pin2, a, 0) + " " + open(v, pinA, a, 0) + " " + keys.keys.size());

        // A write that cannot finish keeps the old password and leaves no key behind.
        File blocker = new File(only(dir, ".rec").getPath() + ".tmp");
        for (File f : dir.listFiles()) if (f.getName().endsWith(".rec")) new File(f.getPath() + ".tmp").mkdir();
        boolean failed = false;
        try { v.save(pinA, a, "", "", "lost".toCharArray()); } catch (java.io.IOException e) { failed = true; }
        for (File f : dir.listFiles()) if (f.isDirectory()) f.delete();
        c.check("failed write reported", failed && !blocker.exists());
        c.checkEq("old password survives a failed write", "/new 2", open(v, pin2, a, 0) + " " + keys.keys.size());
    }

    private static void delay(Checker c, File dir) throws Exception {
        FakeKeys keys = new FakeKeys();
        VaultStore v = new VaultStore(dir, keys);
        final Profile a = profile("A", "10.0.0.5", false), b = profile("B", "10.0.0.6", false);
        char[] pin = "123456".toCharArray(), bad = "654321".toCharArray();
        v.save(pin, a, "", "", "one".toCharArray());
        v.save(pin, b, "", "", "two".toCharArray());
        long now = 1000000L;
        keys.broken = true;
        for (int i = 0; i < 6; i++) open(v, pin, a, now);
        keys.broken = false;
        c.checkEq("device key errors are not wrong PINs", 0L, v.waitMs(a, now));
        for (int i = 0; i < 4; i++) open(v, bad, a, now);
        c.checkEq("four failures do not wait", 0L, v.waitMs(a, now));
        open(v, bad, a, now);
        c.checkEq("fifth failure waits 30 s", 30000L, v.waitMs(a, now));
        c.checkEq("the right PIN waits too", "DelayException", open(v, pin, a, now + 29999));
        c.checkEq("other connections are free", "/two", open(v, pin, b, now));
        v = new VaultStore(dir, keys);
        long left = v.waitMs(a, now + 20000);
        c.check("the wait survives a restart and starts after the check: " + left, left > 10000L && left < 30000L);
        c.checkEq("a clock set back never adds to it", 30000L, v.waitMs(a, 5));
        open(v, bad, a, now + 60000);
        c.checkEq("the next failure doubles it", 60000L, v.waitMs(a, now + 60000));
        c.checkEq("success clears it", "/one 0", open(v, pin, a, now + 180000) + " " + v.waitMs(a, now + 180000));
        FileOutputStream out = new FileOutputStream(new File(only(dir, ".rec").getPath().replace(".rec", ".try")));
        out.write(("40 " + now).getBytes("US-ASCII"));
        out.close();
        c.checkEq("the wait stops growing at 15 min", 900000L, Math.max(v.waitMs(a, now), v.waitMs(b, now)));
    }

    private static void changes(Checker c, File dir) throws Exception {
        FakeKeys keys = new FakeKeys();
        VaultStore v = new VaultStore(dir, keys);
        Profile a = profile("A", "10.0.0.5", true);
        char[] pin = digits(6);
        v.save(pin, a, FP, "", "one".toCharArray());
        Profile other = a.copy();
        other.host = "10.0.0.6";
        Profile port = a.copy();
        port.port = 5901;
        Profile plain = a.copy();
        plain.useTls = false;
        c.check("another host, port or TLS mode finds nothing",
                v.find(other) == null && v.find(port) == null && v.find(plain) == null);
        c.checkEq("and opens nothing", "IOException", open(v, pin, plain, 0));
        Profile renamed = a.copy();
        renamed.name = "Z";
        v.rename(a, renamed);
        c.checkEq("rename keeps the password", "/one", open(v, pin, renamed, 0));
        c.check("the old name has none", v.find(a) == null);
        keys.create("retespice.vault.unused");
        keys.create("someone.else");
        List<Profile> list = new ArrayList<Profile>();
        list.add(renamed);
        c.checkEq("prune keeps a live password", 0, v.prune(list));
        c.check("prune sweeps only unused vault keys", keys.keys.size() == 2 && keys.keys.containsKey("someone.else"));
        Profile imported = renamed.copy();
        imported.host = "evil.example";
        list.set(0, imported);
        c.checkEq("a same-name connection to another server drops it", 1, v.prune(list));
        c.check("with its key, for good", keys.keys.size() == 1 && v.find(renamed) == null && dir.list().length == 0);

        v.save(pin, a, FP, "", "one".toCharArray());
        FileOutputStream out = new FileOutputStream(only(dir, ".rec"));
        out.write(1);
        out.close();
        list.set(0, a);
        c.check("a damaged file is kept and offers nothing",
                v.prune(list) == 0 && v.find(a) == null && only(dir, ".rec") != null && keys.keys.size() == 2);
        v.delete(a);
        c.checkEq("delete removes it", 0, dir.list().length);
        v.save(pin, a, FP, "", "one".toCharArray());
        v.delete(a);
        c.check("delete removes file and key", dir.list().length == 0 && v.find(a) == null);
    }

    /** Every channel must show the certificate the password belongs to. */
    public static void binding(Checker c, X509Cert one, X509Cert two) throws Exception {
        CertificatePolicy any = CertificatePolicy.insecure();
        String fp = CertificatePolicy.fingerprint(one.der);
        c.check("no binding leaves the policy alone", SpiceTls.bind(any, null) == any);
        SpiceTls.CertBinding saved = new SpiceTls.CertBinding(fp);
        SpiceTls.bind(any, saved).check("h", new X509Cert[] { one }, new X509Certificate[0]);
        c.check("saved certificate passes, another fails", !passes(any, saved, two) && passes(any, saved, one));
        SpiceTls.CertBinding first = new SpiceTls.CertBinding(null);
        c.check("the first certificate binds the rest", passes(any, first, one) && !passes(any, first, two) && fp.equals(first.fingerprint()));
        SpiceTls.CertBinding strict = new SpiceTls.CertBinding(null);
        c.check("a refused certificate binds nothing",
                !passes(SpiceTls.createPolicy(null, null, null, false), strict, one) && strict.fingerprint() == null);
    }

    private static boolean passes(CertificatePolicy base, SpiceTls.CertBinding b, X509Cert cert) {
        try {
            SpiceTls.bind(base, b).check("h", new X509Cert[] { cert }, new X509Certificate[0]);
            return true;
        } catch (java.security.cert.CertificateException e) {
            return false;
        }
    }
}
