package ssg.legoflow.ssh.transport;

import ssg.legoflow.ssh.cipher.SshCipher;
import ssg.legoflow.ssh.cipher.BaseCtr;
import ssg.legoflow.ssh.cipher.Aes128Gcm;
import ssg.legoflow.ssh.cipher.Aes256Gcm;
import ssg.legoflow.ssh.cipher.CipherFactory;
import ssg.legoflow.ssh.mac.SshMac;
import ssg.legoflow.ssh.compression.SshCompression;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * SSH binary packet encoding and decoding per RFC 4253 section 6.
 *
 * <p>Handles packet format (pktLen, padLen, padding) and delegates
 * encryption/decryption to cipher implementations. The codec constructs
 * the full packet structure before passing it to ciphers.
 *
 * <p>Cipher modes (dispatched via {@code SshCipher.isPayloadOnly()}):
 * <ul>
 *   <li>AES-CTR: cipher receives full packet, returns encrypted packet (same length)</li>
 *   <li>AES-GCM: cipher receives the body with the 4-byte length field as AAD,
 *       returns [ciphertext][16-byte tag]. The length field travels in CLEAR
 *       (OpenSSH 8.9 {@code cipher_get_length} reads it unencrypted):
 *       wire = [pktLen][ct][tag]</li>
 *   <li>ChaCha20-Poly1305: cipher receives the body and produces the complete
 *       wire frame with the length field ENCRYPTED (OpenSSH 8.9
 *       {@code chachapoly_crypt}): wire = [encPktLen][encBody][tag]</li>
 * </ul>
 *
 * @since 0.1.0
 */
public final class SshTransportCodec {

    private static final Logger LOG = LoggerFactory.getLogger(SshTransportCodec.class);

    public static final int MAX_PACKET_SIZE = 35000;
    public static final int MIN_PADDING = 4;
    public static final int MAX_PADDING = 255;

    private final SecureRandom random;
    private SshCipher encodeCipher;
    private SshCipher decodeCipher;
    private SshMac encodeMac;
    private SshMac decodeMac;
    private SshCompression compression;
    private long inputSequenceNumber;
    private long blocksProcessed;
    private long outputSequenceNumber;
    private byte[] sessionKeyMaterial;
    private byte[] exchangeHash;
    private byte[] decodeKey;
    private byte[] decodeIV;
    private byte[] encodeKey;
    private byte[] encodeIv;
    private int wirePktLen = 0;  // pktLen from wire prefix (for no-cipher path)

    public SshTransportCodec() {
        this.random = new SecureRandom();
    }

    public void setCipher(SshCipher cipher) {
        this.encodeCipher = cipher;
        this.decodeCipher = cipher;
    }

    public void setEncodeCipher(SshCipher cipher) {
        this.encodeCipher = cipher;
    }

    public void setDecodeCipher(SshCipher cipher) {
        this.decodeCipher = cipher;
    }

    public void setEncodeMac(SshMac mac) { this.encodeMac = mac; }
    public void setDecodeMac(SshMac mac) { this.decodeMac = mac; }
    public void setCompression(SshCompression compression) { this.compression = compression; }

    public long outputSequenceNumber() { return outputSequenceNumber; }
    public long inputSequenceNumber() { return inputSequenceNumber; }
    public long blocksProcessed() { return blocksProcessed; }
    public byte[] getSessionKeyMaterial() { return sessionKeyMaterial; }
    public byte[] getExchangeHash() { return exchangeHash; }
    public SshCipher getEncodeCipher() { return encodeCipher; }
    public SshCipher getDecodeCipher() { return decodeCipher; }
    public SshMac getDecodeMac() { return decodeMac; }

    /** Derives key material per OpenSSH key derivation (kex.c derive_key, 8.7-8.9+).
     * OpenSSH uses: K1 = HASH(K || H || id || session_id), then chained:
     * Kn = HASH(K || H || K1 || ... || Kn-1).
     * Uses the KEX hash algorithm (e.g., SHA-256 for ecdh-sha2-nistp256).
     *
     * <p>[FREEZE-F4 FROZEN] K is fed to the hash as the OpenSSH shared-secret
     * bignum2 buffer: {@code [4-byte length][big-endian K, 0x00 pad if MSB set]}
     * (OpenSSH builds it via {@code sshbuf_put_bignum2} in kexecdh.c/kexdh.c and
     * passes the same buffer to both {@code kex_gen_hash} and {@code derive_key}
     * via {@code ssh_digest_update_buffer}). This is the RFC 4253 §7 "mpint K"
     * form — verified against OpenSSH 8.9p1 (doc/plans/claude-fixes/WIP.md).
     * Do NOT change to raw bytes or the RFC 4253 K||H||id||K||count form.
     */
    public static byte[] deriveKey(byte[] km, byte[] h, char c, int length, byte[] sessionId, String hashAlg) {
        try {
            MessageDigest md = MessageDigest.getInstance(hashAlg != null ? hashAlg : "SHA-1");
            int mdsz = md.getDigestLength();
            int total = (length + mdsz - 1) / mdsz; // number of hashes needed

            // OpenSSH shared_secret buffer = bignum2: [u32 len][big-endian, 0x00 if MSB set]
            byte[] kmEncoded = toMpint(km);

            // K1 = HASH(K || H || x || session_id), written directly into `chain`
            // so the chained blocks below build on it. OpenSSH 8.9 kex.c
            // derive_key: Kn = HASH(K || H || K1 || K2 || ... || Kn-1).
            byte[] chain = new byte[total * mdsz];
            md.reset();
            md.update(kmEncoded);  // K - bignum2 encoded (same buffer OpenSSH uses in H)
            md.update(h);   // H - exchange hash
            md.update((byte) c);  // letter
            md.update(sessionId != null ? sessionId : new byte[0]);  // session_id
            md.digest(chain, 0, mdsz);

            // Chained expansion: Kn = HASH(K || H || K1 || K2 || ... || Kn-1)
            for (int i = 1; i < total; i++) {
                md.reset();
                md.update(kmEncoded);  // K - bignum2 encoded
                md.update(h);
                md.update(chain, 0, i * mdsz);  // K1..Kn-1
                md.digest(chain, i * mdsz, mdsz);
            }

            byte[] key = new byte[length];
            System.arraycopy(chain, 0, key, 0, length);
            return key;
        } catch (Exception e) {
            throw new RuntimeException("Key derivation failed", e);
        }
    }

    /** Encodes a big-endian byte array as SSH mpint (RFC 4253 §3.4).
     * Format: [4-byte length][big-endian bytes with leading zero if MSB set]
     */
    public static byte[] toMpint(byte[] data) {
        // Skip leading zero bytes
        int start = 0;
        while (start < data.length && data[start] == 0) {
            start++;
        }
        int len = data.length - start;
        // If MSB is set, prepend a zero byte
        boolean prepend = len > 0 && (data[start] & 0x80) != 0;
        byte[] result = new byte[4 + len + (prepend ? 1 : 0)];
        java.nio.ByteBuffer.wrap(result).putInt(len + (prepend ? 1 : 0));
        if (prepend) {
            result[4] = 0;
        }
        if (len > 0) {
            System.arraycopy(data, start, result, 4 + (prepend ? 1 : 0), len);
        }
        return result;
    }

    public void setSessionKeyMaterial(byte[] km, byte[] h) {
        this.sessionKeyMaterial = km;
        this.exchangeHash = h;
    }

    public void setDecodeKeyAndIV(byte[] key, byte[] iv) {
        this.decodeKey = key;
        this.decodeIV = iv;
        // Reset invocation counter for AEAD ciphers when keys are applied
        if (decodeCipher != null && decodeCipher.isAead()) {
            if (decodeCipher instanceof Aes128Gcm) {
                ((Aes128Gcm) decodeCipher).resetInvocationCounter();
            } else if (decodeCipher instanceof Aes256Gcm) {
                ((Aes256Gcm) decodeCipher).resetInvocationCounter();
            }
        }
        // Don't re-initialize the cipher here - it was already initialized in SshTransport.applyNewKeys
        // The cipher instance was created and initialized there, we just need to store the key/IV for reference
    }

    public void setEncodeKeyAndIV(byte[] key, byte[] iv) {
        this.encodeKey = key;
        this.encodeIv = iv;
        // Reset invocation counter for AEAD ciphers when keys are applied
        if (encodeCipher != null && encodeCipher.isAead()) {
            if (encodeCipher instanceof Aes128Gcm) {
                ((Aes128Gcm) encodeCipher).resetInvocationCounter();
            } else if (encodeCipher instanceof Aes256Gcm) {
                ((Aes256Gcm) encodeCipher).resetInvocationCounter();
            }
        }
        // Don't re-initialize the cipher here - it was already initialized in SshTransport.applyNewKeys
    }

    public String getDecodeCipherName() {
        return decodeCipher != null ? decodeCipher.name() : null;
    }

    public byte[] getDecodeKey() { return decodeKey; }
    public byte[] getDecodeIV() { return decodeIV; }

    /** Returns block size for cipher (16 default for AEAD, 8 for ChaCha20). */
    public int blockSize() {
        if (encodeCipher != null) return encodeCipher.blockSize();
        return 16;
    }

    /**
     * Returns the on-wire MAC length for the negotiated MAC.
     *
     * <p>Both legacy (RFC 4253 §6.4: MAC over the cleartext packet, appended in
     * clear after the ciphertext) and encrypt-then-MAC (MAC over
     * seq ‖ len ‖ ciphertext, appended in clear) transmit the MAC outside the
     * ciphertext, so it is part of the wire length in either mode. AEAD ciphers
     * carry their own authentication tag, so the MAC length is zero there.
     */
    public int macLength() {
        if (decodeMac == null) {
            return 0;
        }
        if (decodeCipher != null && decodeCipher.isAead()) {
            return 0;
        }
        return decodeMac.macLength();
    }

    /** Returns AEAD tag length. */
    public int aeadTagLength() {
        if (decodeCipher != null && decodeCipher.isAead()) {
            return decodeCipher.authTagLength();
        }
        return 0;
    }

    /**
     * Recovers the packet_length of a legacy-layout wire packet, where the
     * length field is inside the ciphertext, by decrypting the first cipher
     * block with a throwaway cipher instance.
     *
     * <p>Matches the OpenSSH 8.9 receive path (packet.c ssh_packet_read_poll2):
     * the first block is decrypted and the length read from it before the rest
     * of the packet can be sized. The stream state of the active decode cipher
     * is NOT affected — pass the full wire packet to {@link #decode(byte[])}
     * afterwards to perform the real decryption.
     *
     * @param firstBlock the first blockSize() wire bytes of a legacy packet
     * @return the packet_length field value (length of the packet after the
     *         length field: padLen + payload + padding, excluding the MAC)
     */
    public int headerPacketLength(byte[] firstBlock) {
        Objects.requireNonNull(decodeCipher, "No decode cipher set");
        SshCipher probe = CipherFactory.create(decodeCipher.name());
        // The probe must start at the live cipher's CURRENT counter
        // position, not the base IV: from the second legacy packet on the
        // server has already consumed blocks, and a base-IV probe would
        // decrypt with the wrong keystream.
        if (decodeCipher instanceof BaseCtr) {
            probe.init(decodeKey, ((BaseCtr) decodeCipher).currentIv(), false);
        } else {
            probe.init(decodeKey, decodeIV, false);
        }
        byte[] plain = probe.decrypt(firstBlock);
        return ByteBuffer.wrap(plain, 0, 4).getInt();
    }

    /**
     * Encodes a payload into SSH wire format.
     *
     * <p>Codec responsibilities:
     * <ul>
     *   <li>Compression</li>
     *   <li>Packet formatting ([pktLen][padLen][payload][padding])</li>
     *   <li>Padding alignment to block boundary</li>
     *   <li>Cipher dispatch (full-packet or payload-only mode)</li>
     *   <li>MAC computation (non-AEAD or ETM)</li>
     *   <li>AEAD wire format: plaintext pktLen prefix for all AEAD ciphers</li>
     * </ul>
     */
    public byte[] encode(byte[] payload) {
        return encode(payload, 0);
    }

    /**
     * Encode payload with optional fixed packet size (for RFC 8701 strict KEX).
     * When fixedPacketSize > 0, uses that as the packet length instead of calculating normally.
     */
    public byte[] encode(byte[] payload, int fixedPacketSize) {
        Objects.requireNonNull(payload);

        // 1. Compress
        byte[] cp = payload;
        if (compression != null) cp = compression.compress(payload);

        // Wire mode: legacy (length encrypted, MAC over cleartext), ETM
        // (length in clear, MAC over len‖ciphertext), AEAD, or no cipher.
        boolean etmEncode = encodeCipher != null && !encodeCipher.isAead()
                && encodeMac != null && encodeMac.isEncryptThenMac();

        // 2. Calculate padding
        int padLen;
        int packetLen;
        if (fixedPacketSize > 0) {
            // Strict KEX: fixed packet size
            packetLen = fixedPacketSize;
            padLen = 0;
            // Pad payload to fit
            if (cp.length > packetLen - 1) {
                throw new IllegalArgumentException("Payload too large for strict KEX packet");
            }
        } else {
            // Padding alignment — [FREEZE-F5] proven against OpenSSH 8.9p1 packet.c
            // (read_poll2, "padding error: need N block B mod M" check):
            //   non-AEAD: (4 + packet_length) % max(8, bs) == 0   (RFC 4253 section 6)
            //   AEAD (GCM): packet_length % max(8, bs) == 0       (need = packlen)
            // OpenSSH rejects AEAD packets whose length is not a multiple of the
            // cipher block size (16 for aes128/256-gcm) with
            // SSH2_MSG_DISCONNECT "Packet corrupt". Verified empirically: OpenSSH
            // 10.3 C2S GCM packets were all multiples of 16 (32/48/128).
            int bs = encodeCipher != null ? encodeCipher.blockSize() : 8;
            if (bs < 8) bs = 8;
            // OpenSSH 8.9 packet.c (ssh_packet_write_poll2): the padding alignment
            // depends on whether the length field is encrypted.
            //   legacy (length encrypted):  (4 + packet_length) % bs == 0  (RFC 4253 §6)
            //   AEAD / ETM (length in clear): packet_length % bs == 0
            // OpenSSH applies `len -= aadlen` before the modulus, where aadlen=4
            // for ETM and AEAD and 0 otherwise.
            boolean lenInClear = (encodeCipher != null
                    && (encodeCipher.isAead() || etmEncode));
            int headerOffset = lenInClear ? 1 : 5;
            padLen = bs - ((headerOffset + cp.length) % bs);
            if (padLen < 4) padLen += bs;
            packetLen = 1 + cp.length + padLen;
        }
        if (packetLen > MAX_PACKET_SIZE) {
            throw new IllegalArgumentException("Packet too large: " + packetLen);
        }

        // 3. Build full packet: [pktLen][padLen][payload][padding]
        ByteBuffer buf = ByteBuffer.allocate(4 + packetLen);
        buf.putInt(packetLen);
        buf.put((byte) padLen);
        buf.put(cp);
        byte[] padding = new byte[padLen];
        random.nextBytes(padding);
        buf.put(padding);

        byte[] packetBytes = buf.array();
        byte[] encPktLenBytes = ByteBuffer.allocate(4).putInt(packetLen).array();

        // 4. Compute non-AEAD MAC (before encryption, over plaintext packet)
        byte[] macBytes = new byte[0];
        if (encodeMac != null && !encodeMac.isEncryptThenMac()) {
            macBytes = encodeMac.compute(outputSequenceNumber, packetBytes);
        }

        // 5. Encrypt — cipher dispatch
        byte[] encrypted;
        if (encodeCipher != null) {
            if (encodeCipher.isAead()) {
                encodeCipher.setSequenceNumber(outputSequenceNumber);
            }

            if (encodeCipher.isAead() && encodeCipher.isPayloadOnly()) {
                // ChaCha20-Poly1305: the cipher produces the complete wire frame
                // [encPktLen(4)][encBody][tag(16)] — the length field is
                // ciphertext (OpenSSH 8.9 chachapoly_crypt, aadlen=4).
                byte[] payloadOnly = Arrays.copyOfRange(packetBytes, 4, packetBytes.length);
                encrypted = encodeCipher.encryptPayload(payloadOnly);
            } else if (encodeCipher.isAead()) {
                // AES-GCM: the length field travels in CLEAR as AAD
                // (OpenSSH 8.9 cipher_get_length reads it unencrypted).
                encodeCipher.setAad(encPktLenBytes);
                byte[] payloadOnly = Arrays.copyOfRange(packetBytes, 4, packetBytes.length);
                encrypted = encodeCipher.encryptWithAad(payloadOnly, encPktLenBytes);
            } else {
                // AES-CTR: legacy mode encrypts the full packet (the length field
                // is inside the ciphertext, RFC 4253 §6); ETM mode encrypts the
                // body only (the length field goes on the wire in clear, OpenSSH
                // aadlen convention).
                byte[] toEncrypt = etmEncode
                        ? Arrays.copyOfRange(packetBytes, 4, packetBytes.length)
                        : packetBytes;
                encrypted = encodeCipher.encrypt(toEncrypt);
            }
        } else {
            // No cipher (KEX phase) — plaintext packet on the wire
            outputSequenceNumber++;
            return packetBytes;
        }

        // 6. Compute ETM MAC over the wire representation: seq ‖ len ‖ ciphertext.
        // OpenSSH 8.9 packet.c: "EtM: compute mac over aadlen + cipher text" —
        // the plaintext length field is AAD, followed by the ciphertext (body).
        // AEAD ciphers authenticate internally, so no ETM MAC is emitted there.
        if (etmEncode) {
            byte[] macInput = new byte[4 + encrypted.length];
            System.arraycopy(encPktLenBytes, 0, macInput, 0, 4);
            System.arraycopy(encrypted, 0, macInput, 4, encrypted.length);
            macBytes = encodeMac.compute(outputSequenceNumber, macInput);
        }

        outputSequenceNumber++;

        // 7. Build wire format — matching OpenSSH 8.9 byte-for-byte:
        //   chacha20-poly1305: wire = [encPktLen][encBody][tag]
        //       (the cipher frame already carries the encrypted length field)
        //   AES-GCM / ETM:     wire = [pktLen:4 clear][ciphertext(+tag)][mac]
        //   legacy:            wire = [ciphertext: 4+packetLen][mac]
        //       (length inside ciphertext)
        int macLen = macBytes.length;
        boolean chachaFrame = encodeCipher.isAead() && encodeCipher.isPayloadOnly();
        byte[] result;
        if (chachaFrame) {
            result = new byte[encrypted.length + macLen];
            System.arraycopy(encrypted, 0, result, 0, encrypted.length);
            if (macLen > 0) {
                System.arraycopy(macBytes, 0, result, encrypted.length, macLen);
            }
        } else if (encodeCipher.isAead() || etmEncode) {
            // Length field in clear: prepend plaintext pktLen
            result = new byte[4 + encrypted.length + macLen];
            System.arraycopy(encPktLenBytes, 0, result, 0, 4);
            System.arraycopy(encrypted, 0, result, 4, encrypted.length);
            if (macLen > 0) {
                System.arraycopy(macBytes, 0, result, 4 + encrypted.length, macLen);
            }
        } else {
            // Legacy: ciphertext already includes the length field; MAC appended in clear
            result = new byte[encrypted.length + macLen];
            System.arraycopy(encrypted, 0, result, 0, encrypted.length);
            if (macLen > 0) {
                System.arraycopy(macBytes, 0, result, encrypted.length, macLen);
            }
        }
        return result;
    }

    /**
     * Decodes SSH wire format back to payload.
     *
     * <p>Codec responsibilities:
     * <ul>
     *   <li>MAC/Tag verification</li>
     *   <li>Cipher dispatch (full-packet or payload-only mode)</li>
     *   <li>Packet format parsing ([pktLen][padLen][payload][padding])</li>
     *   <li>Padding removal</li>
     *   <li>Decompression</li>
     * </ul>
     */
    public byte[] decode(byte[] data) {
        Objects.requireNonNull(data);

        // Wire modes (matching OpenSSH 8.9p1 byte-for-byte):
        //   chacha20-poly1305: [encPktLen:4 CIPHERTEXT][encBody][tag]
        //   AES-GCM / ETM:     [pktLen:4 clear][ciphertext: packetLen][mac]
        //   legacy:            [ciphertext: 4+packetLen][mac]   (length INSIDE the ciphertext)
        //   no-cipher (KEX):   [pktLen:4][padLen][payload][padding] plaintext
        boolean isAead = decodeCipher != null && decodeCipher.isAead();
        boolean isEtm = !isAead && decodeMac != null && decodeMac.isEncryptThenMac();
        int macLen = decodeMac != null && !isAead ? decodeMac.macLength() : 0;

        int pktLen;
        byte[] encrypted;
        byte[] authData; // trailing MAC (legacy/ETM); empty for AEAD/no-cipher
        if (isAead && decodeCipher.isPayloadOnly()) {
            // ChaCha20-Poly1305: the wire frame IS the data — [encPktLen(4)][encBody][tag(16)].
            // The length field is ciphertext; it is recovered by the cipher during
            // decryption (checked against the body size), not read in clear.
            encrypted = data;
            int tagLen = decodeCipher.authTagLength();
            pktLen = data.length - 4 - tagLen;
            wirePktLen = pktLen;
            authData = new byte[0];
        } else if (isAead) {
            // AES-GCM: [unenc_pktLen:4][encBody][tag] — the length field travels in
            // clear as AAD (OpenSSH 8.9 cipher_get_length reads it unencrypted).
            int wirePktLen = ByteBuffer.wrap(data, 0, 4).getInt();
            this.wirePktLen = wirePktLen;  // stored in field for no-cipher path
            // Strip the plaintext pktLen prefix: encrypted = data[4:]
            encrypted = Arrays.copyOfRange(data, 4, data.length);
            // pktLen is the plaintext packet length (padLen + payload + padding).
            // AEAD cipher outputs (pktLen) ciphertext + tagLen.
            // So encrypted.length = pktLen + tagLen, meaning pktLen = encrypted.length - tagLen.
            int tagLen = decodeCipher.authTagLength();
            pktLen = encrypted.length - tagLen;
            if (pktLen != wirePktLen) {
                LOG.warn("[CODEC-DEC-AEAD-LEN-MISMATCH] wirePktLen=" + wirePktLen + " computedPktLen=" + pktLen + " encryptedLen=" + encrypted.length + " tagLen=" + tagLen);
            }
            authData = new byte[0];
        } else if (isEtm) {
            // ETM: length in clear, then the ciphertext (packetLen bytes), then the MAC.
            pktLen = ByteBuffer.wrap(data, 0, 4).getInt();
            wirePktLen = pktLen;
            if (pktLen < 4 || (long) 4 + pktLen + macLen > data.length) {
                throw new IllegalArgumentException(
                    "Invalid ETM packet size: wire=" + data.length + " declared=" + pktLen + " macLen=" + macLen);
            }
            encrypted = Arrays.copyOfRange(data, 4, 4 + pktLen);
            authData = Arrays.copyOfRange(data, 4 + pktLen, 4 + pktLen + macLen);
        } else if (decodeCipher != null) {
            // Legacy: [ciphertext: 4+packetLen][mac] — the length field is encrypted
            // inside the first block; recovered during decryption below.
            encrypted = Arrays.copyOfRange(data, 0, data.length - macLen);
            authData = macLen > 0 ? Arrays.copyOfRange(data, data.length - macLen, data.length) : new byte[0];
            pktLen = -1;
        } else {
            // No cipher: [pktLen:4][padLen][payload][padding] plaintext
            pktLen = ByteBuffer.wrap(data, 0, 4).getInt();
            wirePktLen = pktLen;
            encrypted = Arrays.copyOfRange(data, 4, data.length);
            authData = new byte[0];
        }

        // 2. Decrypt — cipher dispatch
        byte[] packetBytes;
        if (decodeCipher != null) {
            if (decodeCipher.isAead() && decodeCipher.isPayloadOnly()) {
                // ChaCha20-Poly1305: the cipher consumes the complete wire frame
                // [encPktLen(4)][encBody][tag(16)] and returns [padLen][payload][padding].
                // It verifies the Poly1305 tag and checks the decrypted length
                // field against the body size.
                decodeCipher.setSequenceNumber(inputSequenceNumber);
                packetBytes = decodeCipher.decryptPayload(encrypted);
                // packetBytes = [padLen:1][payload][padding] — NO pktLen prefix
            } else if (decodeCipher.isAead()) {
                // AES-GCM: payload mode (per OpenSSH convention)
                // Wire: [unenc_pktLen:4][encBody][tag]
                // Decrypted = [padLen:1][payload][padding] (no pktLen prefix)
                // pktLen was already computed in the AEAD branch — use it for AAD.
                decodeCipher.setSequenceNumber(inputSequenceNumber);
                // Use wirePktLen (plaintext packet length from wire prefix) for AAD, NOT computedPktLen
                byte[] pktLenBytes = ByteBuffer.allocate(4).putInt(wirePktLen).array();
                decodeCipher.setAad(pktLenBytes);
                byte[] decrypted = decodeCipher.decryptWithAad(encrypted, pktLenBytes);
                // Reconstruct: [pktLen:4][padLen:1][payload][padding]
                packetBytes = new byte[4 + decrypted.length];
                System.arraycopy(pktLenBytes, 0, packetBytes, 0, 4);
                System.arraycopy(decrypted, 0, packetBytes, 4, decrypted.length);
            } else if (isEtm) {
                // ETM: the ciphertext is the body only ([padLen][payload][padding]);
                // the length field travels in clear. Reconstruct the full packet.
                byte[] body = decodeCipher.decrypt(encrypted);
                packetBytes = new byte[4 + body.length];
                System.arraycopy(data, 0, packetBytes, 0, 4); // clear length field
                System.arraycopy(body, 0, packetBytes, 4, body.length);
            } else {
                // Legacy AES-CTR: ciphertext = [pktLen:4][padLen][payload][padding].
                // Decrypt in one stream: first block (to recover the declared
                // length) then the remainder — both halves are block-aligned, so
                // the CTR counter stays in sync across the split.
                int bs = Math.max(8, decodeCipher.blockSize());
                byte[] firstBlock = decodeCipher.decrypt(Arrays.copyOfRange(encrypted, 0, bs));
                pktLen = ByteBuffer.wrap(firstBlock, 0, 4).getInt();
                wirePktLen = pktLen;
                if (pktLen < 4 || encrypted.length != 4 + pktLen || (4 + pktLen) % bs != 0) {
                    throw new IllegalArgumentException(
                        "Packet size mismatch: wire=" + encrypted.length + " declared=" + (4 + pktLen));
                }
                byte[] rest = decodeCipher.decrypt(Arrays.copyOfRange(encrypted, bs, encrypted.length));
                packetBytes = new byte[encrypted.length];
                System.arraycopy(firstBlock, 0, packetBytes, 0, bs);
                System.arraycopy(rest, 0, packetBytes, bs, rest.length);
                // packetBytes = [pktLen:4][padLen:1][payload][padding]
            }
        } else {
            // No cipher — encrypted is the plaintext packet body (no len prefix)
            packetBytes = encrypted;
        }

        // 3. Verify MAC (AEAD ciphers authenticate internally via the tag)
        if (decodeMac != null && !isAead) {
            byte[] expectedMac;
            if (isEtm) {
                // ETM: MAC over seq ‖ len ‖ ciphertext
                byte[] macInput = new byte[4 + encrypted.length];
                System.arraycopy(data, 0, macInput, 0, 4);
                System.arraycopy(encrypted, 0, macInput, 4, encrypted.length);
                expectedMac = decodeMac.compute(inputSequenceNumber, macInput);
            } else {
                // Legacy: MAC over seq ‖ cleartext packet (RFC 4253 §6.4:
                // "computed before encryption from ... unencrypted_packet")
                expectedMac = decodeMac.compute(inputSequenceNumber, packetBytes);
            }
            boolean macOk = constantTimeEquals(expectedMac, authData);
            if (!macOk) {
                throw new IllegalArgumentException("MAC verification failed");
            }
        }

        // 4. Track blocks for CTR counter sync
        int bs = decodeCipher != null ? decodeCipher.blockSize() : 16;
        if (bs < 8) bs = 8;
        blocksProcessed += (encrypted.length / bs);

        inputSequenceNumber++;

        // 5. Parse packet format
        // ChaCha20: [padLen:1][payload][padding] — no pktLen prefix
        // AES-GCM/AES-CTR/no-cipher: [pktLen:4][padLen:1][payload][padding]
        ByteBuffer buf = ByteBuffer.wrap(packetBytes);
        if (decodeCipher != null && decodeCipher.isPayloadOnly()) {
            // ChaCha20: parse payload-only format
            int paddingLength = buf.get() & 0xFF;
            int payloadLength = packetBytes.length - 1 - paddingLength;
            if (payloadLength < 0 || payloadLength > MAX_PACKET_SIZE) {
                throw new IllegalArgumentException("Invalid payload length: " + payloadLength);
            }
            byte[] payload = new byte[payloadLength];
            buf.get(payload);
            if (compression != null) payload = compression.decompress(payload);
            return payload;
        } else {
            // Standard: parse packet format
            // AES-CTR (cipher present): packetBytes includes pktLen prefix
            // No-cipher: packetBytes starts with padLen, wirePktLen from prefix
            int packetLength;
            int paddingLength;
            if (decodeCipher != null) {
                // AES-CTR: pktLen inside decrypted packet data
                packetLength = buf.getInt();
                paddingLength = buf.get() & 0xFF;
            } else {
                // No-cipher: use wire pktLen (prefix), read padLen next
                packetLength = wirePktLen;
                paddingLength = buf.get() & 0xFF;
            }
            int payloadLength = packetLength - paddingLength - 1;
            if (payloadLength < 0 || payloadLength > MAX_PACKET_SIZE) {
                throw new IllegalArgumentException("Invalid payload length: " + payloadLength);
            }
            byte[] payload = new byte[payloadLength];
            buf.get(payload);
            if (compression != null) payload = compression.decompress(payload);
            return payload;
        }
    }

    public static String readString(ByteBuffer buf) {
        int length = buf.getInt();
        if (length < 0 || length > MAX_PACKET_SIZE) {
            throw new IllegalArgumentException("Invalid string length: " + length);
        }
        byte[] data = new byte[length];
        buf.get(data);
        return new String(data, StandardCharsets.UTF_8);
    }

    public static void writeString(ByteBuffer buf, String value) {
        byte[] data = value.getBytes(StandardCharsets.UTF_8);
        buf.putInt(data.length);
        buf.put(data);
    }

    public static byte[] readBinary(ByteBuffer buf) {
        int length = buf.getInt();
        if (length < 0 || length > MAX_PACKET_SIZE) {
            throw new IllegalArgumentException("Invalid binary data length: " + length);
        }
        byte[] data = new byte[length];
        buf.get(data);
        return data;
    }

    public static void writeBinary(ByteBuffer buf, byte[] data) {
        buf.putInt(data.length);
        buf.put(data);
    }

    public static List<String> readNameList(ByteBuffer buf) {
        String nl = readString(buf);
        if (nl.isEmpty()) return List.of();
        return List.of(nl.split(","));
    }

    public static void writeNameList(ByteBuffer buf, List<String> names) {
        writeString(buf, String.join(",", names));
    }

    public static boolean readBoolean(ByteBuffer buf) {
        return buf.get() != 0;
    }

    public static void writeBoolean(ByteBuffer buf, boolean value) {
        buf.put(value ? (byte) 1 : (byte) 0);
    }

    public static long readUint32(ByteBuffer buf) {
        return buf.getInt() & 0xFFFFFFFFL;
    }

    public static void writeUint32(ByteBuffer buf, long value) {
        buf.putInt((int) (value & 0xFFFFFFFFL));
    }

    private static boolean constantTimeEquals(byte[] a, byte[] b) {
        if (a.length != b.length) return false;
        int r = 0;
        for (int i = 0; i < a.length; i++) r |= a[i] ^ b[i];
        return r == 0;
    }

    public void resetSequenceNumbers() {
        this.inputSequenceNumber = 0;
        this.outputSequenceNumber = 0;
        this.blocksProcessed = 0;
    }

    public void setOutputSequenceNumber(long seq) {
        this.outputSequenceNumber = seq;
    }

    public void setInputSequenceNumber(long seq) {
        this.inputSequenceNumber = seq;
    }

}
