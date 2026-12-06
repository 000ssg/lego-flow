package ssg.legoflow.network.syslog.transport;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ssg.legoflow.network.syslog.protocol.SyslogCodec;
import ssg.legoflow.network.syslog.protocol.SyslogMessage;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
/**
 * Syslog message sender using TCP transport (RFC 6587).
 *
 * <p>Supports two framing methods:
 * <ul>
 *   <li><b>Octet counting</b>: {@code N message} where N is the byte length</li>
 *   <li><b>Non-transparent</b>: {@code message LF}</li>
 * </ul>
 *
 * <p>Deadline discipline (enforce_dpdf PLAN §6): the connect is bounded
 * and the socket carries an {@code SO_TIMEOUT}. On JDK 25 / Darwin 25.6
 * that timeout bounds reads but <b>not writes</b> (a blocking write on a
 * stalled peer ignores it — WIP.md D-13c), so a write-path stall still
 * pins the caller: for a logging path that means the <i>application's</i>
 * thread. The bounded-on-both-ways variant is the DP/DF/service branch
 * (non-blocking channel writes that re-queue on backpressure).
 *
 * @since 0.1.0
 */
public final class TcpSender implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(TcpSender.class);
    /** Default syslog TCP port. */
    public static final int DEFAULT_PORT = 514;
    /** Default connect and write timeout when the caller does not set one. */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(5);

    private final Socket socket;
    private final OutputStream out;
    private final FramingMode framingMode;

    /**
     * Creates a TCP sender connected to the given host and port with
     * octet counting framing and the default deadline.
     *
     * @param host the target hostname
     * @param port the target port
     * @throws IOException if connection fails
     */
    public TcpSender(String host, int port) throws IOException {
        this(host, port, FramingMode.OCTET_COUNTING, DEFAULT_TIMEOUT);
    }

    /**
     * Creates a TCP sender connected to the given host and port.
     *
     * @param host        the target hostname
     * @param port        the target port
     * @param framingMode the framing mode to use
     * @throws IOException if connection fails
     */
    public TcpSender(String host, int port, FramingMode framingMode) throws IOException {
        this(host, port, framingMode, DEFAULT_TIMEOUT);
    }

    /**
     * Creates a TCP sender with a bounded connect and a socket timeout.
     *
     *
     * @param host        the target hostname
     * @param port        the target port
     * @param framingMode the framing mode to use
     * @param timeout     the connect and write timeout
     * @throws IOException if connection fails
     */
    public TcpSender(String host, int port, FramingMode framingMode, Duration timeout) throws IOException {
        var sock = new Socket();
        sock.setSoTimeout((int) timeout.toMillis());
        sock.connect(new InetSocketAddress(host, port), (int) timeout.toMillis());
        this.socket = sock;
        this.out = sock.getOutputStream();
        this.framingMode = framingMode;
        LOG.debug("TCP sender connected to {}:{} with {} framing (timeout {})",
                host, port, framingMode, timeout);
    }

    /**
     * Sends a syslog message.
     *
     * @param message the message to send
     * @throws IOException if sending fails
     */
    public void send(SyslogMessage message) throws IOException {
        byte[] data = SyslogCodec.encodeToBytes(message);
        switch (framingMode) {
            case OCTET_COUNTING -> {
                byte[] header = (data.length + " ").getBytes(StandardCharsets.US_ASCII);
                out.write(header);
                out.write(data);
            }
            case NON_TRANSPARENT -> {
                out.write(data);
                out.write('\n');
            }
        }
        out.flush();
        LOG.trace("Sent {} bytes via TCP", data.length);
    }

    /**
     * Returns the socket timeout configured on this sender's socket.
     * Exposed for tests (deadline-discipline regression).
     *
     * @return the socket timeout in milliseconds
     * @throws java.net.SocketException if the socket has no socket implementation
     */
    int socketTimeout() throws java.net.SocketException {
        return socket.getSoTimeout();
    }

    @Override
    public void close() throws IOException {
        socket.close();
        LOG.debug("TCP sender closed");
    }
}
