package ssg.legoflow.ssh.cipher;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.security.GeneralSecurityException;

/**
 * AES-128 in GCM mode for SSH (aes128-gcm@openssh.com).
 *
 * <p>AEAD cipher using standard JCA AES/GCM. Per OpenSSH wire format:
 * <ul>
 *   <li>Encrypt: full packet encrypted with pktLen as AAD, returns [ct][tag]</li>
 *   <li>Decrypt: uses pktLen (from wire format) as AAD, returns [plaintext]</li>
 * </ul>
 *
 * <p><b>Nonce construction (OpenSSH convention):</b>
 * <pre>
 * nonce = fixed_iv(8 bytes) || (initial_counter + seq)(4 bytes BE)
 * </pre>
 * where fixed_iv comes from the first 8 bytes of the derived IV,
 * and initial_counter comes from the last 4 bytes of the derived IV.
 *
 * @since 0.1.0
 */
public final class Aes128Gcm implements SshCipher {

    private static final int TAG_LENGTH_BITS = 128;
    private static final int TAG_LENGTH_BYTES = 16;
    private static final int NONCE_LEN = 12;

    private static final Logger LOG = LoggerFactory.getLogger(Aes128Gcm.class);
    private SecretKeySpec keySpec;
    private byte[] baseNonce = new byte[NONCE_LEN];
    private long seq = 0;
    private byte[] aad = new byte[4];

    @Override public String name() { return "aes128-gcm@openssh.com"; }
    @Override public int blockSize() { return 16; }
    @Override public int keySize() { return 16; }
    @Override public int ivSize() { return 16; }  // OpenSSH derives 16-byte IVs for AES-GCM
    @Override public boolean isAead() { return true; }
    @Override public int authTagLength() { return TAG_LENGTH_BYTES; }
    @Override public int nonceLen() { return NONCE_LEN; }

    /**
     * Fixed 8-byte nonce prefix (first 8 bytes of IV).
     */
    private final byte[] fixedNonce = new byte[8];
    /**
     * Initial counter (last 4 bytes of IV).
     */
    private long initialCounter = 0;

    @Override
    public void init(byte[] key, byte[] iv, boolean encrypt) {
        System.err.println("[AES128GCM-INIT] key=" + (key == null ? "null" : Arrays.toString(key)) + " iv=" + (iv == null ? "null" : Arrays.toString(iv)) + " encrypt=" + encrypt + " this=" + System.identityHashCode(this));
        LOG.debug("[AES128GCM-INIT] keyLen=" + key.length + " ivLen=" + iv.length + " encrypt=" + encrypt);
        this.keySpec = new SecretKeySpec(key, 0, keySize(), "AES");
        // OpenSSH AES-GCM: IV is 16 bytes = fixed_nonce(8) || initial_counter(8)
        // But OpenSSH uses first 8 bytes as fixed nonce and last 4 bytes as counter
        // Handle short IV gracefully (pad with zeros)
        int nonceLen = Math.min(8, iv.length);
        System.arraycopy(iv, 0, fixedNonce, 0, nonceLen);
        // Extract initial counter from bytes 8-11 of IV
        if (iv.length >= 12) {
            this.initialCounter = ByteBuffer.wrap(iv, 8, 4).getInt() & 0xFFFFFFFFL;
        } else if (iv.length >= 8) {
            this.initialCounter = 0;
        } else {
            this.initialCounter = 0;
        }
        System.err.println("[AES128GCM-INIT] fixedNonce=" + Arrays.toString(fixedNonce) + " initialCounter=" + initialCounter);
        this.seq = 0;
    }

    /**
     * Constructs the GCM nonce per OpenSSH convention:
     * nonce = fixed_nonce(8) || (initial_counter + seq)(4 bytes BE)
     *
     * OpenSSH cipher-aes-gcm.c:
     *   memcpy(nonce, iv, ivlen - 4);
     *   store_u32(nonce + ivlen - 4, seq);
     *
     * Note: OpenSSH uses initial_counter + seq for the nonce counter.
     * The IV's last 4 bytes ARE the initial counter, and seq starts from 0.
     */
    private byte[] makeSeqNonce(long seq) {
        long counter = initialCounter + seq;
        byte[] n = new byte[NONCE_LEN];
        // First 8 bytes are the fixed nonce
        System.arraycopy(fixedNonce, 0, n, 0, fixedNonce.length);
        // Last 4 bytes are (initialCounter + seq) in big-endian
        n[8] = (byte) ((counter >> 24) & 0xFF);
        n[9] = (byte) ((counter >> 16) & 0xFF);
        n[10] = (byte) ((counter >> 8) & 0xFF);
        n[11] = (byte) (counter & 0xFF);
        System.err.println("[AES128GCM-NONCE] fixedNonce=" + Arrays.toString(fixedNonce) + " initialCounter=" + initialCounter + " seq=" + seq + " counter=" + counter + " nonce=" + Arrays.toString(n) + " this=" + System.identityHashCode(this));
        return n;
    }

    @Override
    public void setSequenceNumber(long seq) {
        this.seq = seq;
    }

    @Override
    public void setAad(byte[] aad) {
        System.arraycopy(aad, 0, this.aad, 0, Math.min(4, aad.length));
    }

    @Override
    public byte[] encryptWithAad(byte[] packet, byte[] aad) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            byte[] nonce = makeSeqNonce(seq);
            System.err.println("[AES128GCM-ENC] seq=" + seq + " nonce=" + java.util.Arrays.toString(nonce) + " aad=" + java.util.Arrays.toString(aad));
            LOG.debug("[AES128GCM-ENC] seq=" + seq + " nonce=" + java.util.Arrays.toString(nonce) + " aad=" + java.util.Arrays.toString(aad));
            cipher.init(Cipher.ENCRYPT_MODE, keySpec,
                    new GCMParameterSpec(TAG_LENGTH_BITS, nonce));
            cipher.updateAAD(aad);
            byte[] result = cipher.doFinal(packet);
            LOG.debug("[AES128GCM-ENC] encryptedLen=" + result.length);
            return result;
        } catch (GeneralSecurityException e) {
            throw new RuntimeException("AES-128-GCM encryption failed: " + e.getMessage(), e);
        }
    }

    @Override
    public byte[] decryptWithAad(byte[] ctWithTag, byte[] aad) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            if (ctWithTag.length < TAG_LENGTH_BYTES) {
                throw new RuntimeException("AES-128-GCM decrypt: data too short");
            }
            byte[] nonce = makeSeqNonce(seq);
            System.err.println("[AES128GCM-DEC] seq=" + seq + " nonce=" + java.util.Arrays.toString(nonce) + " aad=" + java.util.Arrays.toString(aad) + " ctLen=" + ctWithTag.length + " this=" + System.identityHashCode(this));
            LOG.debug("[AES128GCM-DEC] seq=" + seq + " nonce=" + java.util.Arrays.toString(nonce) + " aad=" + java.util.Arrays.toString(aad) + " ctLen=" + ctWithTag.length);
            cipher.init(Cipher.DECRYPT_MODE, keySpec,
                    new GCMParameterSpec(TAG_LENGTH_BITS, nonce));
            cipher.updateAAD(aad);
            byte[] result = cipher.doFinal(ctWithTag);
            System.err.println("[AES128GCM-DEC] decryptedLen=" + result.length + " first8=" + java.util.Arrays.toString(java.util.Arrays.copyOf(result, 8)));
            LOG.debug("[AES128GCM-DEC] decryptedLen=" + result.length);
            return result;
        } catch (GeneralSecurityException e) {
            System.err.println("[AES128GCM-DEC] EXCEPTION: " + e.getMessage());
            e.printStackTrace();
            throw new RuntimeException("AES-128-GCM decryption failed: " + e.getMessage(), e);
        }
    }

    @Override
    public byte[] encrypt(byte[] packet) {
        return encryptWithAad(packet, aad);
    }

    @Override
    public byte[] decrypt(byte[] ctWithTag) {
        return decryptWithAad(ctWithTag, aad);
    }

    @Override
    public boolean isPayloadOnly() { return false; }

    /** Convert bytes to hex string for debugging. */
    private static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) {
            sb.append(String.format("%02x ", b));
        }
        return sb.toString().trim();
    }
}
