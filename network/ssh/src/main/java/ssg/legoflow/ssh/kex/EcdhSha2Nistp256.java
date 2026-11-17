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

    // P-256 field prime: p = 2^256 - 2^224 + 2^192 + 2^96 - 1
    private static final BigInteger P_256 = new BigInteger(
        "FFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFF", 16);

    // P-256 curve coefficient a = -3 mod p
    private static final BigInteger A_256 = P_256.subtract(BigInteger.valueOf(3));

    // P-256 curve coefficient b
    private static final BigInteger B_256 = new BigInteger(
        "5AC635D8AA3A93E7B3EBBD55769886BC651D06B0CC53B0F63BCE3C3E27D2604B", 16);

    private KeyPair keyPair;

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
        // OpenSSH uses compressed EC point format (0x02 or 0x03 prefix)
        // Compressed format: 33 bytes (1 prefix + 32 x-coordinate)
        return encodeEcPointCompressed(pub.getW(), 32);
    }

    @Override
    public byte[] computeSharedSecret(byte[] remotePublicValue) {
        try {
            ECPublicKey remotePub = decodeEcPublicKey(remotePublicValue, CURVE_NAME);
            KeyAgreement ka = KeyAgreement.getInstance("ECDH");
            ka.init(keyPair.getPrivate());
            ka.doPhase(remotePub, true);
            byte[] secret = ka.generateSecret();
            // For P-256, the shared secret is a 32-byte point on the curve.
            // Convert to fixed-length 32-byte representation (drop leading zeros if present).
            BigInteger K = new BigInteger(1, secret);
            byte[] bytes = K.toByteArray();
            if (bytes.length == 33 && bytes[0] == 0) {
                // Leading zero byte - strip it
                byte[] result = new byte[32];
                System.arraycopy(bytes, 1, result, 0, 32);
                return result;
            }
            if (bytes.length == 32) {
                return bytes;
            }
            throw new RuntimeException("Unexpected shared secret length: " + bytes.length);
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
            ByteBuffer buf = ByteBuffer.allocate(
                    4 + clientVersion.length() + 4 + serverVersion.length()
                    + 4 + clientKexInit.length + 4 + serverKexInit.length
                    + 4 + hostKey.length + 4 + e.length + 4 + f.length + 4 + sharedSecret.length + 256);
            writeBuf(buf, clientVersion.getBytes(StandardCharsets.UTF_8));
            writeBuf(buf, serverVersion.getBytes(StandardCharsets.UTF_8));
            writeBuf(buf, clientKexInit);
            writeBuf(buf, serverKexInit);
            writeBuf(buf, hostKey);
            writeBuf(buf, e);
            writeBuf(buf, f);
            writeBuf(buf, sharedSecret);
            buf.flip();
            byte[] data = new byte[buf.remaining()];
            buf.get(data);
            return digest.digest(data);
        } catch (NoSuchAlgorithmException ex) {
            throw new RuntimeException("SHA-256 not available", ex);
        }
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
     * Decodes an EC public key from compressed or uncompressed point format.
     *
     * @param encoded   the encoded point (0x02/0x03 for compressed, 0x04 for uncompressed)
     * @param curveName the curve name (e.g., "secp256r1")
     * @return the EC public key
     */
    public static ECPublicKey decodeEcPublicKey(byte[] encoded, String curveName)
            throws GeneralSecurityException {
        int prefix = encoded[0] & 0xFF;
        ECPoint point;

        if (prefix == 0x04) {
            // Uncompressed format: 0x04 || x || y
            int fieldSize = (encoded.length - 1) / 2;
            byte[] xBytes = new byte[fieldSize];
            byte[] yBytes = new byte[fieldSize];
            System.arraycopy(encoded, 1, xBytes, 0, fieldSize);
            System.arraycopy(encoded, 1 + fieldSize, yBytes, 0, fieldSize);
            point = new ECPoint(new BigInteger(1, xBytes), new BigInteger(1, yBytes));
        } else if (prefix == 0x02 || prefix == 0x03) {
            // Compressed format: 0x02/0x03 || x
            // Java's EC implementation can handle compressed points
            point = decodeCompressedPoint(encoded, curveName);
        } else {
            throw new IllegalArgumentException("Invalid EC point prefix: 0x" + Integer.toHexString(prefix));
        }

        KeyFactory kf = KeyFactory.getInstance("EC");
        AlgorithmParameters params = AlgorithmParameters.getInstance("EC");
        params.init(new ECGenParameterSpec(curveName));
        ECParameterSpec spec = params.getParameterSpec(ECParameterSpec.class);
        ECPublicKeySpec pubSpec = new ECPublicKeySpec(point, spec);
        return (ECPublicKey) kf.generatePublic(pubSpec);
    }

    /**
     * Decodes a compressed EC point by recovering y from x.
     * For P-256: y^2 = x^3 - 3x + b (mod p)
     */
    private static ECPoint decodeCompressedPoint(byte[] encoded, String curveName)
            throws GeneralSecurityException {
        int fieldSize = encoded.length - 1;
        byte[] xBytes = new byte[fieldSize];
        System.arraycopy(encoded, 1, xBytes, 0, fieldSize);
        BigInteger x = new BigInteger(1, xBytes);
        boolean yIsOdd = (encoded[0] & 0xFF) == 0x03;

        // Compute y^2 = x^3 + ax + b (mod p)
        BigInteger y2 = x.multiply(x).multiply(x)
                .add(A_256.multiply(x))
                .add(B_256)
                .mod(P_256);

        // Compute square root modulo p
        // For P-256, p ≡ 3 (mod 4), so: y = y2^((p+1)/4) mod p
        BigInteger exponent = P_256.add(BigInteger.ONE).shiftRight(2);
        BigInteger y = y2.modPow(exponent, P_256);

        // Ensure y has the correct parity
        if (!y.testBit(0) && yIsOdd) {
            y = P_256.subtract(y);
        } else if (y.testBit(0) && !yIsOdd) {
            y = P_256.subtract(y);
        }

        return new ECPoint(x, y);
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

    private static void writeBuf(ByteBuffer buf, byte[] data) {
        buf.putInt(data.length);
        buf.put(data);
    }
}
