package ssg.legoflow.network.syslog.transport;

import java.nio.charset.StandardCharsets;
/**
 * Shared TCP framing for RFC 6587 syslog — one helper, both transport
 * branches (enforce_dpdf Phase 3): the socket-branch {@link TcpSender}
 * and the DP/DF/service branch frame identically; only where the bytes
 * come from differs.
 *
 * <p>UDP (RFC 5426) is unframed — one datagram, one message — so the
 * UDP path never calls into this class.
 *
 * @since 0.3.0
 */
public final class SyslogFraming {

    private SyslogFraming() {}

    /**
     * Frames an encoded syslog message for TCP transport.
     *
     * @param data the encoded message bytes
     * @param mode the framing mode
     * @return the framed bytes ready for the wire
     */
    public static byte[] frame(byte[] data, FramingMode mode) {
        return switch (mode) {
            case OCTET_COUNTING -> {
                byte[] header = (data.length + " ").getBytes(StandardCharsets.US_ASCII);
                byte[] out = new byte[header.length + data.length];
                System.arraycopy(header, 0, out, 0, header.length);
                System.arraycopy(data, 0, out, header.length, data.length);
                yield out;
            }
            case NON_TRANSPARENT -> {
                byte[] out = new byte[data.length + 1];
                System.arraycopy(data, 0, out, 0, data.length);
                out[data.length] = '\n';
                yield out;
            }
        };
    }
}
