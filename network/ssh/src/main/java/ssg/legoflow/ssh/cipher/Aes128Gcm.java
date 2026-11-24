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
 * <p>AEAD cipher using standard JCA AES/GCM. Per RFC 5647:
 * <ul>
 *   <li>Nonce = 4-octet fixed field + 8-octet invocation counter</li>
 *   <li>OpenSSH uses OpenSSL's EVP_CTRL_GCM_IV_GEN to auto-increment IV after each packet</li>
 *   <li>Encrypt: full packet encrypted with pktLen as AAD, returns [ct][tag]</li>
 *   <li>Decrypt: uses pktLen (from wire format) as AAD, returns [plaintext]</li>
 * </ul>
 *
 * @since 0.1.0
 */
public final class Aes128Gcm implements SshCipher {

    private static final int TAG_LENGTH_BITS = 128;
    private static final int TAG_LENGTH_BYTES = 16;
    private static final int NONCE_LEN = 12;  // RFC 5647: 12-octet nonce

    private static final Logger LOG = LoggerFactory.getLogger(Aes128Gcm.class);
    private SecretKeySpec keySpec;
    private byte[] fixedNonce = new byte[4];  // RFC 5647: 4-octet fixed field
    private long invocationCounter = 0;  // RFC 5647: 8-octet invocation counter
    private long seq = 0;
    private byte[] aad = new byte[4];
    private boolean encrypt;

    @Override public String name() { return "aes128-gcm@openssh.com"; }
    @Override public int blockSize() { return 16; }
    @Override public int keySize() { return 16; }
    @Override public int ivSize() { return 12; }  // RFC 5647: 12-octet IV
    @Override public boolean isAead() { return true; }
    @Override public int authTagLength() { return TAG_LENGTH_BYTES; }
    @Override public int nonceLen() { return NONCE_LEN; }

    @Override
    public void init(byte[] key, byte[] iv, boolean encrypt) {
        System.err.println("[AES128GCM-INIT] key=" + (key == null ? "null" : Arrays.toString(key)) + " iv=" + (iv == null ? "null" : Arrays.toString(iv)) + " encrypt=" + encrypt + " this=" + System.identityHashCode(this));
        LOG.debug("[AES128GCM-INIT] keyLen=" + key.length + " ivLen=" + iv.length + " encrypt=" + encrypt);
        this.keySpec = new SecretKeySpec(key, 0, keySize(), "AES");
        // RFC 5647 Section 7.1: 12-octet IV = 4-octet fixed + 8-octet invocation counter
        System.arraycopy(iv, 0, fixedNonce, 0, Math.min(4, iv.length));
        if (iv.length >= 12) {
            this.invocationCounter = ByteBuffer.wrap(iv, 4, 8).getLong();
        } else if (iv.length >= 4) {
            this.invocationCounter = 0;
        } else {
            this.invocationCounter = 0;
        }
        this.encrypt = encrypt;
        this.seq = 0;
        System.err.println("[AES128GCM-INIT] fixedNonce=" + Arrays.toString(fixedNonce) + " invocationCounter=" + invocationCounter);
    }

    /**
     * Constructs the GCM nonce per RFC 5647 Section 7.1:
     * nonce = fixed(4 bytes) || invocation_counter(8 bytes BE)
     */
    private byte[] makeSeqNonce(long seq) {
        byte[] n = new byte[NONCE_LEN];
        // First 4 bytes are the fixed field
        System.arraycopy(fixedNonce, 0, n, 0, 4);
        // Last 8 bytes are (invocationCounter + seq) in big-endian
        long counter = invocationCounter + seq;
        ByteBuffer.wrap(n, 4, 8).putLong(counter);
        System.err.println("[AES128GCM-NONCE] fixedNonce=" + Arrays.toString(fixedNonce) + " invocationCounter=" + invocationCounter + " seq=" + seq + " counter=" + counter + " nonce=" + Arrays.toString(n));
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
            seq++;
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
            seq++;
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
}
