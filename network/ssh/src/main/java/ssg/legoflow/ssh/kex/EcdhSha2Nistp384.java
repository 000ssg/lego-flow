package ssg.legoflow.ssh.kex;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import javax.crypto.KeyAgreement;
/**
 * ECDH key exchange using nistp384 curve with SHA-384 (RFC 5656).
 *
 * @since 0.1.0
 */
public final class EcdhSha2Nistp384 implements KexAlgorithm {

    private static final String CURVE_NAME = "secp384r1";
    private KeyPair keyPair;

    @Override
    public String name() {
        return "ecdh-sha2-nistp384";
    }

    @Override
    public String hashAlgorithm() {
        return "SHA-384";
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
        return EcdhSha2Nistp256.encodeEcPoint(pub.getW(), 48);
    }

    @Override
    public byte[] computeSharedSecret(byte[] remotePublicValue) {
        try {
            ECPublicKey remotePub = EcdhSha2Nistp256.decodeEcPublicKey(remotePublicValue, CURVE_NAME);
            KeyAgreement ka = KeyAgreement.getInstance("ECDH");
            ka.init(keyPair.getPrivate());
            ka.doPhase(remotePub, true);
            byte[] secret = ka.generateSecret();
            // Return raw big-endian bytes for use in exchange hash.
            // computeExchangeHash wraps with writeBinary → correct mpint [4-len][raw-bytes]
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
            MessageDigest digest = MessageDigest.getInstance("SHA-384");
            // Per RFC 4253: H = HASH(K || Vc || Vs || Ckexinit || Skexinit || Pub || e || f || K)
            // OpenSSH encodes K as SSH mpint (with leading zero if MSB set)
            digest.update(toSshMpint(sharedSecret));
            digest.update(toLengthPrefixed(clientVersion.getBytes(StandardCharsets.UTF_8)));
            digest.update(toLengthPrefixed(serverVersion.getBytes(StandardCharsets.UTF_8)));
            digest.update(toLengthPrefixed(clientKexInit));
            digest.update(toLengthPrefixed(serverKexInit));
            digest.update(toLengthPrefixed(hostKey));
            digest.update(toLengthPrefixed(e));
            digest.update(toLengthPrefixed(f));
            digest.update(toSshMpint(sharedSecret));
            return digest.digest();
        } catch (NoSuchAlgorithmException ex) {
            throw new RuntimeException("SHA-384 not available", ex);
        }
    }

    /** Encodes a big-endian byte array as SSH mpint (with leading zero if MSB set). */
    private static byte[] toSshMpint(byte[] data) {
        // Skip leading zero bytes
        int start = 0;
        while (start < data.length && data[start] == 0) {
            start++;
        }
        int len = data.length - start;
        // If MSB is set, prepend a zero byte (per sshbuf_put_bignum2_bytes)
        boolean prepend = len > 0 && (data[start] & 0x80) != 0;
        byte[] result = new byte[len + (prepend ? 1 : 0)];
        if (prepend) {
            result[0] = 0;
        }
        if (len > 0) {
            System.arraycopy(data, start, result, prepend ? 1 : 0, len);
        }
        return result;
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

    private static void writeBuf(ByteBuffer buf, byte[] data) {
        buf.putInt(data.length);
        buf.put(data);
    }
}
