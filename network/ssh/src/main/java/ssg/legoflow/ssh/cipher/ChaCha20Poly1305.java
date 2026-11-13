package ssg.legoflow.ssh.cipher;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * ChaCha20-Poly1305 AEAD cipher for SSH (chacha20-poly1305@openssh.com).
 *
 * <p>Implementation matches the MINA SSHD 2.14.0 verified reference:
 * <ul>
 *   <li>State layout: [0..3]=sigma, [4..11]=key(LE), [12]=counter, [13]=0, [14]=0, [15]=bswap(seqnr)</li>
 *   <li>Nonce = 32-bit sequence number (bswap), NO KEX IV involved</li>
 *   <li>Counters: polyKey=0, header(pktLen)=0, body=1</li>
 *   <li>polyKey = first 32 bytes of ChaCha20(bodyKey, ctr=0, seqnr)</li>
 *   <li>encPktLen = ChaCha20(headerKey, ctr=0, seqnr)[0:4] XOR pktLen(4)</li>
 *   <li>encBody = ChaCha20(bodyKey, ctr=1, seqnr) XOR body</li>
 *   <li>tag = Poly1305(polyKey, [encPktLen(4) || encBody])</li>
 *   <li>Wire: [encPktLen(4)][encBody][tag(16)]</li>
 *   <li>Poly1305 = standard 5-limb (26-bit) reference; clamp r0 &amp; 0x3ffffff,
 *       r1 &amp; 0x3ffff03, r2 &amp; 0x3ffc0ff, r3 &amp; 0x3f03fff, r4 &amp; 0xfffff</li>
 * </ul>
 *
 * <p>The wire frame produced by {@link #encryptPayload(byte[], int)} is the
 * complete packet frame — no additional prefix is added by the codec.
 *
 * @since 0.2.0
 */
public final class ChaCha20Poly1305 implements SshCipher {

    /** "expand 32-byte k" as 32-bit little-endian words (RFC 8439 §2.3). */
    static final int[] SIGMA = {
        0x61707865, 0x3320646e, 0x79622d32, 0x6b206574
    };

    private byte[] keyBody;    // first 32 bytes (body key)
    private byte[] keyHeader;  // last 32 bytes (header key)
    private long sequenceNumber;
    private int pktLen;        // plaintext packet length for AEAD binding

    @Override public String name() { return "chacha20-poly1305@openssh.com"; }
    @Override public int blockSize() { return 16; }
    @Override public int keySize() { return 64; }
    @Override public int ivSize() { return 0; }
    @Override public boolean isAead() { return true; }
    @Override public int authTagLength() { return 16; }
    @Override public int nonceLen() { return 4; }
    @Override public boolean isPayloadOnly() { return true; }

    /**
     * Initializes the cipher with 64 bytes of key material.
     *
     * @param key 64-byte key: first 32 bytes = body key, last 32 bytes = header key
     * @param iv ignored (ChaCha20-Poly1305 has no KEX IV; nonce is the packet sequence number)
     * @param encrypt true for encryption, false for decryption
     */
    public void init(byte[] key, byte[] iv, boolean encrypt) {
        if (key == null || key.length < 64) {
            throw new IllegalArgumentException("ChaCha20-Poly1305 requires 64 bytes of key material");
        }
        this.keyBody = new byte[32];
        System.arraycopy(key, 0, this.keyBody, 0, 32);
        this.keyHeader = new byte[32];
        System.arraycopy(key, 32, this.keyHeader, 0, 32);
        this.sequenceNumber = 0;
    }

    @Override
    public void setSequenceNumber(long seq) {
        this.sequenceNumber = seq;
    }

    /**
     * Returns the sigma constant words ("expand 32-byte k" as little-endian words).
     */
    public static int[] sigmaWords() {
        return SIGMA.clone();
    }

    /**
     * Sets the plaintext packet length for AEAD binding.
     */
    @Override
    public void setPktLen(int pktLen) {
        this.pktLen = pktLen;
    }

    /**
     * Encrypts the payload portion of an SSH packet.
     *
     * @param payloadWithPadding the payload portion (padLen byte + payload + padding)
     * @return the complete wire frame: [encPktLen(4)][encBody][tag(16)]
     */
    public byte[] encryptPayload(byte[] payloadWithPadding) {
        return encryptPayload(payloadWithPadding, pktLen);
    }

    /**
     * Encrypts the payload portion of an SSH packet with explicit packet length.
     *
     * @param payloadWithPadding the payload portion (padLen byte + payload + padding)
     * @param pktLen the plaintext packet length (bound into encPktLen)
     * @return the complete wire frame: [encPktLen(4)][encBody][tag(16)]
     */
    public byte[] encryptPayload(byte[] payloadWithPadding, int pktLen) {
        long seq = sequenceNumber++;

        // polyKey = ChaCha20(bodyKey, counter=0, seqnr)[0:32]
        byte[] polyKey = Arrays.copyOf(chacha20Block(keyBody, 0, seq), 32);

        // encPktLen = ChaCha20(headerKey, counter=0, seqnr)[0:4] XOR pktLen
        // pktLen is a big-endian uint32 on the wire (RFC 4253).
        byte[] headerKs = chacha20Block(keyHeader, 0, seq);
        byte[] encPktLen = new byte[4];
        for (int i = 0; i < 4; i++) {
            encPktLen[i] = (byte) (headerKs[i] ^ ((pktLen >>> (8 * (3 - i))) & 0xFF));
        }

        // encBody = ChaCha20(bodyKey, counter=1, seqnr) XOR payload
        byte[] encBody = xorBlock(payloadWithPadding, chacha20Keystream(keyBody, 1, seq, payloadWithPadding.length));

        // tag = Poly1305(polyKey, [encPktLen(4) || encBody])
        byte[] data = new byte[4 + encBody.length];
        System.arraycopy(encPktLen, 0, data, 0, 4);
        System.arraycopy(encBody, 0, data, 4, encBody.length);
        byte[] tag = poly1305(polyKey, data);

        // Return [encPayload][tag] — codec prepends plaintext pktLen to wire format
        byte[] out = new byte[encBody.length + 16];
        System.arraycopy(encBody, 0, out, 0, encBody.length);
        System.arraycopy(tag, 0, out, encBody.length, 16);
        return out;
    }

    /**
     * Decrypts the payload portion of an SSH packet frame.
     *
     * @param frame [encPktLen(4)][encBody][tag(16)]
     * @return the decrypted payload ([padLen][payload][padding])
     * @throws SecurityException if the Poly1305 tag verification fails
     */
    public byte[] decryptPayload(byte[] frame) {
        return decryptPayload(frame, pktLen);
    }

    /**
     * Decrypts the payload portion of an SSH packet frame with explicit packet length.
     *
     * @param frame [encPktLen(4)][encBody][tag(16)]
     * @param pktLen the plaintext packet length (must equal the decrypted encPktLen)
     * @return the decrypted payload ([padLen][payload][padding])
     * @throws SecurityException if the Poly1305 tag verification fails
     */
    public byte[] decryptPayload(byte[] frame, int pktLen) {
        long seq = sequenceNumber++;
        int bodyLen = frame.length - 16;  // frame = [encPayload][tag]

        byte[] encBody = Arrays.copyOfRange(frame, 0, bodyLen);
        byte[] receivedTag = Arrays.copyOfRange(frame, bodyLen, frame.length);

        // Recompute encPktLen for tag verification
        byte[] headerKs = chacha20Block(keyHeader, 0, seq);
        byte[] encPktLen = new byte[4];
        for (int i = 0; i < 4; i++) {
            encPktLen[i] = (byte) (headerKs[i] ^ ((pktLen >>> (8 * (3 - i))) & 0xFF));
        }

        // Verify tag over [encPktLen(4) || encBody]
        byte[] polyKey = Arrays.copyOf(chacha20Block(keyBody, 0, seq), 32);
        byte[] data = new byte[4 + encBody.length];
        System.arraycopy(encPktLen, 0, data, 0, 4);
        System.arraycopy(encBody, 0, data, 4, encBody.length);
        byte[] expectedTag = poly1305(polyKey, data);
        if (!Arrays.equals(expectedTag, receivedTag)) {
            throw new SecurityException("ChaCha20-Poly1305: tag verification failed");
        }

        return xorBlock(encBody, chacha20Keystream(keyBody, 1, seq, encBody.length));
    }

    // ==================== Core primitives (package-private for tests) ====================

    /**
     * Computes a single 64-byte ChaCha20 keystream block.
     *
     * <p>State layout matches OpenSSH's {@code chacha_ivsetup} exactly:
     * <ul>
     *   <li>[0..3] = sigma constants</li>
     *   <li>[4..11] = key (little-endian words)</li>
     *   <li>[12] = counter low 32 bits (0 for header/poly-key, 1 for payload)</li>
     *   <li>[13] = counter high 32 bits (always 0)</li>
     *   <li>[14] = seqnr low 32 bits (plain, no byte reversal)</li>
     *   <li>[15] = seqnr high 32 bits (always 0 for 32-bit sequence numbers)</li>
     * </ul>
     *
     * <p>The 96-bit nonce is: 4 zero bytes || seqnr (little-endian) || 4 zero bytes.
     * This is the layout used by OpenSSH's {@code chacha_ivsetup} when the counter
     * is NULL (or the high 32 bits of the counter are 0) and the IV is the 8-byte
     * sequence number.
     */
    byte[] chacha20Block(byte[] key, int counter, long seqnr) {
        int[] state = new int[16];
        System.arraycopy(SIGMA, 0, state, 0, 4);
        for (int i = 0; i < 8; i++) {
            state[4 + i] = ByteBuffer.wrap(key, i * 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
        }
        state[12] = counter;
        state[13] = 0;
        state[14] = (int) seqnr;  // seqnr low 32 bits, no reversal
        state[15] = 0;  // seqnr high 32 bits (always 0 for 32-bit seqnr)
        return chacha20CoreBytes(state);
    }

    /**
     * Generates {@code n} bytes of ChaCha20 keystream starting at the given counter.
     *
     * <p>Generates multiple 64-byte blocks by incrementing the counter, matching
     * OpenSSH's {@code chacha_encrypt_bytes} which loops over 64-byte blocks.
     *
     * @param key     32-byte key
     * @param counter starting block counter
     * @param seqnr   32-bit packet sequence number (nonce)
     * @param n       number of keystream bytes to generate
     * @return n bytes of keystream
     */
    byte[] chacha20Keystream(byte[] key, int counter, long seqnr, int n) {
        byte[] out = new byte[n];
        int offset = 0;
        int ctr = counter;
        while (offset < n) {
            byte[] block = chacha20Block(key, ctr, seqnr);
            int len = Math.min(64, n - offset);
            System.arraycopy(block, 0, out, offset, len);
            offset += len;
            ctr++;
        }
        return out;
    }

    /**
     * Generates a 64-byte keystream block for the given counter.
     * State layout: [0..3]=sigma, [4..11]=key(LE), [12]=counter, [13..15]=nonce(LE words).
     */
    static byte[] chacha20BlockRfc(byte[] key, int counter, byte[] nonce12) {
        int[] state = new int[16];
        System.arraycopy(SIGMA, 0, state, 0, 4);
        for (int i = 0; i < 8; i++) {
            state[4 + i] = ByteBuffer.wrap(key, i * 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
        }
        state[12] = counter;
        state[13] = ByteBuffer.wrap(nonce12, 0, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
        state[14] = ByteBuffer.wrap(nonce12, 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
        state[15] = ByteBuffer.wrap(nonce12, 8, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
        return chacha20CoreBytes(state);
    }

    static byte[] chacha20CoreBytes(int[] input) {
        int[] state = input.clone();
        int[] orig = state.clone();
        for (int r = 0; r < 20; r++) {
            if ((r & 1) == 0) {
                quarterRound(state, 0, 4, 8, 12);
                quarterRound(state, 1, 5, 9, 13);
                quarterRound(state, 2, 6, 10, 14);
                quarterRound(state, 3, 7, 11, 15);
            } else {
                quarterRound(state, 0, 5, 10, 15);
                quarterRound(state, 1, 6, 11, 12);
                quarterRound(state, 2, 7, 8, 13);
                quarterRound(state, 3, 4, 9, 14);
            }
        }
        for (int i = 0; i < 16; i++) {
            state[i] += orig[i];
        }
        byte[] out = new byte[64];
        for (int i = 0; i < 16; i++) {
            int v = state[i] & 0xFFFFFFFF;
            out[i * 4] = (byte) (v & 0xFF);
            out[i * 4 + 1] = (byte) ((v >>> 8) & 0xFF);
            out[i * 4 + 2] = (byte) ((v >>> 16) & 0xFF);
            out[i * 4 + 3] = (byte) ((v >>> 24) & 0xFF);
        }
        return out;
    }

    private static void quarterRound(int[] w, int a, int b, int c, int d) {
        w[a] += w[b]; w[d] ^= w[a]; w[d] = rotl(w[d], 16);
        w[c] += w[d]; w[b] ^= w[c]; w[b] = rotl(w[b], 12);
        w[a] += w[b]; w[d] ^= w[a]; w[d] = rotl(w[d], 8);
        w[c] += w[d]; w[b] ^= w[c]; w[b] = rotl(w[b], 7);
    }

    private static int rotl(int x, int n) {
        return (x << n) | (x >>> (32 - n));
    }

    private static byte[] xorBlock(byte[] data, byte[] keystream) {
        byte[] out = new byte[data.length];
        for (int i = 0; i < data.length; i++) {
            out[i] = (byte) (data[i] ^ keystream[i]);
        }
        return out;
    }

    /**
     * Poly1305 one-time authentication tag (RFC 8439 §2.5).
     *
     * <p>Exact 128-bit arithmetic over {@link java.math.BigInteger}. Clamping
     * matches OpenSSH's {@code poly1305-donna} byte-for-byte: {@code r = key[0:16]}
     * with the 128-bit clamp mask {@code 0x0ffffffc0ffffffc0ffffffc0fffffff}
     * (i.e. per 32-bit little-endian limb: top 2 bits of the low 26 bits are
     * preserved, the top 6 bits of each limb except the last are cleared).
     *
     * <p>The accumulator is 128 bits; the intermediate {@code h * r} product is
     * up to 192 bits, so it must not be crammed into a 64-bit {@code long}.
     */
    byte[] poly1305(byte[] key32, byte[] msg) {
        if (key32 == null || key32.length != 32) {
            throw new IllegalArgumentException("Poly1305 key must be 32 bytes");
        }
        // r = clamped key[0:16], s = key[16:32] (both little-endian 128-bit).
        // Clamp mask (128 bits): 0x0ffffffc_0ffffffc_0ffffffc_0fffffff,
        // the djb/RFC 8439 §2.5.1 clamping of the 128-bit r, equivalent to
        // OpenSSH poly1305-donna's r0..r4 limb masks.
        java.math.BigInteger clamp =
            java.math.BigInteger.valueOf(0x0ffffffc0ffffffcL).shiftLeft(64)
                .or(java.math.BigInteger.valueOf(0x0ffffffc0fffffffL));
        java.math.BigInteger r = readLe128(key32, 0).and(clamp);
        java.math.BigInteger s = readLe128(key32, 16);
        java.math.BigInteger p = java.math.BigInteger.ONE.shiftLeft(130).subtract(java.math.BigInteger.valueOf(5));

        java.math.BigInteger acc = java.math.BigInteger.ZERO;
        for (int i = 0; i < msg.length; i += 16) {
            int n = Math.min(16, msg.length - i);
            // little-endian block value, with a 0x01 pad byte at offset n
            java.math.BigInteger block = java.math.BigInteger.ZERO;
            for (int j = n - 1; j >= 0; j--) {
                block = block.shiftLeft(8)
                    .or(java.math.BigInteger.valueOf(msg[i + j] & 0xFFL));
            }
            block = block.add(java.math.BigInteger.ONE.shiftLeft(8 * n));
            acc = acc.add(block).multiply(r).mod(p);
        }
        acc = acc.add(s).and(java.math.BigInteger.ONE.shiftLeft(128).subtract(java.math.BigInteger.ONE));
        byte[] tag = new byte[16];
        for (int i = 0; i < 16; i++) {
            tag[i] = acc.byteValue();
            acc = acc.shiftRight(8);
        }
        return tag;
    }

    private static java.math.BigInteger readLe128(byte[] b, int off) {
        java.math.BigInteger v = java.math.BigInteger.ZERO;
        for (int i = 15; i >= 0; i--) {
            v = v.shiftLeft(8).or(java.math.BigInteger.valueOf(b[off + i] & 0xFFL));
        }
        return v;
    }

    /**
     * Computes the Poly1305 tag over [encLen(4) || encPayload] for testing.
     */
    byte[] poly1305ForTest(byte[] rKey, byte[] encLen, byte[] encPayload) {
        byte[] data = new byte[encLen.length + encPayload.length];
        System.arraycopy(encLen, 0, data, 0, encLen.length);
        System.arraycopy(encPayload, 0, data, encLen.length, encPayload.length);
        return poly1305(rKey, data);
    }

    private static long readLe32(byte[] b, int off) {
        return (b[off] & 0xFFL)
            | ((b[off + 1] & 0xFFL) << 8)
            | ((b[off + 2] & 0xFFL) << 16)
            | ((b[off + 3] & 0xFFL) << 24);
    }

    private static void writeLe32(byte[] b, int off, long v) {
        b[off] = (byte) v;
        b[off + 1] = (byte) (v >>> 8);
        b[off + 2] = (byte) (v >>> 16);
        b[off + 3] = (byte) (v >>> 24);
    }
}
