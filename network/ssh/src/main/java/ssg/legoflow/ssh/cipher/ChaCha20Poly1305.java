package ssg.legoflow.ssh.cipher;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Objects;

/**
 * ChaCha20-Poly1305 AEAD cipher for SSH (chacha20-poly1305@openssh.com).
 *
 * <p>Wire format verified byte-for-byte against OpenSSH 8.9p1
 * ({@code cipher-chachapoly.c} / {@code chacha.c} v20080118) and the
 * {@code PROTOCOL.chacha20poly1305} reference implementation:
 * <ul>
 *   <li>State layout: [0..3]=sigma, [4..11]=key(LE), [12]=counter, [13]=0,
 *       [14]=bswap32(seqnr&gt;&gt;32), [15]=bswap32(seqnr&amp;0xFFFFFFFF) —
 *       {@code POKE_U64} writes the 64-bit {@code seqbuf} BIG-endian and
 *       {@code chacha_ivsetup} reads it back with little-endian
 *       {@code GET_U32}; BE-write + LE-read byte-reverses each 32-bit half
 *       (seqnr=3 lands in state[15] as 0x03000000)</li>
 *   <li>Counters: polyKey=0, header(pktLen)=0, body=1</li>
 *   <li>polyKey = first 32 bytes of ChaCha20(bodyKey, ctr=0, seqnr)</li>
 *   <li>encPktLen = ChaCha20(headerKey, ctr=0, seqnr)[0:4] XOR pktLen(4)</li>
 *   <li>encBody = ChaCha20(bodyKey, ctr=1, seqnr) XOR body</li>
 *   <li>tag = Poly1305(polyKey, [encPktLen(4) || encBody])</li>
 *   <li>Wire: [encPktLen(4)][encBody][tag(16)] — the length field is CIPHERTEXT</li>
 *   <li>Poly1305 = standard 5-limb (26-bit) reference; clamp r0 &amp; 0x3ffffff,
 *       r1 &amp; 0x3ffff03, r2 &amp; 0x3ffc0ff, r3 &amp; 0x3f03fff, r4 &amp; 0xfffff</li>
 * </ul>
 *
 * <p>The SSH construction is pinned by golden vectors against real captured
 * OpenSSH 8.9p1 wire bytes (see {@code ChaCha20Poly1305GoldenTest}) —
 * round-trip tests alone cannot catch a state-layout mistake because both
 * directions share it.
 *
 * <p>The wire frame produced by {@link #encryptPayload(byte[])} is the
 * complete packet frame — no additional prefix is added by the codec.
 *
 * @since 0.2.0
 */
public final class ChaCha20Poly1305 implements SshCipher {

    /** "expand 32-byte k" as 32-bit little-endian words (RFC 8439 §2.3). */
    static final int[] SIGMA = {
        0x61707865, 0x3320646e, 0x79622d32, 0x6b206574
    };

    private byte[] keyBody;    // first 32 bytes (body key, K_2)
    private byte[] keyHeader;  // last 32 bytes (header key, K_1)
    private long sequenceNumber;

    @Override public String name() { return "chacha20-poly1305@openssh.com"; }
    // OpenSSH 8.9 aligns AEAD packet bodies to 8 bytes (PROTOCOL.chacha20poly1305
    // "padding": block size 8; MINA reports getCipherBlockSize()==8 as well).
    @Override public int blockSize() { return 8; }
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
     * Encrypts the payload portion of an SSH packet.
     *
     * <p>The packet_length field equals the length of the payload portion
     * (padLen byte + payload + padding) and is carried in the frame as
     * ciphertext, matching OpenSSH 8.9 {@code chachapoly_crypt} (aadlen=4
     * encrypted with the header key, counter 0).
     *
     * @param payloadWithPadding the payload portion (padLen byte + payload + padding)
     * @return the complete wire frame: [encPktLen(4)][encBody][tag(16)]
     */
    public byte[] encryptPayload(byte[] payloadWithPadding) {
        Objects.requireNonNull(payloadWithPadding, "payload");
        if (keyBody == null || keyHeader == null) {
            throw new IllegalStateException("ChaCha20-Poly1305 not initialized");
        }
        long seq = sequenceNumber; // set by the codec per packet (true transport seq)
        int pktLen = payloadWithPadding.length;

        // polyKey = ChaCha20(bodyKey, counter=0, seqnr)[0:32]
        byte[] polyKey = Arrays.copyOf(chacha20Block(keyBody, 0, seq), 32);

        // encPktLen = ChaCha20(headerKey, counter=0, seqnr)[0:4] XOR pktLen
        // pktLen is a big-endian uint32 (RFC 4253 §6) — it goes on the wire
        // ENCRYPTED, which is what makes the framing a real AEAD framing.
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

        // Complete wire frame: [encPktLen(4)][encBody][tag(16)]
        byte[] out = new byte[4 + encBody.length + 16];
        System.arraycopy(encPktLen, 0, out, 0, 4);
        System.arraycopy(encBody, 0, out, 4, encBody.length);
        System.arraycopy(tag, 0, out, 4 + encBody.length, 16);
        return out;
    }

    /**
     * Decrypts the payload portion of an SSH packet frame.
     *
     * <p>Order of operations follows OpenSSH 8.9 {@code chachapoly_crypt}
     * (verify tag before touching the body): the Poly1305 tag is verified
     * over the wire bytes [encPktLen(4) || encBody]; the length field is then
     * decrypted and must agree with the actual body size; only then is the
     * body decrypted.
     *
     * @param frame [encPktLen(4)][encBody][tag(16)]
     * @return the decrypted payload ([padLen][payload][padding])
     * @throws SecurityException if the Poly1305 tag verification fails or the
     *         decrypted length field does not match the frame
     */
    public byte[] decryptPayload(byte[] frame) {
        Objects.requireNonNull(frame, "frame");
        if (keyBody == null || keyHeader == null) {
            throw new IllegalStateException("ChaCha20-Poly1305 not initialized");
        }
        long seq = sequenceNumber; // set by the codec per packet (true transport seq)
        if (frame.length < 20) {
            throw new SecurityException("ChaCha20-Poly1305: frame too short: " + frame.length);
        }
        int bodyLen = frame.length - 4 - 16;  // frame = [encPktLen(4)][encBody][tag(16)]

        // Verify tag over the wire bytes [encPktLen(4) || encBody]
        byte[] polyKey = Arrays.copyOf(chacha20Block(keyBody, 0, seq), 32);
        byte[] expectedTag = poly1305(polyKey, Arrays.copyOfRange(frame, 0, 4 + bodyLen));
        byte[] receivedTag = Arrays.copyOfRange(frame, 4 + bodyLen, frame.length);
        if (!Arrays.equals(expectedTag, receivedTag)) {
            throw new SecurityException("ChaCha20-Poly1305: tag verification failed");
        }

        // Decrypt the length field (header key, counter 0) and check it against
        // the size of the body we actually received.
        byte[] headerKs = chacha20Block(keyHeader, 0, seq);
        int plen = 0;
        for (int i = 0; i < 4; i++) {
            plen = (plen << 8) | ((headerKs[i] ^ frame[i]) & 0xFF);
        }
        if (plen != bodyLen) {
            throw new SecurityException("ChaCha20-Poly1305: length mismatch, declared="
                + plen + " actual=" + bodyLen);
        }

        return xorBlock(Arrays.copyOfRange(frame, 4, 4 + bodyLen),
            chacha20Keystream(keyBody, 1, seq, bodyLen));
    }

    /**
     * Recovers the plaintext packet_length of an encrypted length field without
     * consuming any cipher state. Used by the transport for wire framing of
     * chacha20-poly1305 packets (OpenSSH 8.9 {@code chachapoly_get_length}).
     *
     * @param encLen4 the 4 wire bytes of the encrypted length field
     * @param seq the packet sequence number of this packet
     * @return the plaintext packet_length (length of the body after the
     *         length field: padLen + payload + padding)
     */
    public int decryptHeaderLength(byte[] encLen4, long seq) {
        Objects.requireNonNull(encLen4, "encLen4");
        if (keyHeader == null) {
            throw new IllegalStateException("ChaCha20-Poly1305 not initialized");
        }
        if (encLen4.length < 4) {
            throw new IllegalArgumentException("Need 4 bytes, got " + encLen4.length);
        }
        byte[] headerKs = chacha20Block(keyHeader, 0, seq);
        int plen = 0;
        for (int i = 0; i < 4; i++) {
            plen = (plen << 8) | ((headerKs[i] ^ encLen4[i]) & 0xFF);
        }
        return plen;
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
     *   <li>[14] = bswap32 of the high 32 bits of seqnr (0 for SSH's 32-bit
     *       sequence numbers)</li>
     *   <li>[15] = bswap32 of the low 32 bits of seqnr</li>
     * </ul>
     *
     * <p>{@code chachapoly_crypt} builds the IV with {@code POKE_U64(seqbuf,
     * seqnr)} — a <b>big-endian</b> 64-bit write — and {@code chacha_ivsetup}
     * reads it back with two little-endian {@code GET_U32}:
     * {@code x[14] = GET_U32(iv, 0)}, {@code x[15] = GET_U32(iv, 4)}. A
     * big-endian write followed by little-endian reads byte-reverses each
     * 32-bit half, so seqnr=3 lands in word 15 as 0x03000000.
     */
    byte[] chacha20Block(byte[] key, int counter, long seqnr) {
        int[] state = new int[16];
        System.arraycopy(SIGMA, 0, state, 0, 4);
        for (int i = 0; i < 8; i++) {
            state[4 + i] = ByteBuffer.wrap(key, i * 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
        }
        state[12] = counter;
        state[13] = 0;
        // POKE_U64(seqbuf, seqnr) writes the 64-bit sequence number BIG-endian,
        // chacha_ivsetup reads it back as two little-endian GET_U32 words.
        // BE-write + LE-read = each 32-bit half arrives BYTE-REVERSED:
        //   x[14] = bswap32(seqnr >> 32)
        //   x[15] = bswap32(seqnr & 0xFFFFFFFF)
        // e.g. seqnr=3 -> x[15] = 0x03000000 (verified against captured
        // OpenSSH 8.9p1 wire bytes; see ChaCha20Poly1305GoldenTest).
        state[14] = Integer.reverseBytes((int) (seqnr >>> 32));
        state[15] = Integer.reverseBytes((int) seqnr);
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

}
