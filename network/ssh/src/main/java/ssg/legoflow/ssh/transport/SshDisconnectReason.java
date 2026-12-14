package ssg.legoflow.ssh.transport;

/**
 * SSH disconnect reason codes as defined in RFC 4253 Section 12.
 *
 * @since 0.1.0
 */
public enum SshDisconnectReason {

    /** Host unavailable. */
    HOST_NOT_ALLOWED_TO_CONNECT(1),

    /** Protocol error. */
    PROTOCOL_ERROR(2),

    /** Key exchange failed. */
    KEY_EXCHANGE_FAILED(3),

    /** Reserved. */
    RESERVED(4),

    /** Host key verification failed. */
    HOST_KEY_VERIFICATION_FAILED(5),

    /** MAC error. */
    MAC_ERROR(6),

    /** Compression error. */
    COMPRESSION_ERROR(7),

    /** Service not available. */
    SERVICE_NOT_AVAILABLE(8),

    /** Protocol version not supported. */
    VERSION_NOT_SUPPORTED(9),

    /** Host key not verified. */
    HOST_KEY_NOT_VERIFIED(10),

    /** Connection closed. */
    CONNECTION_CLOSED(11),

    /** Initialisation failed. */
    INITIALISATION_FAILED(12),

    /** Too many authentication failures. */
    TOO_MANY_AUTH_FAILURES(13),

    /** User not authorised. */
    USER_NOT_AUTHORISED(14),

    /** Packet length bad. */
    PACKET_LENGTH_BAD(15),

    /** Key exchange failed (2). */
    KEY_EXCHANGE_FAILED_2(16),

    /** SSH message type out of sequence. */
    SSH_MESSAGE_TYPE_OUT_OF_SEQUENCE(17),

    /** Key material expired. */
    KEY_MATERIAL_EXPIRED(18),

    /** Quota exceeded. */
    QUOTA_EXCEEDED(19),

    /** Key exchange forced. */
    KEY_EXCHANGE_FORCED(20),

    /** Connection closed by application. */
    CONNECTION_CLOSED_BY_APPLICATION(21),

    /** Too many connections. */
    TOO_MANY_CONNECTIONS(22),

    /** Authentication cancelled by user. */
    AUTHENTICATION_CANCELLED_BY_USER(23),

    /** No more authentication methods available. */
    NO_MORE_AUTH_METHODS_AVAILABLE(24),

    /** Invalid credentials. */
    INVALID_CREDENTIALS(25),

    /** Administrative prohibition. */
    ADMINISTRATIVE_PROHIBITION(26);

    private final int code;

    SshDisconnectReason(int code) {
        this.code = code;
    }

    /**
     * Returns the numeric reason code.
     *
     * @return the reason code
     */
    public int code() {
        return code;
    }

    /**
     * Resolves a disconnect reason from its numeric code.
     *
     * @param code the reason code
     * @return the matching disconnect reason
     */
    public static SshDisconnectReason fromCode(int code) {
        for (SshDisconnectReason reason : values()) {
            if (reason.code == code) {
                return reason;
            }
        }
        return null;
    }
}
