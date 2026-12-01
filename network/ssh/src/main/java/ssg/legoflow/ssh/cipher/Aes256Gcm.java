package ssg.legoflow.ssh.cipher;

/**
 * AES-256 in GCM mode for SSH (aes256-gcm@openssh.com).
 *
 * <p>See {@link BaseAesGcm} for the frozen nonce construction.
 *
 * @since 0.1.0
 */
public final class Aes256Gcm extends BaseAesGcm {

    @Override public String name() { return "aes256-gcm@openssh.com"; }
    @Override public int keySize() { return 32; }
}
