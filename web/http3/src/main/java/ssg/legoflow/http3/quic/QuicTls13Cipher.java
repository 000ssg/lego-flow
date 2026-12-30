package ssg.legoflow.http3.quic;

/**
 * The three TLS 1.3 cipher suites permitted for QUIC (RFC 9001 §5.3 —
 * every TLS 1.3 suite with a defined header-protection scheme except
 * TLS_AES_128_CCM_8_SHA256; the three with AES/ChaCha AEADs usable
 * with RFC 9114 — RFC 8446 §4.2.2). The handshake driver offers and
 * accepts only these.
 *
 * <p>The values drive the whole TLS 1.3 key schedule of
 * {@link QuicTlsHandshake}: the cipher suite hash algorithm is the KDF
 * hash (RFC 8446 §7.1), {@code hashLen} sizes the secrets and the
 * Finished verify_data, and {@code keyLen} sizes the AEAD key derived
 * from each traffic secret (RFC 9001 §5.1).</p>
 *
 * @since 0.1.0
 */
public enum QuicTls13Cipher {

    /** TLS_AES_128_GCM_SHA256 (0x1301): AES-128-GCM, SHA-256. */
    AES_128_GCM_SHA256(0x1301, "SHA-256", 32, 16),

    /** TLS_AES_256_GCM_SHA384 (0x1302): AES-256-GCM, SHA-384. */
    AES_256_GCM_SHA384(0x1302, "SHA-384", 48, 32),

    /** TLS_CHACHA20_POLY1305_SHA256 (0x1303): ChaCha20-Poly1305 (IETF), SHA-256. */
    CHACHA20_POLY1305_SHA256(0x1303, "SHA-256", 32, 32);

    /** The negotiated cipher suite ID (wire value, e.g. 0x1301). */
    public final int id;

    /** The cipher suite hash algorithm (JDK MessageDigest name). */
    public final String hashAlgorithm;

    /** The hash output length in bytes (secret size, verify_data size). */
    public final int hashLen;

    /** The AEAD key length in bytes (RFC 9001 §5.1 "quic key"). */
    public final int keyLen;

    QuicTls13Cipher(int id, String hashAlgorithm, int hashLen, int keyLen) {
        this.id = id;
        this.hashAlgorithm = hashAlgorithm;
        this.hashLen = hashLen;
        this.keyLen = keyLen;
    }

    /**
     * The QUIC AEAD algorithm for this suite (RFC 9001 §5.2).
     *
     * @return the AEAD algorithm
     */
    public QuicAead.Algorithm aead() {
        return switch (this) {
            case AES_128_GCM_SHA256 -> QuicAead.Algorithm.AEAD_AES_128_GCM;
            case AES_256_GCM_SHA384 -> QuicAead.Algorithm.AEAD_AES_256_GCM;
            case CHACHA20_POLY1305_SHA256 -> QuicAead.Algorithm.AEAD_CHACHA20_POLY1305;
        };
    }

    /**
     * Looks up a suite by its wire ID.
     *
     * @param id the cipher suite ID (e.g. 0x1301)
     * @return the suite
     * @throws QuicTlsException if the ID is not a QUIC-permitted suite
     */
    public static QuicTls13Cipher fromId(int id) {
        for (QuicTls13Cipher suite : values()) {
            if (suite.id == id) {
                return suite;
            }
        }
        throw new QuicTlsException("Unsupported cipher suite: 0x" + Integer.toHexString(id));
    }

    /**
     * Maps a JDK cipher suite name (as reported by
     * {@code SSLEngine.getSession().getCipherSuite()}) to its QUIC
     * counterpart. Used by the reference cross-verification tests.
     *
     * @param jdkName the JDK name, e.g. {@code TLS_AES_128_GCM_SHA256}
     * @return the suite
     */
    public static QuicTls13Cipher fromJdkName(String jdkName) {
        return switch (jdkName) {
            case "TLS_AES_128_GCM_SHA256" -> AES_128_GCM_SHA256;
            case "TLS_AES_256_GCM_SHA384" -> AES_256_GCM_SHA384;
            case "TLS_CHACHA20_POLY1305_SHA256" -> CHACHA20_POLY1305_SHA256;
            default -> throw new QuicTlsException("Not a QUIC TLS 1.3 suite: " + jdkName);
        };
    }

    /**
     * The JDK cipher suite name of this suite (for the reference
     * cross-verification tests).
     *
     * @return the JDK name
     */
    public String jdkName() {
        return switch (this) {
            case AES_128_GCM_SHA256 -> "TLS_AES_128_GCM_SHA256";
            case AES_256_GCM_SHA384 -> "TLS_AES_256_GCM_SHA384";
            case CHACHA20_POLY1305_SHA256 -> "TLS_CHACHA20_POLY1305_SHA256";
        };
    }

    /**
     * Returns true if the given byte pair (big-endian cipher suite ID)
     * names a QUIC-permitted suite.
     *
     * @param id the two-byte cipher suite ID
     * @return true if permitted
     */
    public static boolean isQuicSuite(int id) {
        for (QuicTls13Cipher suite : values()) {
            if (suite.id == id) {
                return true;
            }
        }
        return false;
    }
}
