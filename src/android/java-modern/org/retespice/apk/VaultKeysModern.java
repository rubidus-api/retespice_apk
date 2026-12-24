/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.app.KeyguardManager;
import android.content.Context;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyInfo;
import android.security.keystore.KeyPermanentlyInvalidatedException;
import android.security.keystore.KeyProperties;

import java.io.File;
import java.security.Key;
import java.security.KeyStore;
import java.util.Collections;
import java.util.List;

import javax.crypto.KeyGenerator;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;

/**
 * Hardware-backed HMAC keys for the password vault. Compiled against android-34.
 * Floor code must call only behind Build.VERSION.SDK_INT >= 26.
 */
public final class VaultKeysModern {
    private static final String STORE = "AndroidKeyStore";

    private VaultKeysModern() {}

    /** App-private and left out of backups and device transfers. */
    public static File dir(Context ctx) {
        return new File(ctx.getNoBackupFilesDir(), "vault");
    }

    public static boolean hasScreenLock(Context ctx) {
        KeyguardManager km = (KeyguardManager) ctx.getSystemService(Context.KEYGUARD_SERVICE);
        return km != null && km.isDeviceSecure();
    }

    /** False, with no key left behind, when the device would keep the key in software. */
    public static boolean create(String alias) throws Exception {
        KeyGenerator g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, STORE);
        g.init(new KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN).setKeySize(256).build());
        SecretKey key = g.generateKey();
        boolean hardware = false;
        try {
            hardware = isHardware(key);
        } finally {
            if (!hardware) delete(alias);
        }
        return hardware;
    }

    @SuppressWarnings("deprecation")
    private static boolean isHardware(SecretKey key) throws Exception {
        KeyInfo info = (KeyInfo) SecretKeyFactory.getInstance(key.getAlgorithm(), STORE).getKeySpec(key, KeyInfo.class);
        if (Build.VERSION.SDK_INT < 31) return info.isInsideSecureHardware();
        int level = info.getSecurityLevel();
        return level == KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT
                || level == KeyProperties.SECURITY_LEVEL_STRONGBOX;
    }

    /** Null when the key is gone for good. */
    public static byte[] hmac(String alias, byte[] data) throws Exception {
        Key key = store().getKey(alias, null);
        if (key == null) return null;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            return mac.doFinal(data);
        } catch (KeyPermanentlyInvalidatedException gone) {
            return null;
        }
    }

    public static void delete(String alias) throws Exception {
        store().deleteEntry(alias);
    }

    public static List<String> aliases() throws Exception {
        return Collections.list(store().aliases());
    }

    private static KeyStore store() throws Exception {
        KeyStore ks = KeyStore.getInstance(STORE);
        ks.load(null);
        return ks;
    }
}
