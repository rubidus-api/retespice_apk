/* SPDX-License-Identifier: MIT */
package org.retespice.core.proto;

import java.math.BigInteger;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;

/**
 * Pure-Java 1024-bit RSA-OAEP-SHA1 SPICE ticket encryption.
 * Avoids JCA/BouncyCastle padding differences across older Android releases.
 * Matches rubraspice/src/core/rs_rsa_oaep.c.
 */
public final class RsaOaepSha1 {

    public static final int RSA1024_BYTES = 128;
    public static final int SHA1_BYTES = 20;
    public static final int MAX_PLAINTEXT_BYTES = RSA1024_BYTES - 2 * SHA1_BYTES - 2; /* 86 */

    private static final byte[] OID_RSA_ENCRYPTION = new byte[] {
        0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 0x01, 0x01, 0x01
    };

    private static final SecureRandom RNG = new SecureRandom();

    public static final class RsaPublicKey {
        public final byte[] modulus;  /* exact 128 bytes big-endian, MSB set, odd */
        public final byte[] exponent; /* 1..8 bytes big-endian, odd, >= 3 */

        public RsaPublicKey(byte[] modulus, byte[] exponent) {
            this.modulus = modulus;
            this.exponent = exponent;
        }
    }

    private static final class DerSlice {
        final byte[] buf;
        int pos;
        final int end;

        DerSlice(byte[] buf, int pos, int end) {
            this.buf = buf;
            this.pos = pos;
            this.end = end;
        }

        int remaining() {
            return end - pos;
        }

        DerSlice expectTag(int expectedTag) {
            if (pos >= end) throw new IllegalArgumentException("truncated DER");
            int tag = buf[pos++] & 0xFF;
            if (tag != expectedTag) {
                throw new IllegalArgumentException("unexpected DER tag: " + tag);
            }
            if (pos >= end) throw new IllegalArgumentException("truncated DER length");
            int first = buf[pos++] & 0xFF;
            int len;
            if ((first & 0x80) == 0) {
                len = first;
            } else {
                int numBytes = first & 0x7F;
                if (numBytes == 0 || numBytes > 4 || pos + numBytes > end) {
                    throw new IllegalArgumentException("invalid DER length");
                }
                len = 0;
                for (int i = 0; i < numBytes; i++) {
                    len = (len << 8) | (buf[pos++] & 0xFF);
                }
            }
            if (len < 0 || pos + len > end) {
                throw new IllegalArgumentException("DER length out of bounds");
            }
            int start = pos;
            pos += len;
            return new DerSlice(buf, start, pos);
        }

        byte[] readUnsignedIntBytes() {
            DerSlice s = expectTag(0x02);
            if (s.remaining() == 0) throw new IllegalArgumentException("empty DER integer");
            int first = s.buf[s.pos] & 0xFF;
            if ((first & 0x80) != 0) throw new IllegalArgumentException("negative DER integer");
            int p = s.pos;
            if (first == 0) {
                if (s.remaining() == 1) {
                    return new byte[] { 0 };
                }
                if ((s.buf[p + 1] & 0x80) == 0) {
                    throw new IllegalArgumentException("non-canonical DER integer");
                }
                p++;
            }
            return Arrays.copyOfRange(s.buf, p, s.end);
        }
    }

    private RsaOaepSha1() {}

    public static RsaPublicKey parseSpki(byte[] spkiDer) {
        if (spkiDer == null || spkiDer.length == 0) {
            throw new IllegalArgumentException("empty SPKI DER");
        }
        DerSlice top = new DerSlice(spkiDer, 0, spkiDer.length);
        DerSlice spkiSeq = top.expectTag(0x30);
        while (top.remaining() > 0) {
            if (top.buf[top.pos++] != 0) {
                throw new IllegalArgumentException("non-zero trailing bytes after SPKI");
            }
        }

        DerSlice algSeq = spkiSeq.expectTag(0x30);
        DerSlice oid = algSeq.expectTag(0x06);
        if (oid.remaining() != OID_RSA_ENCRYPTION.length) {
            throw new IllegalArgumentException("unsupported SPKI OID");
        }
        for (int i = 0; i < OID_RSA_ENCRYPTION.length; i++) {
            if (oid.buf[oid.pos + i] != OID_RSA_ENCRYPTION[i]) {
                throw new IllegalArgumentException("unsupported SPKI OID");
            }
        }
        if (algSeq.remaining() > 0) {
            DerSlice nul = algSeq.expectTag(0x05);
            if (nul.remaining() != 0 || algSeq.remaining() != 0) {
                throw new IllegalArgumentException("invalid SPKI algorithm parameters");
            }
        }

        DerSlice pubBits = spkiSeq.expectTag(0x03);
        if (spkiSeq.remaining() != 0 || pubBits.remaining() < 2) {
            throw new IllegalArgumentException("invalid SPKI bit string");
        }
        int unused = pubBits.buf[pubBits.pos++] & 0xFF;
        if (unused != 0) {
            throw new IllegalArgumentException("unexpected unused bits in SPKI");
        }

        DerSlice rsaSeq = pubBits.expectTag(0x30);
        if (pubBits.remaining() != 0) {
            throw new IllegalArgumentException("trailing bytes in SPKI bit string");
        }

        byte[] mod = rsaSeq.readUnsignedIntBytes();
        if (mod.length != RSA1024_BYTES || (mod[0] & 0x80) == 0 || (mod[RSA1024_BYTES - 1] & 1) == 0) {
            throw new IllegalArgumentException("SPICE requires 1024-bit odd RSA modulus");
        }

        byte[] exp = rsaSeq.readUnsignedIntBytes();
        if (rsaSeq.remaining() != 0) {
            throw new IllegalArgumentException("trailing bytes in RSA key sequence");
        }
        if (exp.length == 0 || exp.length > 8) {
            throw new IllegalArgumentException("unsupported RSA exponent length");
        }
        if ((exp[exp.length - 1] & 1) == 0 || (exp.length == 1 && (exp[0] & 0xFF) < 3)) {
            throw new IllegalArgumentException("invalid RSA exponent");
        }

        return new RsaPublicKey(mod, exp);
    }

    public static byte[] encrypt(byte[] spkiDer, byte[] plaintext) {
        byte[] seed = new byte[SHA1_BYTES];
        RNG.nextBytes(seed);
        try {
            return encryptWithSeed(spkiDer, plaintext, seed);
        } finally {
            Arrays.fill(seed, (byte) 0);
        }
    }

    public static byte[] encryptWithSeed(byte[] spkiDer, byte[] plaintext, byte[] seed20) {
        if (seed20 == null || seed20.length != SHA1_BYTES) {
            throw new IllegalArgumentException("OAEP seed must be 20 bytes");
        }
        byte[] plain = plaintext == null ? new byte[0] : plaintext;
        if (plain.length > MAX_PLAINTEXT_BYTES) {
            throw new IllegalArgumentException("plaintext exceeds 86 bytes");
        }

        RsaPublicKey key = parseSpki(spkiDer);
        int dbLen = RSA1024_BYTES - SHA1_BYTES - 1; /* 107 */
        byte[] db = new byte[dbLen];
        byte[] dbMask = new byte[dbLen];
        byte[] seedMask = new byte[SHA1_BYTES];
        byte[] em = new byte[RSA1024_BYTES];
        byte[] maskedDb = new byte[dbLen];
        try {
            MessageDigest sha1 = sha1Digest();
            byte[] lHash = sha1.digest(new byte[0]);
            System.arraycopy(lHash, 0, db, 0, SHA1_BYTES);
            int psLen = MAX_PLAINTEXT_BYTES - plain.length;
            db[SHA1_BYTES + psLen] = 0x01;
            if (plain.length > 0) {
                System.arraycopy(plain, 0, db, SHA1_BYTES + psLen + 1, plain.length);
            }

            mgf1Sha1(seed20, 0, SHA1_BYTES, dbMask, dbLen);
            em[0] = 0x00;
            for (int i = 0; i < dbLen; i++) {
                byte v = (byte) (db[i] ^ dbMask[i]);
                maskedDb[i] = v;
                em[1 + SHA1_BYTES + i] = v;
            }

            mgf1Sha1(maskedDb, 0, dbLen, seedMask, SHA1_BYTES);
            for (int i = 0; i < SHA1_BYTES; i++) {
                em[1 + i] = (byte) (seed20[i] ^ seedMask[i]);
            }

            BigInteger n = new BigInteger(1, key.modulus);
            BigInteger e = new BigInteger(1, key.exponent);
            BigInteger m = new BigInteger(1, em);
            BigInteger c = m.modPow(e, n);
            byte[] raw = c.toByteArray();

            byte[] out = new byte[RSA1024_BYTES];
            if (raw.length == RSA1024_BYTES) {
                System.arraycopy(raw, 0, out, 0, RSA1024_BYTES);
            } else if (raw.length < RSA1024_BYTES) {
                System.arraycopy(raw, 0, out, RSA1024_BYTES - raw.length, raw.length);
            } else if (raw.length == RSA1024_BYTES + 1 && raw[0] == 0) {
                System.arraycopy(raw, 1, out, 0, RSA1024_BYTES);
            } else {
                throw new IllegalStateException("unexpected RSA ciphertext size: " + raw.length);
            }
            return out;
        } finally {
            Arrays.fill(db, (byte) 0);
            Arrays.fill(dbMask, (byte) 0);
            Arrays.fill(seedMask, (byte) 0);
            Arrays.fill(maskedDb, (byte) 0);
            Arrays.fill(em, (byte) 0);
        }
    }

    private static void mgf1Sha1(byte[] seed, int seedOff, int seedLen, byte[] out, int maskLen) {
        MessageDigest sha1 = sha1Digest();
        byte[] ctr = new byte[4];
        int counter = 0;
        int pos = 0;
        while (pos < maskLen) {
            ctr[0] = (byte) ((counter >>> 24) & 0xFF);
            ctr[1] = (byte) ((counter >>> 16) & 0xFF);
            ctr[2] = (byte) ((counter >>> 8) & 0xFF);
            ctr[3] = (byte) (counter & 0xFF);
            sha1.reset();
            sha1.update(seed, seedOff, seedLen);
            sha1.update(ctr, 0, 4);
            byte[] digest = sha1.digest();
            int take = Math.min(SHA1_BYTES, maskLen - pos);
            System.arraycopy(digest, 0, out, pos, take);
            Arrays.fill(digest, (byte) 0);
            pos += take;
            counter++;
        }
    }

    private static MessageDigest sha1Digest() {
        try {
            return MessageDigest.getInstance("SHA-1");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-1 unavailable", e);
        }
    }
}
