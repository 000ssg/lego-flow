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
 * Base for the AES-GCM SSH ciphers (aes128-gcm@openssh.com, aes256-gcm@openssh.com).
 *
 * <p><b>Nonce construction — FROZEN (doc/plans/claude-fixes/WIP.md, FREEZE-F3):</b>
 * The 12-byte nonce is the KEX-derived IV verbatim: bytes [0..3] are a fixed
 * prefix, bytes [4..11] are a big-endian packet counter. The FIRST packet uses
 * the raw IV (counter = initial value); each packet's counter is the initial
 * value plus the packet sequence number. AAD is the 4-byte packet length prefix.
 *
 * <p>This construction was proven against OpenSSH 8.9p1 by the interop gate test
 * {@code SshAesGcmInteropTest} (MINA client forced to aes128-gcm ↔ OpenSSH sshd).
 * Prior variants ("+1 pre-increment", '"GCM " prefix', little-endian counter) were
 * all wrong — do not re-evaluate.
 *
 * @since 0.1.0
 */
public abstract class BaseAesGcm implements SshCipher {

    protected static final int TAG_LENGTH_BITS = 128;
    protected static final int TAG_LENGTH_BYTES = 16;
    private static final int NONCE_LEN = 12;

    private final Logger LOG = LoggerFactory.getLogger(getClass());
    private SecretKeySpec keySpec;
    private byte[] baseNonce;
    private long sequenceNumber = 0;
    private byte[] aad = new byte[4];

    @Override public int blockSize() { return 16; }
    @Override public int ivSize() { return 12; }
    @Override public int nonceLen() { return NONCE_LEN; }
    @Override public boolean isAead() { return true; }
    @Override public int authTagLength() { return TAG_LENGTH_BYTES; }
    @Override public boolean isPayloadOnly() { return false; }

    @Override
    public void init(byte[] key, byte[] iv, boolean encrypt) {
        this.keySpec = new SecretKeySpec(key, 0, keySize(), "AES");
        if (iv.length < NONCE_LEN) {
            throw new IllegalArgumentException("AES-GCM IV must be at least " + NONCE_LEN + " bytes, got " + iv.length);
        }
        // IV verbatim: [0..3] fixed prefix, [4..11] big-endian initial counter.
        // No pre-increment: the first packet uses the raw IV.
        this.baseNonce = Arrays.copyOf(iv, NONCE_LEN);
        this.sequenceNumber = 0;
        LOG.debug("[AESCm-INIT] name={} keyLen={} ivLen={} encrypt={}", name(), key.length, iv.length, encrypt);
    }

    @Override
    public void setSequenceNumber(long seq) {
        this.sequenceNumber = seq;
    }

    /**
     * @deprecated No-op since the nonce is derived from the sequence number set via
     * {@link #setSequenceNumber(long)}. Retained temporarily for legacy test
     * compatibility; remove when tests are re-aligned (Phase D).
     */
    @Deprecated
    public void resetInvocationCounter() {
        this.sequenceNumber = 0;
    }

    private byte[] makeNonce() {
        byte[] n = baseNonce.clone();
        // Big-endian counter in the last 8 bytes: initial value + packet sequence.
        long counter = ByteBuffer.wrap(n, 4, 8).getLong() + sequenceNumber;
        ByteBuffer.wrap(n, 4, 8).putLong(counter);
        return n;
    }

    @Override
    public void setAad(byte[] aad) {
        System.arraycopy(aad, 0, this.aad, 0, Math.min(4, aad.length));
    }

    @Override
    public void clearAad() {
        Arrays.fill(this.aad, (byte) 0);
    }

    @Override
    public byte[] encryptWithAad(byte[] packet, byte[] aad) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            byte[] nonce = makeNonce();
            LOG.debug("[AESGCM-ENC] name={} seq={} nonce={} aad={} pktLen={}",
                    name(), sequenceNumber, Arrays.toString(nonce), Arrays.toString(aad), packet.length);
            cipher.init(Cipher.ENCRYPT_MODE, keySpec, new GCMParameterSpec(TAG_LENGTH_BITS, nonce));
            cipher.updateAAD(aad);
            return cipher.doFinal(packet);
        } catch (GeneralSecurityException e) {
            throw new RuntimeException(name() + " encryption failed: " + e.getMessage(), e);
        }
    }

    @Override
    public byte[] decryptWithAad(byte[] ct, byte[] aad) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            byte[] nonce = makeNonce();
            LOG.debug("[AESGCM-DEC] name={} seq={} nonce={} aad={} ctLen={}",
                    name(), sequenceNumber, Arrays.toString(nonce), Arrays.toString(aad), ct.length);
            cipher.init(Cipher.DECRYPT_MODE, keySpec, new GCMParameterSpec(TAG_LENGTH_BITS, nonce));
            cipher.updateAAD(aad);
            return cipher.doFinal(ct);
        } catch (GeneralSecurityException e) {
            throw new RuntimeException(name() + " decryption failed: " + e.getMessage(), e);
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
}
