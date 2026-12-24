/* SPDX-License-Identifier: MIT */
package org.retespice.core.vault;

import java.util.List;

/** HMAC-SHA256 keys that never leave the device. The Android side keeps them in the hardware Keystore. */
public interface DeviceKeys {
    /** Creates a new key. Fails when the device cannot protect it in hardware. */
    void create(String alias) throws Exception;

    /** Throws KeyLostException when the key is gone for good; any other exception may be temporary. */
    byte[] hmac(String alias, byte[] data) throws Exception;

    void delete(String alias) throws Exception;

    List<String> aliases() throws Exception;

    final class KeyLostException extends Exception {
        public KeyLostException(String msg) { super(msg); }
    }
}
