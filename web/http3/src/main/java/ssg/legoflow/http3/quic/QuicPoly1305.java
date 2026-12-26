package ssg.legoflow.http3.quic;

import java.math.BigInteger;

/**
 * The Poly1305 one-way authentication code (RFC 8439 §2.5).
 *
 * <p>Pure-Java implementation over {@link BigInteger} modular arithmetic
 * (p = 2^130 − 5, RFC 8439 §2.5.1). Every 16-byte value — the r and s
 * halves of the key, the message blocks, and the 16-byte tag — is a
 * LITTLE-ENDIAN integer: the tag is {@code a.toByteArray()} re-serialized
 * least-significant byte first, and a final partial block appends a single
 * 0x01 byte (a 1 bit at position 8·n) rather than zero padding. The
 * implementation is pinned by all eleven RFC 8439 Appendix A.3 vectors
 * (the four classic tags plus the seven supplementary R/S/data/tag sets),
 * which cover the little-endian ordering of r, s, and the block values —
 * a big-endian read of the key yields a different tag (Protocol Fix
 * Discipline: the vectors are the evidence, not the prose).
 */
public final class QuicPoly1305 {

    public static final int KEY_LENGTH = 32;
    public static final int TAG_LENGTH = 16;

    /** The Poly1305 prime p = 2^130 − 5 (RFC 8439 §2.5.1). */
    private static final BigInteger P = BigInteger.ONE.shiftLeft(130).subtract(BigInteger.valueOf(5));

    /**
     * The r clamp mask: clear bits 0-3 of bytes 0-3, 8-11 of bytes 4-7,
     * 16-19 of bytes 8-11, 24-27 of bytes 12-15, and the top two bits of
     * bytes 15 and 31 (RFC 8439 §2.5.1).
     */
    private static final BigInteger CLAMP = new BigInteger("0ffffffc0ffffffc0ffffffc0fffffff", 16);

    private QuicPoly1305() {
    }

    /**
     * Computes the 16-byte Poly1305 tag over {@code message} with the
     * 32-byte key {@code key} = r ‖ s (little-endian halves).
     *
     * @param key     32-byte one-time key
     * @param message the data to authenticate (may be empty)
     * @return the 16-byte tag (little-endian)
     */
    public static byte[] tag(byte[] key, byte[] message) {
        if (key.length != KEY_LENGTH) {
            throw new IllegalArgumentException("Poly1305 key must be 32 bytes");
        }
        BigInteger r = littleEndian(key, 0, 16).and(CLAMP);
        BigInteger s = littleEndian(key, 16, 16);
        BigInteger a = BigInteger.ZERO;
        // An empty message has ZERO blocks: a stays 0 and the tag is s
        // (RFC 8439 §2.5.1 step 2 runs once per 16-byte block).
        for (int off = 0; off < message.length; off += 16) {
            int n = Math.min(16, message.length - off);
            // Append a single 0x01 byte after the block (a 1 bit at 8·n),
            // never zero padding (RFC 8439 §2.5.1).
            BigInteger block = littleEndian(message, off, n).add(BigInteger.ONE.shiftLeft(8 * n));
            a = a.add(block).multiply(r).mod(P);
        }
        a = a.add(s);
        byte[] out = new byte[TAG_LENGTH];
        byte[] t = a.toByteArray();
        for (int i = 0; i < TAG_LENGTH; i++) {
            int idx = t.length - 1 - i;
            out[i] = idx >= 0 ? t[idx] : 0;
        }
        return out;
    }

    /**
     * Reads {@code len} bytes of {@code b} at {@code off} as a
     * little-endian unsigned integer (most-significant byte last).
     */
    private static BigInteger littleEndian(byte[] b, int off, int len) {
        byte[] rev = new byte[len];
        for (int i = 0; i < len; i++) {
            rev[i] = b[off + len - 1 - i];
        }
        return new BigInteger(1, rev);
    }
}
