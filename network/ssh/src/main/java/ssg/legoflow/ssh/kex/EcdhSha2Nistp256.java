package ssg.legoflow.ssh.kex;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.interfaces.ECPublicKey;
import java.security.spec.*;
import javax.crypto.KeyAgreement;
/**
 * ECDH key exchange using nistp256 curve with SHA-256 (RFC 5656).
 *
 * @since 0.1.0
 */
public final class EcdhSha2Nistp256 implements KexAlgorithm {

    private static final String CURVE_NAME = "secp256r1";
    private KeyPair keyPair;
    private byte[] sharedSecret;

    @Override
    public String name() {
        return "ecdh-sha2-nistp256";
    }

    @Override
    public String hashAlgorithm() {
        return "SHA-256";
    }

    @Override
    public void init() {
        try {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
            kpg.initialize(new ECGenParameterSpec(CURVE_NAME));
            keyPair = kpg.generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new RuntimeException("Failed to initialize ECDH", e);
        }
    }

    @Override
    public byte[] localPublicValue() {
        ECPublicKey pub = (ECPublicKey) keyPair.getPublic();
        // [FINDINGS.md ISSUE-2] DO NOT change to compressed format (0x02/0x03 prefix).
        // OpenSSH 8.9p1 disconnects with compressed EC points.
        // Must use uncompressed format (0x04 || 32-byte X || 32-byte Y = 65 bytes).
        // See: network/ssh/FINDINGS.md
        return encodeEcPoint(pub.getW(), 32);
    }

    @Override
    public byte[] computeSharedSecret(byte[] remotePublicValue) {
        try {
            ECPublicKey remotePub = decodeEcPublicKey(remotePublicValue, CURVE_NAME);
            KeyAgreement ka = KeyAgreement.getInstance("ECDH");
            ka.init(keyPair.getPrivate());
            ka.doPhase(remotePub, true);
            byte[] secret = ka.generateSecret();
            // [FREEZE-F4] K must be minimal big-endian bytes to match OpenSSH
            // (sshbuf_put_bignum2 in kexecdh.c). A fixed 32-byte encoding
            // diverges whenever K < 2^248 (~1/256 of connections), breaking
            // both H and the KDF.
            BigInteger K = new BigInteger(1, secret);
            byte[] rawBytes = K.toByteArray();
            if (rawBytes.length > 0 && rawBytes[0] == 0) {
                byte[] trimmed = new byte[rawBytes.length - 1];
                System.arraycopy(rawBytes, 1, trimmed, 0, trimmed.length);
                return trimmed;
            }
            return rawBytes;
        } catch (GeneralSecurityException e) {
            throw new RuntimeException("ECDH computation failed", e);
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
            //   H = HASH(string(V_C) || string(V_S)
            //          || string(I_C) || string(I_S)
            //          || string(K_S) || string(Q_C) || string(Q_S)
            //          || mpint(K))
            // I_C/I_S are the full KEXINIT messages (type byte + payload, no packet
            // padding). mpint(K) = [4-byte length][big-endian K, 0x00 pad if MSB set]:
            // OpenSSH hashes the shared-secret bignum2 buffer verbatim (kexgen.c
            // sshbuf_putb) — RFC 4253 §8 / RFC 5656 compliant. NO leading K.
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
     * Encodes an EC point in uncompressed format (0x04 || x || y).
     *
     * @param point     the EC point
     * @param fieldSize the field size in bytes (32 for P-256, 48 for P-384, 66 for P-521)
     * @return the encoded point
     */
    public static byte[] encodeEcPoint(ECPoint point, int fieldSize) {
        byte[] x = toFixedLength(point.getAffineX().toByteArray(), fieldSize);
        byte[] y = toFixedLength(point.getAffineY().toByteArray(), fieldSize);
        byte[] encoded = new byte[1 + fieldSize * 2];
        encoded[0] = 0x04;
        System.arraycopy(x, 0, encoded, 1, fieldSize);
        System.arraycopy(y, 0, encoded, 1 + fieldSize, fieldSize);
        return encoded;
    }

    /**
     * Encodes an EC point in compressed format (0x02 || x) for even Y, (0x03 || x) for odd Y.
     *
     * @param point     the EC point
     * @param fieldSize the field size in bytes (32 for P-256)
     * @return the encoded point
     */
    public static byte[] encodeEcPointCompressed(ECPoint point, int fieldSize) {
        byte[] x = toFixedLength(point.getAffineX().toByteArray(), fieldSize);
        // Determine compression prefix based on Y coordinate parity
        byte prefix = (point.getAffineY().testBit(0)) ? (byte) 0x03 : (byte) 0x02;
        byte[] encoded = new byte[1 + fieldSize];
        encoded[0] = prefix;
        System.arraycopy(x, 0, encoded, 1, fieldSize);
        return encoded;
    }

    /**
     * Decodes an EC public key from uncompressed point format.
     *
     * @param encoded   the encoded point (0x04 || x || y)
     * @param curveName the curve name (e.g., "secp256r1")
     * @return the EC public key
     */
    public static ECPublicKey decodeEcPublicKey(byte[] encoded, String curveName)
            throws GeneralSecurityException {
        if (encoded[0] != 0x04) {
            throw new IllegalArgumentException(
                    "Only uncompressed EC points are supported (len=" + encoded.length
                    + ", first=" + Integer.toHexString(encoded[0] & 0xFF) + ")");
        }
        int fieldSize = (encoded.length - 1) / 2;
        byte[] xBytes = new byte[fieldSize];
        byte[] yBytes = new byte[fieldSize];
        System.arraycopy(encoded, 1, xBytes, 0, fieldSize);
        System.arraycopy(encoded, 1 + fieldSize, yBytes, 0, fieldSize);
        BigInteger x = new BigInteger(1, xBytes);
        BigInteger y = new BigInteger(1, yBytes);

        KeyFactory kf = KeyFactory.getInstance("EC");
        AlgorithmParameters params = AlgorithmParameters.getInstance("EC");
        params.init(new ECGenParameterSpec(curveName));
        ECParameterSpec spec = params.getParameterSpec(ECParameterSpec.class);
        ECPublicKeySpec pubSpec = new ECPublicKeySpec(new ECPoint(x, y), spec);
        return (ECPublicKey) kf.generatePublic(pubSpec);
    }

    public static byte[] toFixedLength(byte[] input, int length) {
        if (input.length == length) return input;
        byte[] result = new byte[length];
        if (input.length > length) {
            // Strip leading zeros
            System.arraycopy(input, input.length - length, result, 0, length);
        } else {
            // Pad with leading zeros
            System.arraycopy(input, 0, result, length - input.length, input.length);
        }
        return result;
    }

}
