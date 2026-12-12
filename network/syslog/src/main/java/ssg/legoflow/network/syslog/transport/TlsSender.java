package ssg.legoflow.network.syslog.transport;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ssg.legoflow.network.syslog.protocol.SyslogCodec;
import ssg.legoflow.network.syslog.protocol.SyslogMessage;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
/**
 * Syslog message sender using TLS transport (RFC 5425).
 *
 * <p>Sends syslog messages over a TLS-encrypted TCP connection using
 * octet counting framing as required by RFC 5425.
 *
 * <p>Deadline discipline (enforce_dpdf PLAN §6): the TCP connect is
 * bounded, and the socket's {@code SO_TIMEOUT} is set before
 * {@code startHandshake()} — it bounds every record read the handshake
 * performs, so a peer that stalls the handshake (never sends its
 * ServerHello) fails with a timeout instead of blocking the caller. For
 * a logging path that means the application's thread, which must never
 * hang because its log message could not be delivered.
 *
 * @since 0.1.0
 */
public final class TlsSender implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(TlsSender.class);
    /** Default syslog TLS port. */
    public static final int DEFAULT_PORT = 6514;
    /** Default connect and write timeout when the caller does not set one. */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(5);

    private final SSLSocket socket;
    private final OutputStream out;

    /**
     * Creates a TLS sender connected to the given host and port using the default SSL context.
     *
     * @param host the target hostname
     * @param port the target port
     * @throws IOException if connection fails
     */
    public TlsSender(String host, int port) throws IOException {
        this(host, port, (SSLSocketFactory) SSLSocketFactory.getDefault(), DEFAULT_TIMEOUT);
    }

    /**
     * Creates a TLS sender with a custom SSL socket factory.
     *
     * @param host    the target hostname
     * @param port    the target port
     * @param factory the SSL socket factory
     * @throws IOException if connection fails
     */
    public TlsSender(String host, int port, SSLSocketFactory factory) throws IOException {
        this(host, port, factory, DEFAULT_TIMEOUT);
    }

    /**
     * Creates a TLS sender with a bounded connect and handshake.
     *
     * <p>Sequence: create unconnected, {@code setSoTimeout}, bounded
     * {@code connect}, then {@code startHandshake} — the timeout bounds
     * each record read of the handshake (the same discipline
     * {@code DotTransport} uses for DNS-over-TLS).
     *
     * @param host    the target hostname
     * @param port    the target port
     * @param factory the SSL socket factory
     * @param timeout the connect and handshake timeout
     * @throws IOException if connection or handshake fails
     */
    public TlsSender(String host, int port, SSLSocketFactory factory, Duration timeout) throws IOException {
        var sock = (SSLSocket) factory.createSocket();
        sock.setSoTimeout((int) timeout.toMillis());
        sock.connect(new InetSocketAddress(host, port), (int) timeout.toMillis());
        sock.startHandshake();
        this.socket = sock;
        this.out = sock.getOutputStream();
        LOG.debug("TLS sender connected to {}:{} (timeout {})", host, port, timeout);
    }

    /**
     * Sends a syslog message using octet counting framing over TLS.
     *
     * @param message the message to send
     * @throws IOException if sending fails
     */
    public void send(SyslogMessage message) throws IOException {
        byte[] data = SyslogCodec.encodeToBytes(message);
        byte[] header = (data.length + " ").getBytes(StandardCharsets.US_ASCII);
        out.write(header);
        out.write(data);
        out.flush();
        LOG.trace("Sent {} bytes via TLS", data.length);
    }

    @Override
    public void close() throws IOException {
        socket.close();
        LOG.debug("TLS sender closed");
    }
}
