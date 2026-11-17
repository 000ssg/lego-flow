package ssg.legoflow.ssh.cipher;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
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
    private static final int NONCE_LEN = 12;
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
        this.baseNonce = new byte[NONCE_LEN];
        System.arraycopy(GCM_PREFIX, 0, this.baseNonce, 0, 4);
        int ivCopyLen = Math.min(iv.length, NONCE_LEN - 4);
        System.arraycopy(iv, 0, this.baseNonce, 4, ivCopyLen);
        this.storedSeq = 0;
        LOG.debug("[AES256GCM-INIT] encrypt=" + encrypt + " keyLen=" + key.length + " ivLen=" + iv.length + " baseNonce=" + bytesToHex(this.baseNonce) + " storedSeq=" + this.storedSeq);
    }

    /**
     * Constructs the GCM nonce per OpenSSH convention:
     * nonce = IV[0..7] || seq(4 bytes BE)
     *
     * OpenSSH cipher-aes-gcm.c:
     *   memcpy(nonce, iv, ivlen - 4);
     *   store_u32(nonce + ivlen - 4, seq);
     */
    private byte[] makeSeqNonce(long seq) {
        byte[] n = new byte[NONCE_LEN];
        // First 8 bytes from IV
        System.arraycopy(baseNonce, 0, n, 0, 8);
        // Last 4 bytes are the sequence number in big-endian
        n[8] = (byte) ((seq >> 24) & 0xFF);
        n[9] = (byte) ((seq >> 16) & 0xFF);
        n[10] = (byte) ((seq >> 8) & 0xFF);
        n[11] = (byte) (seq & 0xFF);
        return n;
    }

    @Override
    public void setSequenceNumber(long seq) {
        this.storedSeq = seq;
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
            long seq = storedSeq;
            byte[] nonce = makeSeqNonce(seq);
            LOG.debug("[AES256GCM-ENC] encrypting seq=" + seq + " nonce=" + bytesToHex(nonce) + " aad=" + bytesToHex(aad));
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
    public byte[] decryptWithAad(byte[] ctWithTag, byte[] aad) {
        try {
            long seq = storedSeq;
            byte[] nonce = makeSeqNonce(seq);
            LOG.debug("[AES256GCM-DEC] seq=" + seq + " ctLen=" + ctWithTag.length + " aad=" + bytesToHex(aad));
            LOG.debug("[AES256GCM-DEC] nonce=" + bytesToHex(nonce) + " baseNonce=" + bytesToHex(baseNonce));
            LOG.debug("[AES256GCM-DEC] ctWithTag=" + bytesToHex(ctWithTag));
            LOG.debug("[AES256GCM-DEC] keyLen=" + keySpec.getAlgorithm());
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            if (ctWithTag.length < TAG_LENGTH_BYTES) {
                throw new RuntimeException("AES-256-GCM decrypt: data too short");
            }
            cipher.init(Cipher.DECRYPT_MODE, keySpec,
                    new GCMParameterSpec(TAG_LENGTH_BITS, nonce));
            // seq is managed by the codec via setSequenceNumber()
            cipher.updateAAD(aad);
            return cipher.doFinal(ctWithTag);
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
