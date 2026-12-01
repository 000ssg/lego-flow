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
            throw new RuntimeException("SHA-384 not available", ex);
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

}
