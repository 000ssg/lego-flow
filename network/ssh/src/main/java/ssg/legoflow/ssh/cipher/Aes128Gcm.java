package ssg.legoflow.ssh.cipher;

/**
 * AES-128 in GCM mode for SSH (aes128-gcm@openssh.com).
 *
 * <p>See {@link BaseAesGcm} for the frozen nonce construction.
 *
 * @since 0.1.0
 */
public final class Aes128Gcm extends BaseAesGcm {

    @Override public String name() { return "aes128-gcm@openssh.com"; }
    @Override public int keySize() { return 16; }
}
