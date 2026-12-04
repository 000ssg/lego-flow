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
 * <p><b>Nonce construction — FROZEN (doc/plans/claude-fixes/WIP.md, FREEZE-F6):</b>
 * The 12-byte nonce is the KEX-derived IV: bytes [0..3] are a fixed prefix,
 * bytes [4..11] are a big-endian 64-bit counter. The counter starts at the
 * derived IV's value at key setup and increments by one per encrypted packet:
 * the FIRST encrypted packet after key setup uses the raw IV, the second uses
 * initial+1, and so on. This is OpenSSH 8.9's construction (cipher.c:
 * {@code EVP_CTRL_GCM_SET_IV_FIXED(-1, iv)} at key setup, then
 * {@code EVP_CTRL_GCM_IV_GEN} per packet before {@code EVP_Cipher}).
 * AAD is the 4-byte plaintext packet length prefix.
 *
 * <p>The counter is therefore <b>relative to key setup, not to the transport
 * sequence number</b>. After the initial KEX the first encrypted packet is
 * transport seq 3, but the GCM counter offset is 0. (ChaCha20-Poly1305 is
 * different: its nonce uses the transport sequence number itself — see
 * {@link ChaCha20Poly1305}.)
 *
 * <p>This construction was proven against OpenSSH 8.9p1 by the interop gate
 * {@code SshOpenSshClientInteropTest} (30/30, lego client ↔ OpenSSH sshd, aes128-gcm
 * negotiated in both directions) and by decrypting live captures. Prior variants
 * ("+1 pre-increment", '"GCM " prefix', little-endian counter) were all wrong —
 * do not re-evaluate.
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
    /** Last transport sequence number set by the codec — logging only. */
    private long sequenceNumber = 0;
    /** Packets encrypted/decrypted since key setup (OpenSSL getivgen offset). */
    private long packetsSinceKeySetup = 0;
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
        this.packetsSinceKeySetup = 0;
        LOG.debug("[AESCm-INIT] name={} keyLen={} ivLen={} encrypt={}", name(), key.length, iv.length, encrypt);
    }

    @Override
    public void setSequenceNumber(long seq) {
        // Logging only. The GCM counter is packetsSinceKeySetup (see
        // makeNonce) and must NOT track the transport sequence number:
        // OpenSSH increments its IV once per packet since key setup.
        this.sequenceNumber = seq;
    }

    /**
     * Resets the per-key-setup packet counter to zero (the next packet uses
     * the raw IV). Called when a new key/IV pair is applied.
     */
    public void resetInvocationCounter() {
        this.packetsSinceKeySetup = 0;
    }

    private byte[] makeNonce() {
        byte[] n = baseNonce.clone();
        // Big-endian counter in the last 8 bytes: initial value + packets
        // since key setup (OpenSSL getivgen: the Nth packet uses initial+N,
        // first packet N=0 uses the raw IV).
        long counter = ByteBuffer.wrap(n, 4, 8).getLong() + packetsSinceKeySetup;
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
            packetsSinceKeySetup++; // this packet consumed its counter value
            LOG.debug("[AESGCM-ENC] name={} seq={} counter={} nonce={} aad={} pktLen={}",
                    name(), sequenceNumber, packetsSinceKeySetup - 1,
                    Arrays.toString(nonce), Arrays.toString(aad), packet.length);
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
            packetsSinceKeySetup++; // this packet consumed its counter value
            LOG.debug("[AESGCM-DEC] name={} seq={} counter={} nonce={} aad={} ctLen={}",
                    name(), sequenceNumber, packetsSinceKeySetup - 1,
                    Arrays.toString(nonce), Arrays.toString(aad), ct.length);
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
