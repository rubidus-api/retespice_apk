/* SPDX-License-Identifier: MIT */
package org.retespice.core;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.reteget.core.tls.CertificatePolicy;
import org.reteget.core.tls.HostnameChecker;
import org.reteget.core.tls.X509Cert;
import org.retespice.core.config.ConfigStore;
import org.retespice.core.config.GlobalSettings;
import org.retespice.core.config.Profile;
import org.retespice.core.config.TlsPinStore;
import org.retespice.core.diag.LogRing;
import org.retespice.core.proto.PemCerts;
import org.retespice.core.proto.RsaOaepSha1;
import org.retespice.core.proto.SpiceChannel;
import org.retespice.core.proto.SpiceProto;
import org.retespice.core.proto.SpiceTls;

/** Standalone zero-dependency JVM test runner for ReteSpice core (P0 + P1). */
public final class TestRunner {

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) throws Exception {
        testVersion();
        testThemeMode();
        testPalette();
        testViewportDexAdditive();
        testViewportEdgeAndClamps();
        testZoomAndPan();
        testVendoredTlsHelpers();

        /* P1 tests */
        testRsaOaepSha1();
        testPemCertsAndPinStore();
        testConfigStoreAndProfiles();
        testConfigStoreMoveProfile();
        testLogRing();
        testSpiceChannelAuthSpiceAndSplitReads();
        testSpiceChannelWrongPassword();
        testSpiceChannelSaslPlainGuard();
        testSpiceChannelSafetyRejects();

        /* P2 tests */
        DisplayCodecTests.runAll(new DisplayCodecTests.Checker() {
            @Override public void check(String name, boolean cond) { TestRunner.check(name, cond); }
            @Override public void checkEq(String name, Object e, Object a) { TestRunner.checkEq(name, e, a); }
        });

        DisplayReplayTests.runAll(new DisplayCodecTests.Checker() {
            @Override public void check(String name, boolean cond) { TestRunner.check(name, cond); }
            @Override public void checkEq(String name, Object e, Object a) { TestRunner.checkEq(name, e, a); }
        });

        /* P3 tests */
        InputCursorTests.runAll(new DisplayCodecTests.Checker() {
            @Override public void check(String name, boolean cond) { TestRunner.check(name, cond); }
            @Override public void checkEq(String name, Object e, Object a) { TestRunner.checkEq(name, e, a); }
        });

        /* P4 tests */
        VdAgentVideoTests.runAll(new DisplayCodecTests.Checker() {
            @Override public void check(String name, boolean cond) { TestRunner.check(name, cond); }
            @Override public void checkEq(String name, Object e, Object a) { TestRunner.checkEq(name, e, a); }
        });

        /* P5 tests */
        AudioWebDavTests.runAll(new DisplayCodecTests.Checker() {
            @Override public void check(String name, boolean cond) { TestRunner.check(name, cond); }
            @Override public void checkEq(String name, Object e, Object a) { TestRunner.checkEq(name, e, a); }
        });

        /* RFC 0005, stage 3 */
        AgentInputTests.runAll(new DisplayCodecTests.Checker() {
            @Override public void check(String name, boolean cond) { TestRunner.check(name, cond); }
            @Override public void checkEq(String name, Object e, Object a) { TestRunner.checkEq(name, e, a); }
        });
        ConnectStoreTests.runAll(new DisplayCodecTests.Checker() {
            @Override public void check(String name, boolean cond) { TestRunner.check(name, cond); }
            @Override public void checkEq(String name, Object e, Object a) { TestRunner.checkEq(name, e, a); }
        });

        /* RFC 0005, stage 2 */
        ReviewTests.runAll(new DisplayCodecTests.Checker() {
            @Override public void check(String name, boolean cond) { TestRunner.check(name, cond); }
            @Override public void checkEq(String name, Object e, Object a) { TestRunner.checkEq(name, e, a); }
        });

        /* RFC 0005, stage 2 */
        LifecycleTests.runAll(new DisplayCodecTests.Checker() {
            @Override public void check(String name, boolean cond) { TestRunner.check(name, cond); }
            @Override public void checkEq(String name, Object e, Object a) { TestRunner.checkEq(name, e, a); }
        });

        /* RFC 0005, stage 1 */
        SafetyTests.runAll(new DisplayCodecTests.Checker() {
            @Override public void check(String name, boolean cond) { TestRunner.check(name, cond); }
            @Override public void checkEq(String name, Object e, Object a) { TestRunner.checkEq(name, e, a); }
        });

        /* P6 soak tests */
        SoakTests.runAll(new DisplayCodecTests.Checker() {
            @Override public void check(String name, boolean cond) { TestRunner.check(name, cond); }
            @Override public void checkEq(String name, Object e, Object a) { TestRunner.checkEq(name, e, a); }
        });

        /* Password vault */
        final org.retespice.core.vault.VaultTests.Checker vc = new org.retespice.core.vault.VaultTests.Checker() {
            @Override public void check(String name, boolean cond) { TestRunner.check(name, cond); }
            @Override public void checkEq(String name, Object e, Object a) { TestRunner.checkEq(name, e, a); }
        };
        org.retespice.core.vault.VaultTests.runAll(vc);
        List<X509Cert> certs = PemCerts.parsePemCertificates(
                java.nio.file.Files.readAllBytes(java.nio.file.Paths.get("src/android/res/raw/trusted_roots.pem")));
        org.retespice.core.vault.VaultTests.binding(vc, certs.get(0), certs.get(1));

        System.out.println("TestRunner: " + passed + " passed, " + failed + " failed");
        if (failed > 0) {
            System.exit(1);
        }
    }

    /** T081: the app names the version that Android installs. */
    private static void testVersion() throws IOException {
        String manifest = new String(java.nio.file.Files.readAllBytes(
                java.nio.file.Paths.get("src/android/AndroidManifest.xml")), "UTF-8");
        String key = "android:versionName=\"";
        int from = manifest.indexOf(key) + key.length();
        checkEq("Version.displayTitle", "ReteSpice " + manifest.substring(from, manifest.indexOf('"', from)),
                Version.displayTitle());
    }

    private static void testThemeMode() {
        checkEq("ThemeMode null", ThemeMode.SYSTEM, ThemeMode.parse(null));
        checkEq("ThemeMode empty", ThemeMode.SYSTEM, ThemeMode.parse(""));
        checkEq("ThemeMode light", ThemeMode.LIGHT, ThemeMode.parse(" LIGHT "));
        checkEq("ThemeMode dark", ThemeMode.DARK, ThemeMode.parse("dark"));
        checkEq("ThemeMode unknown", ThemeMode.SYSTEM, ThemeMode.parse("sepia"));
    }

    private static void testPalette() {
        check("LIGHT opaque bg", (AppPalette.LIGHT.bg & 0xFF000000) == 0xFF000000);
        check("DARK opaque bg", (AppPalette.DARK.bg & 0xFF000000) == 0xFF000000);
        check("LIGHT != DARK bg", AppPalette.LIGHT.bg != AppPalette.DARK.bg);
        checkEq("default LIGHT is document", AppPalette.DOCUMENT_LIGHT, AppPalette.LIGHT);
        checkEq("default DARK is document", AppPalette.DOCUMENT_DARK, AppPalette.DARK);
        checkEq("document LIGHT bg", 0xFFFAFAF8, AppPalette.LIGHT.bg);
        checkEq("document LIGHT accent", 0xFF1A4F8A, AppPalette.LIGHT.accent);
        checkEq("document DARK bg", 0xFF121314, AppPalette.DARK.bg);
        checkEq("document DARK accent", 0xFF8AB4E8, AppPalette.DARK.accent);
        checkEq("document DARK accentFg == bg", AppPalette.DARK.bg, AppPalette.DARK.accentFg);
        check("inanis LIGHT != document LIGHT", AppPalette.INANIS_LIGHT.bg != AppPalette.DOCUMENT_LIGHT.bg);
        checkEq("resolve SYSTEM light", AppPalette.LIGHT, AppPalette.resolve(ThemeMode.SYSTEM, false));
        checkEq("resolve SYSTEM dark", AppPalette.DARK, AppPalette.resolve(ThemeMode.SYSTEM, true));
        checkEq("resolve LIGHT ignores dark", AppPalette.LIGHT, AppPalette.resolve(ThemeMode.LIGHT, true));
        checkEq("resolve DARK ignores light", AppPalette.DARK, AppPalette.resolve(ThemeMode.DARK, false));
    }

    private static void testViewportDexAdditive() {
        ViewportMath.BarGuardConfig cfg1 = new ViewportMath.BarGuardConfig(
                true, true, new ViewportMath.Insets(0, 40, 0, 52));
        ViewportMath.SizeI s1 = ViewportMath.computeAutoResizeTarget(
                1920, 1080, ViewportMath.Insets.ZERO, cfg1);
        checkEq("DeX immersive W", 1920, s1.width);
        checkEq("DeX immersive H", 988, s1.height);

        ViewportMath.BarGuardConfig cfg2 = new ViewportMath.BarGuardConfig(
                true, false, new ViewportMath.Insets(0, 0, 0, 48));
        ViewportMath.Insets eff2 = ViewportMath.computeEffectiveInsets(
                new ViewportMath.Insets(0, 36, 0, 0), cfg2);
        checkEq("DeX windowed eff top", 36, eff2.top);
        checkEq("DeX windowed eff bottom", 48, eff2.bottom);
        ViewportMath.SizeI s2 = ViewportMath.computeAutoResizeTarget(
                1920, 1080, new ViewportMath.Insets(0, 36, 0, 0), cfg2);
        checkEq("DeX windowed W", 1920, s2.width);
        checkEq("DeX windowed H", 996, s2.height);

        ViewportMath.BarGuardConfig cfg3 = new ViewportMath.BarGuardConfig(
                true, false, new ViewportMath.Insets(4, 10, 6, 20));
        ViewportMath.Insets eff3 = ViewportMath.computeEffectiveInsets(
                new ViewportMath.Insets(2, 30, 3, 40), cfg3);
        checkEq("additive L", 6, eff3.left);
        checkEq("additive T", 40, eff3.top);
        checkEq("additive R", 9, eff3.right);
        checkEq("additive B", 60, eff3.bottom);

        ViewportMath.BarGuardConfig cfg4 = new ViewportMath.BarGuardConfig(
                false, true, new ViewportMath.Insets(0, 40, 0, 52));
        ViewportMath.Insets eff4 = ViewportMath.computeEffectiveInsets(
                new ViewportMath.Insets(10, 30, 10, 50), cfg4);
        checkEq("autoOff L", 0, eff4.left);
        checkEq("autoOff T", 40, eff4.top);
        checkEq("autoOff R", 0, eff4.right);
        checkEq("autoOff B", 52, eff4.bottom);
    }

    private static void testViewportEdgeAndClamps() {
        ViewportMath.BarGuardConfig edge = new ViewportMath.BarGuardConfig(false, true, ViewportMath.Insets.ZERO);
        ViewportMath.SizeI se = ViewportMath.computeAutoResizeTarget(
                1920, 1080, new ViewportMath.Insets(0, 40, 0, 52), edge);
        checkEq("edge W", 1920, se.width);
        checkEq("edge H", 1080, se.height);

        ViewportMath.BarGuardConfig neg = new ViewportMath.BarGuardConfig(
                false, true, new ViewportMath.Insets(-5, -10, -2, -8));
        ViewportMath.Insets effNeg = ViewportMath.computeEffectiveInsets(ViewportMath.Insets.ZERO, neg);
        checkEq("neg L", 0, effNeg.left);
        checkEq("neg T", 0, effNeg.top);
        checkEq("neg R", 0, effNeg.right);
        checkEq("neg B", 0, effNeg.bottom);

        ViewportMath.SizeI tiny = ViewportMath.computeAutoResizeTarget(
                100, 100, new ViewportMath.Insets(0, 20, 0, 20), edge);
        checkEq("tiny W clamp", ViewportMath.MIN_GUEST_W, tiny.width);
        checkEq("tiny H clamp", ViewportMath.MIN_GUEST_H, tiny.height);

        ViewportMath.RectI empty = ViewportMath.computeSafeViewport(0, -10, ViewportMath.Insets.ZERO);
        checkEq("empty W", 0, empty.width());
        checkEq("empty H", 0, empty.height());
    }

    private static void testZoomAndPan() {
        checkEq("zoom low clamp", 1.0f, ViewportMath.clampZoom(0.5f));
        checkEq("zoom high clamp", 4.0f, ViewportMath.clampZoom(9.0f));
        checkEq("zoom mid", 1.75f, ViewportMath.clampZoom(1.75f));
        checkEq("zoom NaN", 1.0f, ViewportMath.clampZoom(Float.NaN));

        checkEq("pan fits content", 0.0f, ViewportMath.clampPanOffset(50.0f, 800.0f, 1000.0f));
        checkEq("pan min clamp", 0.0f, ViewportMath.clampPanOffset(-12.0f, 1600.0f, 1000.0f));
        checkEq("pan max clamp", 600.0f, ViewportMath.clampPanOffset(999.0f, 1600.0f, 1000.0f));
        checkEq("pan mid", 250.0f, ViewportMath.clampPanOffset(250.0f, 1600.0f, 1000.0f));
    }

    private static void testVendoredTlsHelpers() {
        String fp = CertificatePolicy.fingerprint(new byte[] { 1, 2, 3, 4 });
        check("fingerprint length 95", fp != null && fp.length() == 95 && fp.indexOf(':') == 2);
        check("HostnameChecker rejects null cert", !HostnameChecker.matches("example.com", (X509Cert) null));
    }

    private static void testRsaOaepSha1() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(1024);
        KeyPair kp = kpg.generateKeyPair();
        byte[] spki = kp.getPublic().getEncoded();

        String[] cases = new String[] { "", "secret", "012345678901234567890123456789012345678901234567890123456789" };
        for (int i = 0; i < cases.length; i++) {
            byte[] plain = (cases[i] + "\0").getBytes(UTF8);
            byte[] cipher = RsaOaepSha1.encrypt(spki, plain);
            checkEq("RSA cipher len " + i, 128, cipher.length);
            byte[] dec = MockSpiceServer.oaepDecrypt(kp, cipher);
            check("RSA round-trip " + i, Arrays.equals(plain, dec));
        }

        // Trailing zero padding allowed after SPKI
        byte[] padded = Arrays.copyOf(spki, 170);
        byte[] c2 = RsaOaepSha1.encrypt(padded, "hi\0".getBytes(UTF8));
        check("RSA padded SPKI ok", Arrays.equals("hi\0".getBytes(UTF8), MockSpiceServer.oaepDecrypt(kp, c2)));

        // Over-limit plaintext rejected
        boolean threw = false;
        try {
            RsaOaepSha1.encrypt(spki, new byte[87]);
        } catch (IllegalArgumentException e) {
            threw = true;
        }
        check("RSA rejects 87B plaintext", threw);

        // 2048-bit key rejected
        KeyPairGenerator kpg2 = KeyPairGenerator.getInstance("RSA");
        kpg2.initialize(2048);
        boolean threw2048 = false;
        try {
            RsaOaepSha1.parseSpki(kpg2.generateKeyPair().getPublic().getEncoded());
        } catch (IllegalArgumentException e) {
            threw2048 = true;
        }
        check("RSA rejects 2048-bit key", threw2048);
    }

    private static void testPemCertsAndPinStore() throws Exception {
        byte[] b64 = PemCerts.decodeBase64("  SGVs\nbG8=\r\n");
        checkEq("Base64 decode", "Hello", new String(b64, UTF8));

        File rootsFile = new File("src/android/res/raw/trusted_roots.pem");
        FileInputStream fis = new FileInputStream(rootsFile);
        byte[] raw = new byte[(int) rootsFile.length()];
        int got = 0;
        while (got < raw.length) {
            int n = fis.read(raw, got, raw.length - got);
            if (n < 0) break;
            got += n;
        }
        fis.close();
        List<X509Cert> roots = PemCerts.parsePemCertificates(raw);
        check("trusted_roots.pem parsed > 0", roots.size() > 0);

        String fp1 = CertificatePolicy.fingerprint(roots.get(0).der);
        String fp2 = CertificatePolicy.fingerprint(new byte[] { 9, 9, 9 });
        TlsPinStore store = new TlsPinStore();
        store.put("Example.COM", 5901, fp1);
        TlsPinStore loaded = TlsPinStore.parse(store.format());
        checkEq("TlsPinStore round-trip", fp1, loaded.get("example.com", 5901));

        // Pin mismatch throws PinRequiredException(changed=true)
        CertificatePolicy mismatchPol = SpiceTls.createPolicy(roots, null, fp2, true);
        boolean sawChanged = false;
        try {
            mismatchPol.check("example.com", new X509Cert[] { roots.get(0) }, null);
        } catch (SpiceTls.PinRequiredException e) {
            sawChanged = e.changed && fp1.equals(e.fingerprint);
        }
        check("SpiceTls pin mismatch changed=true", sawChanged);

        // Unknown cert with prompt enabled throws PinRequiredException(changed=false)
        CertificatePolicy promptPol = SpiceTls.createPolicy(null, null, null, true);
        boolean sawPrompt = false;
        try {
            promptPol.check("example.com", new X509Cert[] { roots.get(0) }, null);
        } catch (SpiceTls.PinRequiredException e) {
            sawPrompt = !e.changed && fp1.equals(e.fingerprint);
        }
        check("SpiceTls unknown cert prompt", sawPrompt);
        IOException wrapped = new IOException("bad cert", new SpiceTls.PinRequiredException(true, fp1, "changed"));
        check("SpiceTls.findPinException unwraps cause",
                SpiceTls.findPinException(wrapped) != null && SpiceTls.findPinException(wrapped).changed);
    }

    private static void testConfigStoreMoveProfile() {
        String head = "; file note\r\n\r\n# about settings\r\n[settings]\r\ntheme_mode=dark\r\n\r\n";
        String a = "# about A\r\n[A]\r\nhost=a.example\r\nport=5900\r\npassword=keep\r\n";
        String bad = "# about bad\r\n[bad]\r\nhost=x\r\nport=nope\r\n";
        String b = "[B]\r\nhost=b.example\r\nport=5901\r\nwg_note=keep\r\n; tail of B\r\n";
        String cc = "# about C 1\r\n; about C 2\r\n[C]\r\nhost=c.example\r\nport=5902\r\n";
        String gap = "\r\n";
        String ini = head + a + gap + bad + gap + gap + b + gap + cc;

        checkEq("move swaps whole sections, rest stays",
                head + b + gap + bad + gap + gap + a + gap + cc,
                ConfigStore.moveProfile(ini, "A", 1));
        checkEq("move up equals moving the neighbour down",
                ConfigStore.moveProfile(ini, "A", 1), ConfigStore.moveProfile(ini, "b", -1));
        checkEq("comments above a header travel with it",
                head + a + gap + bad + gap + gap + cc + gap + b,
                ConfigStore.moveProfile(ini, "C", -1));
        checkEq("move there and back is byte-identical", ini,
                ConfigStore.moveProfile(ConfigStore.moveProfile(ini, "B", 1), "B", -1));
        checkEq("first cannot move up", ini, ConfigStore.moveProfile(ini, "A", -1));
        checkEq("last cannot move down", ini, ConfigStore.moveProfile(ini, "C", 1));
        checkEq("unreadable section cannot move", ini, ConfigStore.moveProfile(ini, "bad", 1));
        checkEq("settings cannot move", ini, ConfigStore.moveProfile(ini, "settings", 1));
        checkEq("unknown name cannot move", ini, ConfigStore.moveProfile(ini, "zzz", 1));

        // Last line without EOL must not fuse with the next header
        String x = "[X]\nhost=x.example\nport=1", y = "[Y]\nhost=y.example\nport=2";
        checkEq("missing final EOL stays at end of file", y + "\n" + x,
                ConfigStore.moveProfile(x + "\n" + y, "Y", -1));

        // A repeated section keeps its internal order, so later keys still win
        String dup = "[X]\nhost=x1\nport=1\n[X]\nport=7\n[Y]\nhost=y\nport=2\n";
        String dupMoved = ConfigStore.moveProfile(dup, "X", 1);
        checkEq("repeated section moves as one",
                "[Y]\nhost=y\nport=2\n[X]\nhost=x1\nport=1\n[X]\nport=7\n", dupMoved);

        List<Profile> moved = ConfigStore.parseKeep(ConfigStore.moveProfile(ini, "A", 1)).profiles;
        checkEq("parsed order follows the move", "B,A,C",
                moved.get(0).name + "," + moved.get(1).name + "," + moved.get(2).name);
    }

    private static void testConfigStoreAndProfiles() {
        String sample = "# top comment\r\n"
                + "[settings]\r\n"
                + "default_tls=1\r\n"
                + "custom_future=keepme\r\n"
                + "password=neverread\r\n"
                + "\r\n"
                + "[workstation-tls]\r\n"
                + "# profile comment\r\n"
                + "host=ws01.example.com\r\n"
                + "port=5900\r\n"
                + "tls=1\r\n"
                + "ca_path=\r\n"
                + "wg_conf_sealed=$rswg1$argon2id$m=65536,t=10,p=1$xchacha20-poly1305$abc123\r\n"
                + "wg_note=keep_this\r\n";

        ConfigStore.ParseResult pr = ConfigStore.parseKeep(sample);
        checkEq("parsed 1 profile", 1, pr.profiles.size());
        check("hasWireGuardTunnel true", pr.profiles.get(0).hasWireGuardTunnel());

        // No-op update must preserve every line byte-for-byte (minus newly added owned settings only if absent)
        String updatedSame = ConfigStore.updateInPlace(sample, pr.profiles, pr.settings, null);
        check("preserves # top comment", updatedSame.indexOf("# top comment\r\n") == 0);
        check("preserves custom_future", updatedSame.indexOf("custom_future=keepme\r\n") >= 0);
        check("preserves secret-like line", updatedSame.indexOf("password=neverread\r\n") >= 0);
        check("preserves wg_conf_sealed", updatedSame.indexOf("wg_conf_sealed=$rswg1$argon2id$m=65536,t=10,p=1$xchacha20-poly1305$abc123\r\n") >= 0);
        check("preserves wg_note", updatedSame.indexOf("wg_note=keep_this\r\n") >= 0);
        check("preserves # profile comment", updatedSame.indexOf("# profile comment\r\n") >= 0);

        // Edit only port, verify everything else preserved
        pr.profiles.get(0).port = 5909;
        String edited = ConfigStore.updateInPlace(updatedSame, pr.profiles, pr.settings, null);
        check("port rewritten", edited.indexOf("port=5909\r\n") >= 0);
        check("old port gone", edited.indexOf("port=5900\r\n") < 0);
        check("wg still preserved after edit", edited.indexOf("wg_conf_sealed=$rswg1$") >= 0);

        // Second round-trip with NO changes is strictly byte-identical
        String idempotent = ConfigStore.updateInPlace(edited, pr.profiles, pr.settings, null);
        checkEq("idempotent in-place save", edited, idempotent);

        // Profile copyName + reserved 'settings'
        Set<String> kept = new HashSet<String>();
        kept.add("workstation-tls (copy)");
        String copy = Profile.copyName(pr.profiles, kept, "workstation-tls");
        checkEq("copyName skips taken", "workstation-tls (copy 2)", copy);
        Profile bad = new Profile("SETTINGS", "127.0.0.1", 5900, true, "", "");
        check("rejects reserved settings name", bad.validate() != null);

        // Forced guest resolution defaults, validation, clamping, and INI round-trip
        GlobalSettings defRes = new GlobalSettings();
        check("forceResolution default false", !defRes.forceResolution);
        checkEq("forcedWidth default 1920", 1920, defRes.forcedWidth);
        checkEq("forcedHeight default 1080", 1080, defRes.forcedHeight);

        checkEq("parseResolutionDim valid", 1920,
                GlobalSettings.parseResolutionDim("1920", GlobalSettings.FORCED_W_MIN, GlobalSettings.FORCED_W_MAX));
        checkEq("parseResolutionDim w min", 320,
                GlobalSettings.parseResolutionDim("320", GlobalSettings.FORCED_W_MIN, GlobalSettings.FORCED_W_MAX));
        checkEq("parseResolutionDim w max", 7680,
                GlobalSettings.parseResolutionDim("7680", GlobalSettings.FORCED_W_MIN, GlobalSettings.FORCED_W_MAX));
        checkEq("parseResolutionDim h min", 200,
                GlobalSettings.parseResolutionDim("200", GlobalSettings.FORCED_H_MIN, GlobalSettings.FORCED_H_MAX));
        checkEq("parseResolutionDim h max", 4320,
                GlobalSettings.parseResolutionDim("4320", GlobalSettings.FORCED_H_MIN, GlobalSettings.FORCED_H_MAX));
        checkEq("parseResolutionDim w too small", -1,
                GlobalSettings.parseResolutionDim("319", GlobalSettings.FORCED_W_MIN, GlobalSettings.FORCED_W_MAX));
        checkEq("parseResolutionDim w too large", -1,
                GlobalSettings.parseResolutionDim("7681", GlobalSettings.FORCED_W_MIN, GlobalSettings.FORCED_W_MAX));
        checkEq("parseResolutionDim h too small", -1,
                GlobalSettings.parseResolutionDim("199", GlobalSettings.FORCED_H_MIN, GlobalSettings.FORCED_H_MAX));
        checkEq("parseResolutionDim h too large", -1,
                GlobalSettings.parseResolutionDim("4321", GlobalSettings.FORCED_H_MIN, GlobalSettings.FORCED_H_MAX));
        checkEq("parseResolutionDim blank", -1,
                GlobalSettings.parseResolutionDim("", GlobalSettings.FORCED_W_MIN, GlobalSettings.FORCED_W_MAX));
        checkEq("parseResolutionDim non-numeric", -1,
                GlobalSettings.parseResolutionDim("abc", GlobalSettings.FORCED_W_MIN, GlobalSettings.FORCED_W_MAX));

        GlobalSettings clampZero = new GlobalSettings();
        clampZero.forcedWidth = 0;
        clampZero.forcedHeight = 0;
        clampZero.normalize();
        checkEq("normalize 0 width -> 1920", 1920, clampZero.forcedWidth);
        checkEq("normalize 0 height -> 1080", 1080, clampZero.forcedHeight);
        clampZero.forcedWidth = 100;
        clampZero.forcedHeight = 100;
        clampZero.normalize();
        checkEq("normalize low width -> 320", 320, clampZero.forcedWidth);
        checkEq("normalize low height -> 200", 200, clampZero.forcedHeight);
        clampZero.forcedWidth = 99999;
        clampZero.forcedHeight = 99999;
        clampZero.normalize();
        checkEq("normalize high width -> 7680", 7680, clampZero.forcedWidth);
        checkEq("normalize high height -> 4320", 4320, clampZero.forcedHeight);

        String resIni = "[settings]\nforce_resolution=1\nforced_width=2560\nforced_height=1440\n";
        ConfigStore.ParseResult resParsed = ConfigStore.parseKeep(resIni);
        check("parse force_resolution=1", resParsed.settings.forceResolution);
        checkEq("parse forced_width=2560", 2560, resParsed.settings.forcedWidth);
        checkEq("parse forced_height=1440", 1440, resParsed.settings.forcedHeight);
        String resSaved = ConfigStore.updateInPlace(resIni, resParsed.profiles, resParsed.settings, null);
        check("saved force_resolution=1", resSaved.indexOf("force_resolution=1") >= 0);
        check("saved forced_width=2560", resSaved.indexOf("forced_width=2560") >= 0);
        check("saved forced_height=1440", resSaved.indexOf("forced_height=1440") >= 0);
        checkEq("force_resolution save idempotent", resSaved,
                ConfigStore.updateInPlace(resSaved, resParsed.profiles, resParsed.settings, null));

        // local_crosshair_cursor default & INI round-trip
        GlobalSettings defCross = new GlobalSettings();
        check("default localCrosshairCursor false", !defCross.localCrosshairCursor);
        String crossIni = "[settings]\nlocal_crosshair_cursor=1\n";
        ConfigStore.ParseResult crossParsed = ConfigStore.parseKeep(crossIni);
        check("parse local_crosshair_cursor=1", crossParsed.settings.localCrosshairCursor);
        String crossSaved = ConfigStore.updateInPlace(crossIni, crossParsed.profiles, crossParsed.settings, null);
        check("saved local_crosshair_cursor=1", crossSaved.indexOf("local_crosshair_cursor=1") >= 0);
        checkEq("local_crosshair_cursor save idempotent", crossSaved,
                ConfigStore.updateInPlace(crossSaved, crossParsed.profiles, crossParsed.settings, null));
        crossParsed.settings.localCrosshairCursor = false;
        String crossOff = ConfigStore.updateInPlace(crossSaved, crossParsed.profiles, crossParsed.settings, null);
        check("saved local_crosshair_cursor=0", crossOff.indexOf("local_crosshair_cursor=0") >= 0);

        ConfigStore.ParseResult panParsed = ConfigStore.parseKeep("[settings]\ntablet_pan_x=250\ntablet_pan_y=7000\n");
        checkEq("pan button place", 250, panParsed.settings.tablet.panX);
        checkEq("pan button place default", -1, panParsed.settings.phonePortrait.panX);
        String panSaved = ConfigStore.updateInPlace("[settings]\ntablet_pan_x=9\n", panParsed.profiles, panParsed.settings, null);
        check("pan button place saved", panSaved.contains("tablet_pan_x=250\n") && panSaved.contains("tablet_pan_y=1000\n"));

        check("default streamReport off", !new GlobalSettings().streamReport);
        ConfigStore.ParseResult srParsed = ConfigStore.parseKeep("[settings]\nstream_report=1\n");
        check("stream_report=1 round-trip", srParsed.settings.streamReport && ConfigStore.updateInPlace(
                "[settings]\nstream_report=1\n", srParsed.profiles, srParsed.settings, null).contains("stream_report=1\n"));

        // keyboard_mode & preferred_compression defaults + INI round-trip
        GlobalSettings defKb = new GlobalSettings();
        checkEq("default keyboardMode auto", "auto", defKb.keyboardMode);
        checkEq("default compression is left to the server's choice per image", "auto_glz", defKb.preferredCompression);
        String cmpIni = "[settings]\npreferred_compression=lz\n";
        ConfigStore.ParseResult cmp = ConfigStore.parseKeep(cmpIni);
        checkEq("the old default is not a choice", "auto_glz", cmp.settings.preferredCompression);
        checkEq("an old choice stays", "quic", ConfigStore.parseKeep(
                "[settings]\npreferred_compression=quic\n").settings.preferredCompression);
        ConfigStore.ParseResult drawn = ConfigStore.parseKeep("[settings]\nrenderer=canvas\n");
        checkEq("renderer=canvas is kept", "canvas", ConfigStore.parseKeep(ConfigStore.updateInPlace(
                "[settings]\nrenderer=canvas\n", drawn.profiles, drawn.settings, null)).settings.renderer);
        checkEq("renderer is automatic otherwise", "auto",
                ConfigStore.parseKeep("[settings]\nrenderer=vulkan\n").settings.renderer);
        cmp.settings.preferredCompression = "lz";
        String cmpSaved = ConfigStore.updateInPlace(cmpIni, cmp.profiles, cmp.settings, null);
        checkEq("LZ can still be chosen", "lz", ConfigStore.parseKeep(cmpSaved).settings.preferredCompression);
        cmp.settings.preferredCompression = "lz4";
        checkEq("the new key wins", "lz4", ConfigStore.parseKeep(ConfigStore.updateInPlace(
                "[settings]\npreferred_compression=quic\n", cmp.profiles, cmp.settings, null)).settings.preferredCompression);
        String kbIni = "[settings]\nkeyboard_mode=direct\n";
        ConfigStore.ParseResult kbParsed = ConfigStore.parseKeep(kbIni);
        checkEq("parse keyboard_mode=direct", "direct", kbParsed.settings.keyboardMode);
        String kbSaved = ConfigStore.updateInPlace(kbIni, kbParsed.profiles, kbParsed.settings, null);
        check("saved keyboard_mode=direct", kbSaved.indexOf("keyboard_mode=direct") >= 0);
        checkEq("keyboard_mode save idempotent", kbSaved,
                ConfigStore.updateInPlace(kbSaved, kbParsed.profiles, kbParsed.settings, null));
    }

    private static void testLogRing() {
        LogRing lr = new LogRing(3);
        lr.append("one");
        lr.append("two");
        lr.append("three");
        lr.append("four");
        checkEq("LogRing bounded size", 3, lr.size());
        String snap = lr.snapshotText();
        check("LogRing evicted oldest", snap.indexOf("one") < 0 && snap.indexOf("four") >= 0);
        lr.clear();
        checkEq("LogRing cleared", 0, lr.size());
    }

    private static void testSpiceChannelAuthSpiceAndSplitReads() throws Exception {
        MockSpiceServer srv = new MockSpiceServer();
        srv.expectedPassword = "test-password-123";
        srv.sendMiniHeader = true;
        srv.testCommonMsgs = true;
        srv.startOnce();

        SpiceChannel.SpiceTransport raw = SpiceChannel.openTcp("127.0.0.1", srv.port(), 5000);
        SpiceChannel.SpiceTransport split = oneBytePerRead(raw);
        SpiceChannel ch = new SpiceChannel(split, 0);
        try {
            SpiceChannel.HandshakeOptions opts = new SpiceChannel.HandshakeOptions();
            opts.connectionId = 0;
            opts.channelType = SpiceProto.CH_MAIN;
            opts.passwordChars = "test-password-123".toCharArray();
            opts.useTls = false;
            ch.handshake(opts);
            checkEq("authMech SPICE", "SPICE", ch.authMech());
            check("miniHeader negotiated", ch.isMiniHeader());

            final SpiceChannel.MainInit[] init = new SpiceChannel.MainInit[1];
            final SpiceChannel.ChannelId[][] list = new SpiceChannel.ChannelId[1][];
            SpiceChannel.MsgHeader hdr = new SpiceChannel.MsgHeader();
            boolean attached = false;
            for (int i = 0; i < 8 && (init[0] == null || list[0] == null); i++) {
                byte[] body = ch.readMsg(hdr);
                ch.dispatchMsg(hdr, body, new SpiceChannel.SubMsgHandler() {
                    @Override public void onSubMsg(int type, byte[] subBody) throws IOException {
                        if (type == SpiceProto.MSG_MAIN_INIT) init[0] = SpiceChannel.parseMainInit(subBody);
                        if (type == SpiceProto.MSG_MAIN_CHANNELS_LIST) list[0] = SpiceChannel.parseChannelsList(subBody);
                    }
                });
                if (init[0] != null && !attached) {
                    ch.sendAttachChannels();
                    attached = true;
                }
            }
            srv.join(3000);
            check("server no failure", srv.serverFailure == null);
            check("gotAckSync", srv.gotAckSync);
            check("gotAck", srv.gotAck);
            check("gotPongExact", srv.gotPongExact);
            checkEq("sessionId", 4242L, init[0] != null ? init[0].sessionId : -1L);
            checkEq("channels count from MSG_LIST", 3, list[0] != null ? list[0].length : -1);
        } finally {
            ch.close();
            srv.close();
        }
    }

    private static void testSpiceChannelWrongPassword() throws Exception {
        MockSpiceServer srv = new MockSpiceServer();
        srv.expectedPassword = "right";
        srv.startOnce();

        SpiceChannel ch = new SpiceChannel(SpiceChannel.openTcp("127.0.0.1", srv.port(), 5000), 0);
        boolean rejected = false;
        try {
            SpiceChannel.HandshakeOptions opts = new SpiceChannel.HandshakeOptions();
            opts.passwordChars = "wrong".toCharArray();
            opts.useTls = false;
            ch.handshake(opts);
        } catch (SpiceChannel.LinkException e) {
            rejected = (e.linkError == SpiceProto.LINK_ERR_PERMISSION_DENIED);
        } finally {
            ch.close();
            srv.join(3000);
            srv.close();
        }
        check("wrong password rejected", rejected);
    }

    private static void testSpiceChannelSaslPlainGuard() throws Exception {
        // Refused without TLS
        MockSpiceServer srv1 = new MockSpiceServer();
        srv1.offerSasl = true;
        srv1.expectedSaslUser = "alice";
        srv1.expectedPassword = "pw";
        srv1.startOnce();

        SpiceChannel ch1 = new SpiceChannel(SpiceChannel.openTcp("127.0.0.1", srv1.port(), 5000), 0);
        boolean refused = false;
        try {
            SpiceChannel.HandshakeOptions opts = new SpiceChannel.HandshakeOptions();
            opts.username = "alice";
            opts.passwordChars = "pw".toCharArray();
            opts.useTls = false;
            ch1.handshake(opts);
        } catch (SpiceChannel.LinkException e) {
            refused = (e.linkError == SpiceProto.LINK_ERR_NEED_SECURED);
        } finally {
            ch1.close();
            srv1.join(3000);
            srv1.close();
        }
        check("SASL PLAIN refused without TLS", refused);

        // Allowed when useTls=true
        MockSpiceServer srv2 = new MockSpiceServer();
        srv2.offerSasl = true;
        srv2.expectedSaslUser = "alice";
        srv2.expectedPassword = "pw";
        srv2.startOnce();

        SpiceChannel ch2 = new SpiceChannel(SpiceChannel.openTcp("127.0.0.1", srv2.port(), 5000), 0);
        try {
            SpiceChannel.HandshakeOptions opts = new SpiceChannel.HandshakeOptions();
            opts.username = "alice";
            opts.passwordChars = "pw".toCharArray();
            opts.useTls = true;
            ch2.handshake(opts);
            checkEq("SASL PLAIN authMech", "SASL-PLAIN", ch2.authMech());
        } finally {
            ch2.close();
            srv2.join(3000);
            srv2.close();
        }
    }

    private static void testSpiceChannelSafetyRejects() throws Exception {
        // Nested MSG_LIST rejected
        byte[] inner = MockSpiceServer.packMsgList(SpiceProto.MSG_LIST, new byte[2]);
        SpiceChannel.SpiceTransport dummy = new SpiceChannel.SpiceTransport() {
            @Override public InputStream in() { return new ByteArrayInputStream(new byte[0]); }
            @Override public OutputStream out() { return new java.io.ByteArrayOutputStream(); }
            @Override public String tlsSummary() { return "dummy"; }
            @Override public void setReadTimeout(int tMs) {}
            @Override public void close() {}
        };
        SpiceChannel ch = new SpiceChannel(dummy, 1024);
        SpiceChannel.MsgHeader hdr = new SpiceChannel.MsgHeader();
        hdr.type = SpiceProto.MSG_LIST;
        hdr.size = inner.length;
        boolean nestedRejected = false;
        try {
            ch.dispatchMsg(hdr, inner, new SpiceChannel.SubMsgHandler() {
                @Override public void onSubMsg(int type, byte[] body) {}
            });
        } catch (IOException e) {
            nestedRejected = true;
        }
        check("nested MSG_LIST rejected", nestedRejected);

        // Oversized message rejected before allocation
        final byte[] hugeHdr = new byte[18];
        SpiceProto.putU16LE(hugeHdr, 8, SpiceProto.MSG_MAIN_INIT);
        SpiceProto.putU32LE(hugeHdr, 10, 5000);
        SpiceChannel ch2 = new SpiceChannel(new SpiceChannel.SpiceTransport() {
            @Override public InputStream in() { return new ByteArrayInputStream(hugeHdr); }
            @Override public OutputStream out() { return new java.io.ByteArrayOutputStream(); }
            @Override public String tlsSummary() { return "dummy"; }
            @Override public void setReadTimeout(int tMs) {}
            @Override public void close() {}
        }, 1024);
        boolean sizeRejected = false;
        try {
            ch2.readMsg(new SpiceChannel.MsgHeader());
        } catch (IOException e) {
            sizeRejected = e.getMessage().indexOf("too large") >= 0;
        }
        check("oversized msg rejected", sizeRejected);
    }

    private static SpiceChannel.SpiceTransport oneBytePerRead(final SpiceChannel.SpiceTransport inner) {
        final InputStream slowIn = new InputStream() {
            @Override public int read() throws IOException { return inner.in().read(); }
            @Override public int read(byte[] b, int off, int len) throws IOException {
                return inner.in().read(b, off, Math.min(1, len));
            }
        };
        return new SpiceChannel.SpiceTransport() {
            @Override public InputStream in() { return slowIn; }
            @Override public OutputStream out() { return inner.out(); }
            @Override public String tlsSummary() { return inner.tlsSummary(); }
            @Override public void setReadTimeout(int tMs) throws IOException { inner.setReadTimeout(tMs); }
            @Override public void close() throws IOException { inner.close(); }
        };
    }

    private static void check(String name, boolean cond) {
        if (cond) {
            passed++;
        } else {
            failed++;
            System.err.println("FAIL: " + name);
        }
    }

    private static void checkEq(String name, Object expected, Object actual) {
        boolean eq = (expected == null) ? (actual == null) : expected.equals(actual);
        if (eq) {
            passed++;
        } else {
            failed++;
            System.err.println("FAIL: " + name + " expected=" + expected + " actual=" + actual);
        }
    }
}
