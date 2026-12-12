package ssg.legoflow.ssh.kex;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.*;
import javax.crypto.KeyAgreement;
/**
 * Curve25519 key exchange with SHA-256 (RFC 8731).
 *
 * <p>Uses the X25519 key agreement scheme. The public values are 32-byte
 * Curve25519 points exchanged as opaque byte strings.
 *
 * @since 0.1.0
 */
public final class Curve25519Sha256 implements KexAlgorithm {

    private KeyPair keyPair;

    @Override
    public String name() {
        return "curve25519-sha256";
    }

    @Override
    public String hashAlgorithm() {
        return "SHA-256";
    }

    @Override
    public void init() {
        try {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("X25519");
            keyPair = kpg.generateKeyPair();
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException("X25519 not available", e);
        }
    }

    @Override
    public byte[] localPublicValue() {
        // X25519 public key raw bytes (32 bytes)
        byte[] encoded = keyPair.getPublic().getEncoded();
        // The raw 32-byte key starts at offset 12 in the X.509 encoding
        if (encoded.length > 32) {
            byte[] raw = new byte[32];
            System.arraycopy(encoded, encoded.length - 32, raw, 0, 32);
            return raw;
        }
        return encoded;
    }

    @Override
    public byte[] computeSharedSecret(byte[] remotePublicValue) {
        try {
            KeyFactory kf = KeyFactory.getInstance("X25519");
            // Build an X25519 public key from raw bytes
            java.security.spec.X509EncodedKeySpec x509Spec = buildX25519PublicKeySpec(remotePublicValue);
            PublicKey remotePub = kf.generatePublic(x509Spec);

            KeyAgreement ka = KeyAgreement.getInstance("X25519");
            ka.init(keyPair.getPrivate());
            ka.doPhase(remotePub, true);
            byte[] secret = ka.generateSecret();

            // Check for all-zeros (rejected per RFC 8731)
            boolean allZero = true;
            for (byte b : secret) {
                if (b != 0) {
                    allZero = false;
                    break;
                }
            }
            if (allZero) {
                throw new IllegalArgumentException("X25519 shared secret is all zeros");
            }

            // [FREEZE-F4] Return minimal big-endian bytes (OpenSSH bignum2 K).
            BigInteger K = new BigInteger(1, secret);
            byte[] rawBytes = K.toByteArray();
            if (rawBytes.length > 0 && rawBytes[0] == 0) {
                byte[] trimmed = new byte[rawBytes.length - 1];
                System.arraycopy(rawBytes, 1, trimmed, 0, trimmed.length);
                return trimmed;
            }
            return rawBytes;
        } catch (GeneralSecurityException e) {
            throw new RuntimeException("X25519 computation failed", e);
        }
    }

    @Override
    public byte[] computeExchangeHash(
            String clientVersion, String serverVersion,
            byte[] clientKexInit, byte[] serverKexInit,
            byte[] hostKey, byte[] e, byte[] f, byte[] sharedSecret) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            // [FREEZE-F4] H per OpenSSH kex_gen_hash (kexgen.c, identical in
            // 8.7/8.9/master), verified against a captured OpenSSH 8.9p1
            // server signature (doc/plans/claude-fixes/WIP.md):
            // string(V_C) || string(V_S) || string(I_C) || string(I_S) || string(K_S)
            // || string(Q_C) || string(Q_S) || mpint(K)
            // I_C/I_S are full KEXINIT messages (type byte + payload, no packet
            // padding). mpint(K) = [4-byte length][big-endian K, 0x00 pad if MSB
            // set] — OpenSSH hashes the shared-secret bignum2 buffer verbatim;
            // no leading K. See doc/plans/claude-fixes/WIP.md.
            digest.update(toLengthPrefixed(clientVersion.getBytes(StandardCharsets.UTF_8)));
            digest.update(toLengthPrefixed(serverVersion.getBytes(StandardCharsets.UTF_8)));
            digest.update(toLengthPrefixed(clientKexInit));
            digest.update(toLengthPrefixed(serverKexInit));
            digest.update(toLengthPrefixed(hostKey));
            digest.update(toLengthPrefixed(e));
            digest.update(toLengthPrefixed(f));
            digest.update(BigIntegerUtils.toMpintBytes(sharedSecret)); // mpint K
            return digest.digest();
        } catch (NoSuchAlgorithmException ex) {
            throw new RuntimeException("SHA-256 not available", ex);
        }
    }

    /** Encodes data as SSH length-prefixed string (4-byte length + data). */
    private static byte[] toLengthPrefixed(byte[] data) {
        byte[] len = new byte[4];
        ByteBuffer buf = ByteBuffer.allocate(4);
        buf.putInt(data.length);
        buf.flip();
        buf.get(len);
        byte[] result = new byte[4 + data.length];
        System.arraycopy(len, 0, result, 0, 4);
        System.arraycopy(data, 0, result, 4, data.length);
        return result;
    }

    /**
     * Builds an X.509-encoded X25519 public key spec from raw 32-byte key.
     */
    private static java.security.spec.X509EncodedKeySpec buildX25519PublicKeySpec(byte[] rawKey) {
        // X.509 SubjectPublicKeyInfo wrapping for X25519
        // 30 2A 30 05 06 03 2B 65 6E 03 21 00 <32 bytes>
        byte[] prefix = new byte[]{
            (byte) 0x30, (byte) 0x2A, (byte) 0x30, (byte) 0x05, (byte) 0x06, (byte) 0x03,
            (byte) 0x2B, (byte) 0x65, (byte) 0x6E, (byte) 0x03, (byte) 0x21, (byte) 0x00
        };
        byte[] encoded = new byte[prefix.length + 32];
        System.arraycopy(prefix, 0, encoded, 0, prefix.length);
        System.arraycopy(rawKey, 0, encoded, prefix.length, Math.min(rawKey.length, 32));
        return new java.security.spec.X509EncodedKeySpec(encoded);
    }
}
