package ssg.legoflow.ssh.cipher;

/**
 * AES-256 in CTR mode cipher for SSH (aes256-ctr).
 *
 * <p>Cipher handles ONLY encrypt/decrypt of packet data. No MAC or packet
 * format awareness — these are handled by the codec layer. CTR counter
 * continuity across packets is managed by {@link BaseCtr}.
 *
 * @since 0.1.0
 */
public final class Aes256Ctr extends BaseCtr {

    @Override public String name() { return "aes256-ctr"; }
    @Override public int keySize() { return 32; }
}
