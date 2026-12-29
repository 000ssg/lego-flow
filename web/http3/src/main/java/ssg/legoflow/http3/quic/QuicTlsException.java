package ssg.legoflow.http3.quic;

/**
 * Exception thrown when a QUIC TLS operation fails.
 *
 * <p>When the failure is a TLS alert condition, the RFC 8446 §6
 * {@code AlertDescription} value is carried in {@link #alert()}; the
 * connection layer maps it to a QUIC CRYPTO_ERROR code
 * ({@code 0x0100 + alert}, RFC 9001 §4.8) for the CONNECTION_CLOSE
 * frame. A failure that is a QUIC transport-level error rather than a
 * TLS alert (e.g. the TRANSPORT_PARAMETER_ERROR close a server MUST
 * send for a server-only client transport parameter, RFC 9000 §18.2)
 * carries its raw RFC 9000 §20.1 code in {@link #quicErrorCode()}
 * directly. A failure with neither carries code 0.</p>
 *
 * @since 0.1.0
 */
public class QuicTlsException extends RuntimeException {

    /** No TLS alert associated (pure local error). */
    public static final int NO_ALERT = -1;

    /** No raw QUIC error code carried (derive from the alert). */
    public static final int NO_QUIC_CODE = -1;

    private final int alert;
    private final int quicCode;

    /**
     * Creates a new TLS exception with a message.
     *
     * @param message the error message
     */
    public QuicTlsException(String message) {
        this(message, null, NO_ALERT, NO_QUIC_CODE);
    }

    /**
     * Creates a new TLS exception with a message and cause.
     *
     * @param message the error message
     * @param cause   the underlying cause
     */
    public QuicTlsException(String message, Throwable cause) {
        this(message, cause, NO_ALERT, NO_QUIC_CODE);
    }

    private QuicTlsException(String message, Throwable cause, int alert, int quicCode) {
        super(message, cause);
        this.alert = alert;
        this.quicCode = quicCode;
    }

    /**
     * Creates a new exception for a TLS alert condition.
     *
     * @param alert   the RFC 8446 §6 AlertDescription value
     * @param message the error message
     * @return a new exception carrying the alert code
     */
    public static QuicTlsException alert(int alert, String message) {
        return new QuicTlsException(message, null, alert, NO_QUIC_CODE);
    }

    /**
     * Creates a new exception for a TLS alert condition with a cause.
     *
     * @param alert   the RFC 8446 §6 AlertDescription value
     * @param message the error message
     * @param cause   the underlying cause
     * @return a new exception carrying the alert code
     */
    public static QuicTlsException alert(int alert, String message, Throwable cause) {
        return new QuicTlsException(message, cause, alert, NO_QUIC_CODE);
    }

    /**
     * Creates a new exception carrying a raw QUIC transport error code
     * (RFC 9000 §20.1) instead of a TLS alert — e.g. the
     * TRANSPORT_PARAMETER_ERROR close a server MUST send when a client
     * includes a server-only transport parameter (RFC 9000 §18.2).
     *
     * @param quicCode the RFC 9000 §20.1 connection error code
     * @param message  the CONNECTION_CLOSE reason phrase
     * @return a new exception carrying the transport error code
     */
    public static QuicTlsException quicCode(int quicCode, String message) {
        return new QuicTlsException(message, null, NO_ALERT, quicCode);
    }

    /**
     * The QUIC connection error code for this failure: the raw transport
     * code when carried, else the CRYPTO_ERROR mapping (RFC 9001 §4.8:
     * the alert description added to 0x0100), else 0.
     *
     * @return the QUIC error code
     */
    public int quicErrorCode() {
        if (quicCode >= 0) {
            return quicCode;
        }
        return alert < 0 ? 0 : 0x0100 + alert;
    }

    /**
     * The RFC 8446 §6 AlertDescription value, or -1 if this is not an
     * alert condition.
     *
     * @return the alert description value
     */
    public int alert() {
        return alert;
    }
}
