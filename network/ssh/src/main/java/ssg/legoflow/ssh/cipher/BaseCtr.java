package ssg.legoflow.ssh.cipher;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.util.Arrays;

/**
 * Base for the AES-CTR SSH ciphers (aes128-ctr, aes192-ctr, aes256-ctr).
 *
 * <p><b>Counter management — FROZEN (doc/plans/claude-fixes/WIP.md):</b>
 * The CTR counter must CONTINUE across all packets until a rekey. It is
 * managed explicitly here ({@code blocksSinceKeySetup}): before every
 * encrypt/decrypt call the engine is (re-)initialized with the block
 * advanced by the blocks consumed so far.
 *
 * <p><b>Counter placement — FROZEN:</b> the counter is the <b>low 64 bits</b>
 * of the 16-byte block (high 8 bytes are the fixed prefix). This is
 * OpenSSL's EVP CTR convention (16-byte IV &rarr; ctr64), which is what
 * OpenSSH uses in its standard OpenSSL build (cipher.c:
 * {@code EVP_aes_128_ctr} for aes128-ctr). Verified against a live OpenSSH
 * 8.9p1 client: its second encrypted packet decrypts only with the
 * low-64-bit increment. (Note: RFC 4253 §6.1 literally describes the high
 * 32 bits; OpenSSH's non-OpenSSL built-in {@code aesctr} follows that
 * wording, but every mainstream OpenSSL-based interop target — OpenSSH,
 * BouncyCastle/MINA — uses the low-64-bit convention.)
 *
 * <p>The explicit per-call re-init is required, not optional: the SunJCE
 * AES/CTR engine resets its counter to the IV when {@code doFinal()}
 * returns. A long-lived {@link Cipher} instance driven by repeated
 * {@code update()}/{@code doFinal()} pairs therefore re-encrypts every
 * packet after the first with counter 0 — empirically proven against a
 * live OpenSSH 8.9p1 session (aes128-ctr + hmac-sha2-256-etm: the seq=3
 * packet decoded correctly, the seq=4 packet came out as the counter-0
 * keystream). Do not "simplify" this back to a shared cipher instance.
 *
 * @since 0.2.0
 */
public abstract class BaseCtr implements SshCipher {

    private SecretKeySpec keySpec;
    private byte[] baseIv;
    private boolean forEncryption;
    /** 16-byte blocks consumed since init() — the CTR block counter. */
    private long blocksSinceKeySetup = 0;

    @Override public int blockSize() { return 16; }
    @Override public int ivSize() { return 16; }
    @Override public int nonceLen() { return 16; }
    @Override public boolean isAead() { return false; }
    @Override public int authTagLength() { return 0; }
    @Override public boolean isPayloadOnly() { return false; }

    @Override
    public void init(byte[] key, byte[] iv, boolean encrypt) {
        this.keySpec = new SecretKeySpec(key, 0, keySize(), "AES");
        if (iv.length < 16) {
            throw new IllegalArgumentException("AES-CTR IV must be 16 bytes, got " + iv.length);
        }
        this.baseIv = Arrays.copyOf(iv, 16);
        this.forEncryption = encrypt;
        this.blocksSinceKeySetup = 0;
    }

    @Override
    public byte[] encrypt(byte[] data) {
        return process(data);
    }

    @Override
    public byte[] decrypt(byte[] data) {
        return process(data);
    }

    /**
     * Returns the 16-byte CTR block as it will be used by the next
     * {@code encrypt}/{@code decrypt} call: the base IV with the low-64
     * counter advanced by the blocks consumed so far. Does NOT mutate
     * state.
     *
     * <p>The codec uses this to size legacy (length-encrypted) packets:
     * a throwaway probe cipher initialized from this IV reproduces exactly
     * the keystream the live cipher will use for the next block, without
     * consuming it. (A probe initialized from the BASE IV would be wrong
     * from the second packet onward — that bug garbled every legacy
     * packet after the first against OpenSSH.)
     *
     * @return a copy of the current 16-byte CTR block
     */
    public byte[] currentIv() {
        if (keySpec == null) {
            throw new IllegalStateException(name() + " not initialized");
        }
        byte[] iv = baseIv.clone();
        long ctr = ByteBuffer.wrap(iv, 8, 8).getLong() + blocksSinceKeySetup;
        ByteBuffer.wrap(iv, 8, 8).putLong(ctr);
        return iv;
    }

    private byte[] process(byte[] data) {
        if (keySpec == null) {
            throw new IllegalStateException(name() + " not initialized");
        }
        // Run the engine from the current counter position (see class
        // javadoc). Java long arithmetic wraps at 2^64.
        byte[] iv = currentIv();
        try {
            Cipher cipher = Cipher.getInstance("AES/CTR/NoPadding");
            cipher.init(forEncryption ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE,
                keySpec, new IvParameterSpec(iv));
            byte[] partial = cipher.update(data);
            byte[] fin = cipher.doFinal();
            blocksSinceKeySetup += (data.length + 15) / 16;
            // SunJCE may return null for zero-length update/doFinal output —
            // never propagate null to the codec (a 16-byte legacy packet
            // decrypts with an empty "rest" half).
            if (partial == null) {
                partial = new byte[0];
            }
            if (fin == null || fin.length == 0) {
                return partial;
            }
            byte[] out = new byte[partial.length + fin.length];
            System.arraycopy(partial, 0, out, 0, partial.length);
            System.arraycopy(fin, 0, out, partial.length, fin.length);
            return out;
        } catch (GeneralSecurityException e) {
            throw new RuntimeException(name() + " failed: " + e.getMessage(), e);
        }
    }
}
