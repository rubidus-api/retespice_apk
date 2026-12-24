/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.content.Context;
import android.os.Build;

import java.io.IOException;
import java.util.List;

import org.retespice.core.vault.DeviceKeys;
import org.retespice.core.vault.VaultStore;

/** Connects the pure-Java vault to the Android Keystore. */
final class VaultKeys implements DeviceKeys {
    private static VaultStore shared;

    private VaultKeys() {}

    /** Null below API 26, where passwords are only ever typed. One store per process keeps its locks effective. */
    static synchronized VaultStore store(Context ctx) {
        if (Build.VERSION.SDK_INT < 26) return null;
        if (shared == null) shared = new VaultStore(VaultKeysModern.dir(ctx.getApplicationContext()), new VaultKeys());
        return shared;
    }

    /** Checks with a throwaway key that the device really keeps keys in hardware. Not for the UI thread. */
    static boolean deviceCanProtect() {
        String probe = "retespice.probe";
        try {
            boolean ok = VaultKeysModern.create(probe);
            if (ok) VaultKeysModern.delete(probe);
            return ok;
        } catch (Exception unsupported) {
            return false;
        }
    }

    @Override public void create(String alias) throws Exception {
        if (!VaultKeysModern.create(alias)) throw new IOException("no hardware-backed key on this device");
    }

    @Override public byte[] hmac(String alias, byte[] data) throws Exception {
        byte[] out = VaultKeysModern.hmac(alias, data);
        if (out == null) throw new KeyLostException("the device key is gone");
        return out;
    }

    @Override public void delete(String alias) throws Exception { VaultKeysModern.delete(alias); }

    @Override public List<String> aliases() throws Exception { return VaultKeysModern.aliases(); }
}
