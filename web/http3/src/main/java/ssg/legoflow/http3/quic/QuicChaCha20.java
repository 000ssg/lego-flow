package ssg.legoflow.http3.quic;

import java.util.Arrays;

/**
 * The ChaCha20 block function and stream cipher (RFC 8439 §2.3/§2.4).
 *
 * <p>Pure-Java implementation, pinned by the RFC 8439 test vectors:
 * §2.3.2 (block function), Appendix A.1 (keystream). The block state is
 * 16 little-endian 32-bit words; the 12-byte nonce occupies words 13-15
 * and the 32-bit block counter word 12 (RFC 8439 §2.3).
 */
public final class QuicChaCha20 {

    public static final int BLOCK_SIZE = 64;
    public static final int KEY_LENGTH = 32;
    public static final int NONCE_LENGTH = 12;

    /** "expand 32-byte k" constant (RFC 8439 §2.3). */
    private static final int[] CONSTANTS = {0x61707865, 0x3320646e, 0x79622d32, 0x6b206574};

    private QuicChaCha20() {
    }

    /**
     * One ChaCha20 block (RFC 8439 §2.3.1): the 20-round (10 double rounds)
     * quarter-round function followed by addition of the original state.
     *
     * @param key     32-byte key
     * @param counter 32-bit block counter
     * @param nonce   12-byte nonce
     * @param out     64-byte destination
     */
    public static void block(byte[] key, long counter, byte[] nonce, byte[] out) {
        if (key.length != KEY_LENGTH) {
            throw new IllegalArgumentException("ChaCha20 key must be 32 bytes");
        }
        if (nonce.length != NONCE_LENGTH) {
            throw new IllegalArgumentException("ChaCha20 nonce must be 12 bytes");
        }
        int[] x = new int[16];
        x[0] = CONSTANTS[0];
        x[1] = CONSTANTS[1];
        x[2] = CONSTANTS[2];
        x[3] = CONSTANTS[3];
        for (int i = 0; i < 8; i++) {
            x[4 + i] = le32(key, i * 4);
        }
        x[12] = (int) (counter & 0x7FFFFFFF);
        for (int i = 0; i < 3; i++) {
            x[13 + i] = le32(nonce, i * 4);
        }

        int[] st = Arrays.copyOf(x, 16);
        for (int round = 0; round < 10; round++) {
            quarterRound(st, 0, 4, 8, 12);
            quarterRound(st, 1, 5, 9, 13);
            quarterRound(st, 2, 6, 10, 14);
            quarterRound(st, 3, 7, 11, 15);
            quarterRound(st, 0, 5, 10, 15);
            quarterRound(st, 1, 6, 11, 12);
            quarterRound(st, 2, 7, 8, 13);
            quarterRound(st, 3, 4, 9, 14);
        }
        for (int i = 0; i < 16; i++) {
            int w = st[i] + x[i];
            out[i * 4] = (byte) w;
            out[i * 4 + 1] = (byte) (w >>> 8);
            out[i * 4 + 2] = (byte) (w >>> 16);
            out[i * 4 + 3] = (byte) (w >>> 24);
        }
    }

    /**
     * ChaCha20 keystream (RFC 8439 §2.4): successive blocks with increasing
     * counters, little-endian serialized, concatenated.
     *
     * @param startCounter first block counter
     */
    public static void keystream(byte[] key, long startCounter, byte[] nonce, byte[] out, int off, int len) {
        byte[] block = new byte[BLOCK_SIZE];
        long counter = startCounter;
        int pos = off;
        while (len - (pos - off) > 0) {
            block(key, counter, nonce, block);
            int n = Math.min(BLOCK_SIZE, len - (pos - off));
            System.arraycopy(block, 0, out, pos, n);
            pos += n;
            counter++;
        }
    }

    /**
     * First {@code length} bytes of the keystream with the given counter —
     * the Poly1305 one-time key generation form (RFC 8439 §2.6.1 runs the
     * block function once with counter 0 and takes bytes 0..31).
     */
    public static byte[] keystreamBlock(byte[] key, long counter, byte[] nonce, int length) {
        if (length > BLOCK_SIZE) {
            throw new IllegalArgumentException("length must be <= " + BLOCK_SIZE);
        }
        byte[] full = new byte[BLOCK_SIZE];
        block(key, counter, nonce, full);
        return Arrays.copyOf(full, length);
    }

    /**
     * The quarter round (RFC 8439 §2.1): LEFT rolls of 16, 12, 8, 7 bits.
     * This is the IETF ChaCha20 — NOT the 12/7/9/18 scheme of the
     * original Bernstein draft (a different stream; caught by the §2.1.1
     * quarter-round and §2.3.2/A.1 block vector pins).
     */
    private static void quarterRound(int[] v, int a, int b, int c, int d) {
        v[a] = v[a] + v[b];
        v[d] ^= v[a];
        v[d] = Integer.rotateLeft(v[d], 16);
        v[c] = v[c] + v[d];
        v[b] ^= v[c];
        v[b] = Integer.rotateLeft(v[b], 12);
        v[a] = v[a] + v[b];
        v[d] ^= v[a];
        v[d] = Integer.rotateLeft(v[d], 8);
        v[c] = v[c] + v[d];
        v[b] ^= v[c];
        v[b] = Integer.rotateLeft(v[b], 7);
    }

    private static int le32(byte[] b, int off) {
        return (b[off] & 0xFF)
                | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16)
                | ((b[off + 3] & 0xFF) << 24);
    }
}
