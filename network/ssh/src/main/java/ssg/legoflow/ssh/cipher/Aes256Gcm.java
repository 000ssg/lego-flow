package ssg.legoflow.ssh.cipher;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.util.Arrays;

/**
 * AES-256 in GCM mode for SSH (aes256-gcm@openssh.com).
 *
 * <p>AEAD cipher using standard JCA AES/GCM. Per OpenSSH wire format:
 * <ul>
 *   <li>Encrypt: full packet encrypted with pktLen as AAD, returns [ct][tag]</li>
 *   <li>Decrypt: uses pktLen (from wire format) as AAD, returns [plaintext]</li>
 * </ul>
 *
 * <p><b>Nonce construction (OpenSSH convention):</b>
 * <pre>
 * nonce = "GCM " || seq(4 bytes BE) || iv[0..3]
 * </pre>
 * where "GCM " is the 4-byte prefix, seq is the packet sequence number,
 * and iv[0..3] is the first 4 bytes of the initial IV.
 *
 * @since 0.1.0
 */
public final class Aes256Gcm implements SshCipher {

    private static final int TAG_LENGTH_BITS = 128;
    private static final int TAG_LENGTH_BYTES = 16;
    private static final int NONCE_LEN = 12;  // RFC 5647: 12-octet nonce
    private static final byte[] GCM_PREFIX = {'G', 'C', 'M', ' '};

    private static final Logger LOG = LoggerFactory.getLogger(Aes256Gcm.class);
    private SecretKeySpec keySpec;
    private byte[] baseNonce;
    private long storedSeq = -1;  // -1 means need to set via setSequenceNumber
    private byte[] aad = new byte[4];

    private static String bytesToHex(byte[] data) {
        StringBuilder sb = new StringBuilder();
        for (byte b : data) sb.append(String.format("%02x ", b));
        return sb.toString().trim();
    }

    @Override public String name() { return "aes256-gcm@openssh.com"; }
    @Override public int blockSize() { return 16; }
    @Override public int keySize() { return 32; }
    @Override public int ivSize() { return 12; }  // OpenSSH derives 12-byte IVs for AES-GCM
    @Override public boolean isAead() { return true; }
    @Override public int authTagLength() { return TAG_LENGTH_BYTES; }
    @Override public int nonceLen() { return NONCE_LEN; }

    @Override
    public void init(byte[] key, byte[] iv, boolean encrypt) {
        LOG.debug("[AES256GCM-INIT] name=" + this.name() + " keyLen=" + key.length + " ivLen=" + iv.length + " encrypt=" + encrypt);
        this.keySpec = new SecretKeySpec(key, 0, keySize(), "AES");
        // OpenSSH's EVP_CTRL_GCM_SET_IV_FIXED with arg=-1:
        // 1. Does NOT copy anything to ptr
        // 2. Increments the last 8 bytes of the internal IV
        // So internal IV becomes [iv[:4], iv[4:12] + 1]
        //
        // However, per RFC 5647 and the Terrapin paper:
        // "GCM uses an invocation counter, initialized to IVKDF, and incremented after each message"
        // This means the first packet uses the IV as-is, then increments.
        this.baseNonce = new byte[NONCE_LEN];
        // OpenSSH's EVP_CTRL_GCM_SET_IV_FIXED increments the internal counter
        // by 1, so baseNonce is [iv[:4], iv[4:12] + 1]
        System.arraycopy(iv, 0, this.baseNonce, 0, Math.min(4, iv.length));
        if (iv.length >= 12) {
            long initialCounter = ByteBuffer.wrap(iv, 4, 8).getLong() + 1;
            ByteBuffer.wrap(baseNonce, 4, 8).putLong(initialCounter);
        } else if (iv.length > 4) {
            // Partial counter: copy remaining bytes and add 1
            int remaining = iv.length - 4;
            System.arraycopy(iv, 4, baseNonce, 4, remaining);
            // Add 1 to the remaining bytes (little-endian addition)
            long partial = 0;
            for (int i = 0; i < remaining; i++) {
                partial |= (baseNonce[4 + i] & 0xFFL) << (i * 8);
            }
            partial += 1;
            for (int i = 0; i < remaining; i++) {
                baseNonce[4 + i] = (byte) (partial & 0xFF);
            }
        }
        this.storedSeq = 0;
        // invocationCounter starts at 0 and increments per packet
        // makeSeqNonce adds this to baseNonce's counter
        this.invocationCounter = 0;
        LOG.debug("[AES256GCM-INIT] encrypt=" + encrypt + " keyLen=" + key.length + " ivLen=" + iv.length + " baseNonce=" + bytesToHex(this.baseNonce) + " storedSeq=" + this.storedSeq);
    }

    /**
     * Constructs the GCM nonce per OpenSSH convention.
     *
     * <p>OpenSSH uses EVP_CTRL_GCM_SET_IV_FIXED which sets internal state to
     * [iv[:4], iv[4:12] + 1], then EVP_CTRL_GCM_IV_GEN returns this nonce
     * and increments the counter by 1 for each subsequent packet.
     *
     * <p>So packet 0 uses nonce = [iv[:4], iv[4:12] + 1],
     * packet 1 uses [iv[:4], iv[4:12] + 2], etc.
     */
    private byte[] makeSeqNonce(long invocationCounter) {
        byte[] n = baseNonce.clone();
        // Increment the counter (last 8 bytes) by invocationCounter
        // baseNonce already has the initial counter (iv[4:12] + 1),
        // so we add the packet offset
        long counter = ByteBuffer.wrap(n, 4, 8).getLong() + invocationCounter;
        ByteBuffer.wrap(n, 4, 8).putLong(counter);
        System.err.println("[AES256GCM-NONCE] storedSeq=" + storedSeq + " invCounter=" + invocationCounter + " baseNonce=" + java.util.Arrays.toString(baseNonce) + " counter=" + counter + " nonce=" + java.util.Arrays.toString(n));
        return n;
    }

    /**
     * Invocation counter for AES-GCM nonce construction.
     * Tracks how many packets have been processed.
     * The nonce for the current packet is IV + invocationCounter.
     */
    private long invocationCounter = 0;

    @Override
    public void setSequenceNumber(long seq) {
        this.storedSeq = seq;
    }

    /**
     * Resets the invocation counter for testing.
     * In production, the counter starts at 0 after init() and increments per packet.
     */
    public void resetInvocationCounter() {
        this.invocationCounter = 0;
    }

    @Override
    public void setAad(byte[] aad) {
        System.arraycopy(aad, 0, this.aad, 0, Math.min(4, aad.length));
    }

    @Override
    public void clearAad() {
        java.util.Arrays.fill(this.aad, (byte) 0);
    }

    @Override
    public byte[] encryptWithAad(byte[] packet, byte[] aad) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            byte[] nonce = makeSeqNonce(invocationCounter);
            invocationCounter++;
            LOG.debug("[AES256GCM-ENC] encrypting invCounter=" + (invocationCounter - 1) + " nonce=" + bytesToHex(nonce) + " aad=" + bytesToHex(aad));
            LOG.debug("[AES256GCM-ENC] pktBytes=" + bytesToHex(packet) + " pktLen=" + packet.length);
            cipher.init(Cipher.ENCRYPT_MODE, keySpec,
                    new GCMParameterSpec(TAG_LENGTH_BITS, nonce));
            // seq is managed by the codec via setSequenceNumber()
            cipher.updateAAD(aad);
            return cipher.doFinal(packet);
        } catch (GeneralSecurityException e) {
            throw new RuntimeException("AES-256-GCM encryption failed: " + e.getMessage(), e);
        }
    }

    @Override
    public byte[] decryptWithAad(byte[] ct, byte[] aad) {
        try {
            byte[] nonce = makeSeqNonce(invocationCounter);
            invocationCounter++;
            LOG.debug("[AES256GCM-DEC] invCounter=" + (invocationCounter - 1) + " ctLen=" + ct.length + " aad=" + bytesToHex(aad));
            LOG.debug("[AES256GCM-DEC] nonce=" + bytesToHex(nonce) + " baseNonce=" + bytesToHex(baseNonce));
            LOG.debug("[AES256GCM-DEC] ct=" + bytesToHex(ct));
            LOG.debug("[AES256GCM-DEC] keyLen=" + keySpec.getAlgorithm());
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, keySpec,
                    new GCMParameterSpec(TAG_LENGTH_BITS, nonce));
            // seq is managed by the codec via setSequenceNumber()
            cipher.updateAAD(aad);
            return cipher.doFinal(ct);
        } catch (GeneralSecurityException e) {
            throw new RuntimeException("AES-256-GCM decryption failed: " + e.getMessage(), e);
        }
    }

    // Delegate encrypt/decrypt to encryptedWithAad/decryptWithAad for AEAD mode
    @Override
    public byte[] encrypt(byte[] data) {
        return encryptWithAad(data, aad);
    }

    @Override
    public byte[] decrypt(byte[] data) {
        return decryptWithAad(data, aad);
    }
}
