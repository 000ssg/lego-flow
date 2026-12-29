package ssg.legoflow.http3.quic;

import java.security.GeneralSecurityException;
import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;

/**
 * QUIC header protection (RFC 9001 §5.4/§5.5): the 5-byte mask derived
 * from a 16-byte ciphertext sample, and the byte-0 / packet-number
 * masking.
 *
 * <p>The mask (RFC 9001 §5.4): for AEAD_AES_128_GCM and
 * AEAD_AES_256_GCM it is the first 5 bytes of {@code AES-ECB(hp, sample)}
 * (128/256-bit per the suite); for AEAD_CHACHA20_POLY1305 it
 * is the first 5 bytes of the ChaCha20 keystream with block counter
 * {@code sample[0..4)} read as little-endian and nonce
 * {@code sample[4..16)}.
 *
 * <p>Application (RFC 9001 §5.5): byte 0 of the header is XORed with
 * the low 4 bits of mask[0] in long headers (the type-specific bits are
 * clear, so only the reserved + PN-length bits are protected) and with
 * the low 5 bits in short headers; the packet-number bytes are XORed
 * with mask[1..pnLen]. The nonce of the packet's AEAD encryption is
 * the 12-byte iv XOR the FULL packet number left-padded to 12 bytes
 * (RFC 9001 §5.3) — the sample itself is taken from ciphertext bytes
 * {@code [pn_offset + 4, pn_offset + 20)}.
 *
 * <p>Pinned by the RFC 9001 A.2 (client Initial), A.3 (server Initial)
 * and A.5 (short header) vectors — mask, protected header, and the
 * A.5 nonce derivation included.
 */
public final class QuicHeaderProtection {

    public static final int MASK_LENGTH = 5;
    public static final int SAMPLE_LENGTH = 16;

    /** Long header: byte 0 protects the reserved bits + PN length (low 4). */
    private static final int BYTE0_LONG_MASK = 0x0f;
    /** Short header: byte 0 protects the PN length + spin/reserved/key phase (low 5). */
    private static final int BYTE0_SHORT_MASK = 0x1f;

    private QuicHeaderProtection() {
    }

    /**
     * Derives the 5-byte header-protection mask from the 16-byte sample
     * (RFC 9001 §5.4).
     */
    public static byte[] mask(QuicAead.Algorithm aead, byte[] hpKey, byte[] sample) {
        if (sample.length != SAMPLE_LENGTH) {
            throw new IllegalArgumentException("header-protection sample must be 16 bytes");
        }
        return switch (aead) {
            case AEAD_AES_128_GCM, AEAD_AES_256_GCM -> {
                // AES in ECB mode with the header-protection key —
                // 128-bit or 256-bit per the negotiated suite.
                byte[] block = aesEcb(hpKey, sample);
                yield java.util.Arrays.copyOf(block, MASK_LENGTH);
            }
            case AEAD_CHACHA20_POLY1305 -> {
                long counter = le32(sample, 0);
                byte[] nonce = java.util.Arrays.copyOfRange(sample, 4, 16);
                byte[] out = new byte[MASK_LENGTH];
                QuicChaCha20.keystream(hpKey, counter, nonce, out, 0, MASK_LENGTH);
                yield out;
            }
            default -> throw new IllegalArgumentException("unknown AEAD " + aead);
        };
    }

    /**
     * The packet nonce (RFC 9001 §5.3): the 12-byte iv with the full
     * packet number (up to 64 bits, big-endian) XORed into bytes 4-11
     * — left-padded to 12 bytes. For packet numbers below 2^32 this
     * reduces to bytes 8-11, the form pinned by the A.2/A.3/A.5
     * vectors.
     */
    public static byte[] nonce(byte[] iv, long packetNumber) {
        byte[] n = java.util.Arrays.copyOf(iv, QuicAead.NONCE_LENGTH);
        for (int i = 0; i < 8; i++) {
            n[11 - i] ^= (byte) ((packetNumber >>> (8 * i)) & 0xFF);
        }
        return n;
    }

    /**
     * The packet number in {@code pnLen} big-endian bytes at
     * {@code pnOffset}, as written (no unmasking).
     */
    static long readPacketNumber(byte[] header, int pnOffset, int pnLen) {
        long pn = 0;
        for (int i = 0; i < pnLen; i++) {
            pn = (pn << 8) | (header[pnOffset + i] & 0xFF);
        }
        return pn;
    }

    /**
     * Applies the mask to the unprotected header in place: byte 0 gets
     * the low 4 (long) / 5 (short) bits of mask[0], and the
     * {@code pnLen} packet-number bytes at {@code pnOffset} get
     * mask[1..pnLen].
     */
    public static void applyMask(byte[] header, int pnOffset, int pnLen, boolean longHeader, byte[] mask) {
        header[0] ^= (byte) (mask[0] & (longHeader ? BYTE0_LONG_MASK : BYTE0_SHORT_MASK));
        for (int i = 0; i < pnLen; i++) {
            header[pnOffset + i] ^= mask[1 + i];
        }
    }

    /**
     * Recovers the original packet number from the protected header
     * WITHOUT modifying it: the mask is XORed over the packet-number
     * bytes in place of the header (masking is an involution, so the
     * XOR is the unmask). Byte 0 is left untouched — its low bits are
     * masked identically but the caller does not need them for the
     * packet number.
     */
    public static long unmaskPacketNumber(byte[] header, int pnOffset, int pnLen, byte[] mask) {
        long pn = 0;
        for (int i = 0; i < pnLen; i++) {
            int b = (header[pnOffset + i] ^ mask[1 + i]) & 0xFF;
            pn = (pn << 8) | b;
        }
        return pn;
    }

    /** One AES-ECB block (the header-protection AES mask form, RFC 9001 §5.4). */
    private static byte[] aesEcb(byte[] key, byte[] pt) {
        try {
            Cipher c = Cipher.getInstance("AES/ECB/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"));
            return c.doFinal(pt);
        } catch (GeneralSecurityException e) {
            throw new QuicTlsException("AES-ECB header-protection mask failed", e);
        }
    }

    private static long le32(byte[] b, int o) {
        return (b[o] & 0xFF)
                | ((b[o + 1] & 0xFF) << 8)
                | ((b[o + 2] & 0xFF) << 16)
                | ((long) (b[o + 3] & 0xFF) << 24);
    }
}
