package ssg.legoflow.http3.quic;

/**
 * Exception thrown when a QUIC TLS operation fails.
 *
 * <p>When the failure is a TLS alert condition, the RFC 8446 §6
 * {@code AlertDescription} value is carried in {@link #alert()}; the
 * connection layer maps it to a QUIC CRYPTO_ERROR code
 * ({@code 0x0100 + alert}, RFC 9001 §4.8) for the CONNECTION_CLOSE
 * frame. A non-alert failure carries {@code alert() == -1}.</p>
 *
 * @since 0.1.0
 */
public class QuicTlsException extends RuntimeException {

    /** No TLS alert associated (pure local error). */
    public static final int NO_ALERT = -1;

    private final int alert;

    /**
     * Creates a new TLS exception with a message.
     *
     * @param message the error message
     */
    public QuicTlsException(String message) {
        this(message, null, NO_ALERT);
    }

    /**
     * Creates a new TLS exception with a message and cause.
     *
     * @param message the error message
     * @param cause   the underlying cause
     */
    public QuicTlsException(String message, Throwable cause) {
        this(message, cause, NO_ALERT);
    }

    private QuicTlsException(String message, Throwable cause, int alert) {
        super(message, cause);
        this.alert = alert;
    }

    /**
     * Creates a new exception for a TLS alert condition.
     *
     * @param alert   the RFC 8446 §6 AlertDescription value
     * @param message the error message
     * @return a new exception carrying the alert code
     */
    public static QuicTlsException alert(int alert, String message) {
        return new QuicTlsException(message, null, alert);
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
        return new QuicTlsException(message, cause, alert);
    }

    /**
     * The QUIC CRYPTO_ERROR connection error code for this failure
     * (RFC 9001 §4.8: the alert description added to 0x0100).
     *
     * @return the QUIC error code, or 0 if no alert is associated
     */
    public int quicErrorCode() {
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
