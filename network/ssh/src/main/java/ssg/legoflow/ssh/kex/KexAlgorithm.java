package ssg.legoflow.ssh.kex;


/**
 * Interface for SSH key exchange algorithms.
 *
 * <p>Implementations provide the cryptographic operations needed to establish
 * a shared secret between client and server per RFC 4253 section 8.
 *
 * @since 0.1.0
 */
public interface KexAlgorithm {

    /**
     * Returns the algorithm name as used in SSH negotiation.
     *
     * @return the algorithm name (e.g., "diffie-hellman-group14-sha256")
     */
    String name();

    /**
     * Returns the hash algorithm used for this key exchange.
     *
     * @return the hash algorithm name (e.g., "SHA-256", "SHA-512")
     */
    String hashAlgorithm();

    /**
     * Initializes the key exchange and generates the local key pair or public value.
     */
    void init();

    /**
     * Returns the local public value (e or f for DH, Q_C or Q_S for ECDH).
     *
     * @return the local public value as bytes
     */
    byte[] localPublicValue();

    /**
     * Computes the shared secret from the remote peer's public value.
     *
     * @param remotePublicValue the remote peer's public value
     * @return the shared secret K as big-endian bytes (minimal or fixed-width
     *         are both acceptable — consumers encode it as bignum2 via
     *         {@code BigIntegerUtils.toMpintBytes}).
     */
    byte[] computeSharedSecret(byte[] remotePublicValue);

    /**
     * Computes the exchange hash H.
     *
     * <p>[FREEZE-F4] The construction follows OpenSSH {@code kex_gen_hash}
     * (kexgen.c, byte-identical in V_8_7_P1 / V_8_9_P1 / master) and matches
     * RFC 4253 §8 / RFC 5656:
     *
     * <pre>
     * H = HASH( string(V_C) || string(V_S)
     *        || string(I_C) || string(I_S)
     *        || string(K_S) || string(Q_C) || string(Q_S)
     *        || mpint(K) )
     * </pre>
     *
     * <p>{@code I_C}/{@code I_S} are the full KEXINIT messages as transmitted
     * (type byte + payload; any packet padding must NOT be included — OpenSSH
     * strips it before hashing). {@code mpint(K)} is the shared secret as
     * {@code [4-byte length][big-endian K, 0x00 pad if MSB set]} — OpenSSH
     * hashes its shared-secret bignum2 buffer verbatim. There is no leading K.
     *
     * @param clientVersion the client's version string (without CR LF)
     * @param serverVersion the server's version string (without CR LF)
     * @param clientKexInit the client's KEXINIT message (type byte + payload, raw bytes)
     * @param serverKexInit the server's KEXINIT message (type byte + payload, raw bytes)
     * @param hostKey       the server's public host key blob
     * @param e             the client's public value (Q_C for ECDH)
     * @param f             the server's public value (Q_S for ECDH)
     * @param sharedSecret  the shared secret K (big-endian bytes)
     * @return the exchange hash H
     */
    byte[] computeExchangeHash(
            String clientVersion, String serverVersion,
            byte[] clientKexInit, byte[] serverKexInit,
            byte[] hostKey,
            byte[] e, byte[] f,
            byte[] sharedSecret);
}
