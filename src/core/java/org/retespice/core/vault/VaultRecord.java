/* SPDX-License-Identifier: MIT */
package org.retespice.core.vault;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.Charset;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Locale;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

import org.reteget.core.tls.AesGcm;
import org.retespice.core.config.Profile;
import org.retespice.core.proto.SpiceProto;

/**
 * One saved password, bound to one server and sealed with that connection's PIN and its own device key.
 *
 * pinKey = PBKDF2-HMAC-SHA256(pin, salt); kek = HMAC(deviceKey, label | id | pinKey);
 * box = AES-256-GCM(kek, nonce, padded user and password, aad = everything before the box).
 * Id, salt, nonce and device key are new for every seal, so no key is ever used twice.
 */
public final class VaultRecord {
    /** Wrong PIN or altered record: the two cannot be told apart. */
    public static final class WrongPinException extends Exception {
        WrongPinException() { super("PIN does not open the saved password"); }
    }

    public static final class Secret {
        public final String username;
        public final char[] password;

        Secret(String username, char[] password) {
            this.username = username;
            this.password = password;
        }

        public void wipe() { Arrays.fill(password, '\0'); }
    }

    static final int ITERATIONS = 600000;
    static final int MAX_BYTES = 2048;
    static final String ALIAS_PREFIX = "retespice.vault.";
    private static final int MAGIC = 0x52535631; // RSV1
    private static final byte[] LABEL = "retespice vault v1 kek".getBytes(Charset.forName("US-ASCII"));
    private static final Charset UTF8 = Charset.forName("UTF-8");
    /** Fixed size, so the file does not show how long the password is. */
    private static final int PLAIN_BYTES = 4 + SpiceProto.SASL_MAX_USERNAME_LEN + SpiceProto.SASL_MAX_PASSWORD_LEN;

    private final byte[] id = new byte[16];
    private final byte[] salt = new byte[32];
    private final byte[] nonce = new byte[AesGcm.NONCE_LEN];
    private final byte[] box = new byte[PLAIN_BYTES + AesGcm.TAG_LEN];
    public final String host;
    public final int port;
    public final boolean tls;
    /** SHA-256 of the server certificate as CertificatePolicy prints it; empty for plaintext. */
    public final String fingerprint;

    private VaultRecord(String host, int port, boolean tls, String fingerprint) {
        this.host = host.toLowerCase(Locale.US);
        this.port = port;
        this.tls = tls;
        this.fingerprint = fingerprint;
    }

    public boolean matches(Profile p) {
        return p != null && p.port == port && p.useTls == tls && host.equals(p.host.toLowerCase(Locale.US));
    }

    String alias() {
        StringBuilder sb = new StringBuilder(ALIAS_PREFIX);
        for (int i = 0; i < id.length; i++) {
            sb.append(Character.forDigit(id[i] >> 4 & 15, 16)).append(Character.forDigit(id[i] & 15, 16));
        }
        return sb.toString();
    }

    /** Creates the device key too; the caller deletes alias() if the record is not kept. */
    static VaultRecord seal(DeviceKeys keys, SecureRandom rnd, char[] pin, Profile p, String fingerprint,
                            String username, char[] password) throws Exception {
        if (!VaultPolicy.isValidPin(pin)) throw new IllegalArgumentException("PIN must be 6 to 19 digits");
        if (!VaultPolicy.canStore(p)) throw new IllegalArgumentException("this connection cannot be stored");
        if (p.useTls ? fingerprint == null || fingerprint.length() != 95 : fingerprint.length() != 0) {
            throw new IllegalArgumentException("certificate fingerprint does not fit the connection");
        }
        VaultRecord r = new VaultRecord(p.host, p.port, p.useTls, fingerprint);
        rnd.nextBytes(r.id);
        rnd.nextBytes(r.salt);
        rnd.nextBytes(r.nonce);
        byte[] plain = pack(username, password);
        byte[] kek = null;
        boolean ok = false;
        keys.create(r.alias());
        try {
            kek = r.kek(keys, pin);
            byte[] sealed = new AesGcm(kek).encrypt(r.nonce, plain, r.header());
            System.arraycopy(sealed, 0, r.box, 0, r.box.length);
            ok = true;
            return r;
        } finally {
            Arrays.fill(plain, (byte) 0);
            if (kek != null) Arrays.fill(kek, (byte) 0);
            if (!ok) keys.delete(r.alias());
        }
    }

    Secret open(DeviceKeys keys, char[] pin) throws Exception {
        if (!VaultPolicy.isValidPin(pin)) throw new WrongPinException();
        byte[] kek = kek(keys, pin);
        byte[] plain = null;
        try {
            plain = new AesGcm(kek).decrypt(nonce, box, header());
            return unpack(plain);
        } catch (SecurityException tagMismatch) {
            throw new WrongPinException();
        } finally {
            Arrays.fill(kek, (byte) 0);
            if (plain != null) Arrays.fill(plain, (byte) 0);
        }
    }

    private byte[] kek(DeviceKeys keys, char[] pin) throws Exception {
        PBEKeySpec spec = new PBEKeySpec(pin, salt, ITERATIONS, 256);
        byte[] pinKey = null;
        byte[] msg = null;
        try {
            pinKey = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
            msg = new byte[LABEL.length + id.length + pinKey.length];
            System.arraycopy(LABEL, 0, msg, 0, LABEL.length);
            System.arraycopy(id, 0, msg, LABEL.length, id.length);
            System.arraycopy(pinKey, 0, msg, LABEL.length + id.length, pinKey.length);
            byte[] kek = keys.hmac(alias(), msg);
            if (kek == null || kek.length != 32) throw new IOException("device key returned no key");
            return kek;
        } finally {
            spec.clearPassword();
            if (pinKey != null) Arrays.fill(pinKey, (byte) 0);
            if (msg != null) Arrays.fill(msg, (byte) 0);
        }
    }

    private static byte[] pack(String username, char[] password) throws IOException {
        byte[] u = (username == null ? "" : username).getBytes(UTF8);
        ByteBuffer pw = UTF8.encode(CharBuffer.wrap(password));
        byte[] out = new byte[PLAIN_BYTES];
        int n = pw.remaining();
        if (u.length <= SpiceProto.SASL_MAX_USERNAME_LEN && n <= SpiceProto.SASL_MAX_PASSWORD_LEN) {
            SpiceProto.putU16LE(out, 0, u.length);
            SpiceProto.putU16LE(out, 2, n);
            System.arraycopy(u, 0, out, 4, u.length);
            pw.get(out, 4 + u.length, n);
        } else {
            out = null;
        }
        Arrays.fill(pw.array(), (byte) 0);
        if (out == null) throw new IOException("user name or password is too long to save");
        return out;
    }

    private static Secret unpack(byte[] plain) throws IOException {
        int u = SpiceProto.getU16LE(plain, 0);
        int n = SpiceProto.getU16LE(plain, 2);
        if (4 + u + n > plain.length) throw new IOException("saved password is damaged");
        CharBuffer cb = UTF8.decode(ByteBuffer.wrap(plain, 4 + u, n));
        char[] pw = new char[cb.remaining()];
        cb.get(pw);
        Arrays.fill(cb.array(), '\0');
        return new Secret(new String(plain, 4, u, UTF8), pw);
    }

    private byte[] header() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream d = new DataOutputStream(bytes);
        d.writeInt(MAGIC);
        d.writeInt(ITERATIONS);
        d.write(id);
        d.write(salt);
        d.write(nonce);
        d.writeBoolean(tls);
        d.writeShort(port);
        d.writeUTF(host);
        d.writeUTF(fingerprint);
        return bytes.toByteArray();
    }

    byte[] encode() throws IOException {
        byte[] h = header();
        byte[] out = new byte[h.length + box.length];
        System.arraycopy(h, 0, out, 0, h.length);
        System.arraycopy(box, 0, out, h.length, box.length);
        return out;
    }

    /** Accepts only the exact v1 form; the file never chooses an algorithm or an iteration count. */
    static VaultRecord parse(byte[] raw) throws IOException {
        if (raw.length > MAX_BYTES) throw new IOException("vault record too large");
        DataInputStream d = new DataInputStream(new ByteArrayInputStream(raw));
        if (d.readInt() != MAGIC || d.readInt() != ITERATIONS) throw new IOException("unknown vault record");
        byte[] id = new byte[16], salt = new byte[32], nonce = new byte[AesGcm.NONCE_LEN];
        d.readFully(id);
        d.readFully(salt);
        d.readFully(nonce);
        boolean tls = d.readBoolean();
        int port = d.readUnsignedShort();
        String host = d.readUTF();
        VaultRecord r = new VaultRecord(host, port, tls, d.readUTF());
        System.arraycopy(id, 0, r.id, 0, id.length);
        System.arraycopy(salt, 0, r.salt, 0, salt.length);
        System.arraycopy(nonce, 0, r.nonce, 0, nonce.length);
        d.readFully(r.box);
        if (!Arrays.equals(raw, r.encode())) throw new IOException("vault record is not canonical");
        return r;
    }
}
