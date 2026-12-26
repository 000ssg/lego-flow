package ssg.legoflow.http3.quic;

import java.security.GeneralSecurityException;
import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * The AEAD primitives of RFC 9001 §5.2: AEAD_AES_128_GCM (the TLS 1.3
 * suite AES_128_GCM_SHA256, RFC 8452) and AEAD_CHACHA20_POLY1305_IETF
 * (RFC 8439).
 *
 * <p>AEAD_AES_128_GCM delegates to the JDK {@code AES/GCM/NoPadding}
 * transform (encrypt and decrypt; the JDK verifies the tag on decrypt).
 * AEAD_CHACHA20_POLY1305 is a self-contained composition of
 * {@link QuicChaCha20} and {@link QuicPoly1305} (no external provider):
 * the 32-byte one-time Poly1305 key is the first 32 bytes of the counter-0
 * block (RFC 8439 §2.6.1), the payload stream starts at block counter 1,
 * and the MAC runs over {@code AAD ‖ pad16(AAD) ‖ C ‖ pad16(C) ‖
 * len64(AAD) ‖ len64(C)} (RFC 8439 §2.8.1). The ciphertext is the
 * plaintext ciphertext followed by the 16-byte tag.
 *
 * <p>Pinned by the RFC 8439 Appendix A.4 one-time-key vectors, the §2.8.2
 * AEAD vector, the Appendix A.5 decryption vector, and the RFC 9001
 * Appendix A.5 ChaCha20-Poly1305 short-header vector.
 */
public final class QuicAead {

    /** The AEAD algorithms QUIC v1 can negotiate (RFC 9001 §5.3). */
    public enum Algorithm {
        /** AES-128 in GCM mode, 12-byte nonce, 16-byte tag. */
        AEAD_AES_128_GCM,
        /** AES-256 in GCM mode, 12-byte nonce, 16-byte tag. */
        AEAD_AES_256_GCM,
        /** ChaCha20 + Poly1305 (IETF variant), 12-byte nonce, 16-byte tag. */
        AEAD_CHACHA20_POLY1305
    }

    public static final int TAG_LENGTH = 16;
    public static final int NONCE_LENGTH = 12;

    private QuicAead() {
    }

    /**
     * The 32-byte one-time Poly1305 key for a ChaCha20 key/nonce pair
     * (RFC 8439 §2.6.1: run the block function once with counter 0 and
     * take bytes 0..31).
     */
    public static byte[] poly1305Key(byte[] key, byte[] nonce) {
        return QuicChaCha20.keystreamBlock(key, 0, nonce, 32);
    }

    /**
     * Encrypts {@code plaintext} under the AEAD and appends the 16-byte
     * tag.
     *
     * @return ciphertext ‖ tag
     */
    public static byte[] encrypt(Algorithm aead, byte[] key, byte[] nonce, byte[] aad, byte[] plaintext) {
        switch (aead) {
            case AEAD_AES_128_GCM, AEAD_AES_256_GCM -> {
                byte[] gcm = aesGcm(aead, key, nonce, aad, plaintext);
                return gcm; // JDK GCM output is ciphertext ‖ tag
            }
            case AEAD_CHACHA20_POLY1305 -> {
                byte[] ct = chachaXor(key, nonce, plaintext);
                byte[] out = new byte[ct.length + TAG_LENGTH];
                System.arraycopy(ct, 0, out, 0, ct.length);
                System.arraycopy(QuicPoly1305.tag(poly1305Key(key, nonce), macData(aad, ct)), 0, out, ct.length, TAG_LENGTH);
                return out;
            }
            default -> throw new IllegalArgumentException("unknown AEAD " + aead);
        }
    }

    /**
     * Verifies the trailing 16-byte tag and decrypts.
     *
     * @param ciphertextTag ciphertext ‖ tag
     * @return the plaintext
     * @throws QuicTlsException if the ciphertext is too short or the tag does not verify
     */
    public static byte[] decrypt(Algorithm aead, byte[] key, byte[] nonce, byte[] aad, byte[] ciphertextTag) {
        if (ciphertextTag.length < TAG_LENGTH) {
            throw new QuicTlsException("AEAD ciphertext shorter than the tag length (" + TAG_LENGTH + " bytes)");
        }
        switch (aead) {
            case AEAD_AES_128_GCM, AEAD_AES_256_GCM -> {
                try {
                    Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
                    c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
                    c.updateAAD(aad);
                    return c.doFinal(ciphertextTag);
                } catch (AEADBadTagException e) {
                    throw new QuicTlsException("AEAD authentication tag mismatch (" + aead + ")", e);
                } catch (GeneralSecurityException e) {
                    throw new QuicTlsException("AES-GCM decryption failed (" + aead + ")", e);
                }
            }
            case AEAD_CHACHA20_POLY1305 -> {
                byte[] ct = new byte[ciphertextTag.length - TAG_LENGTH];
                System.arraycopy(ciphertextTag, 0, ct, 0, ct.length);
                byte[] expected = QuicPoly1305.tag(poly1305Key(key, nonce), macData(aad, ct));
                if (!java.security.MessageDigest.isEqual(
                        expected, tailOf(ciphertextTag, TAG_LENGTH))) {
                    throw new QuicTlsException("AEAD authentication tag mismatch (AEAD_CHACHA20_POLY1305)");
                }
                return chachaXor(key, nonce, ct);
            }
            default -> throw new IllegalArgumentException("unknown AEAD " + aead);
        }
    }

    /**
     * The Poly1305 MAC buffer (RFC 8439 §2.8.1):
     * {@code AAD ‖ pad16(len AAD) ‖ C ‖ pad16(len C) ‖ le64(len AAD) ‖ le64(len C)}
     * — the padding is zero bytes.
     */
    static byte[] macData(byte[] aad, byte[] ct) {
        byte[] out = new byte[aad.length + (16 - aad.length % 16) % 16 + ct.length
                + (16 - ct.length % 16) % 16 + 16];
        int o = 0;
        System.arraycopy(aad, 0, out, o, aad.length);
        o += aad.length + (16 - aad.length % 16) % 16;
        System.arraycopy(ct, 0, out, o, ct.length);
        o += ct.length + (16 - ct.length % 16) % 16;
        writeLe64(out, o, aad.length);
        writeLe64(out, o + 8, ct.length);
        return out;
    }

    /** Encrypts with AES-GCM via the JDK; returns ciphertext ‖ tag. */
    private static byte[] aesGcm(Algorithm aead, byte[] key, byte[] nonce, byte[] aad, byte[] plaintext) {
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
            c.updateAAD(aad);
            return c.doFinal(plaintext);
        } catch (GeneralSecurityException e) {
            throw new QuicTlsException("AES-GCM encryption failed (" + aead + ")", e);
        }
    }

    /** XOR with the payload keystream (block counter 1 onward, RFC 8439 §2.8.2). */
    private static byte[] chachaXor(byte[] key, byte[] nonce, byte[] data) {
        if (nonce.length != NONCE_LENGTH) {
            throw new IllegalArgumentException("ChaCha20-Poly1305 nonce must be 12 bytes");
        }
        byte[] out = new byte[data.length];
        QuicChaCha20.keystream(key, 1, nonce, out, 0, data.length);
        for (int i = 0; i < data.length; i++) {
            out[i] = (byte) (out[i] ^ data[i]);
        }
        return out;
    }

    private static byte[] tailOf(byte[] b, int n) {
        byte[] t = new byte[n];
        System.arraycopy(b, b.length - n, t, 0, n);
        return t;
    }

    private static void writeLe64(byte[] out, int off, long v) {
        for (int i = 0; i < 8; i++) {
            out[off + i] = (byte) (v >>> (8 * i));
        }
    }
}
