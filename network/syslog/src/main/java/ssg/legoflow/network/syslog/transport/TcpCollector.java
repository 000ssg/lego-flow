package ssg.legoflow.network.syslog.transport;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ssg.legoflow.network.syslog.protocol.SyslogCodec;
import ssg.legoflow.network.syslog.protocol.SyslogMessage;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;
/**
 * Syslog message collector using TCP transport (RFC 6587).
 *
 * <p>Supports both octet counting and non-transparent framing. The framing
 * mode is auto-detected per connection: if the first byte is a digit, octet
 * counting is assumed; otherwise non-transparent framing with LF delimiter.
 * Framing is parsed by the shared {@link SyslogFrameDecoder} — the same
 * incremental state machine the DP/DF/service branch
 * ({@code SyslogCollectorService}) feeds; only the byte source differs
 * (enforce_dpdf Phase 3.4).
 *
 * @since 0.1.0
 */
public final class TcpCollector implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(TcpCollector.class);

    private final ServerSocket serverSocket;
    private volatile boolean running;

    /**
     * Creates a TCP collector bound to the given port.
     *
     * @param port the port to listen on
     * @throws IOException if binding fails
     */
    public TcpCollector(int port) throws IOException {
        this.serverSocket = new ServerSocket();
        this.serverSocket.setReuseAddress(true);
        this.serverSocket.bind(new InetSocketAddress(port));
        LOG.debug("TCP collector bound to port {}", port);
    }

    /**
     * Returns the local port this collector is listening on.
     *
     * @return the local port
     */
    public int localPort() {
        return serverSocket.getLocalPort();
    }

    /**
     * Starts accepting connections and delivering messages to the handler.
     *
     * <p>Each connection is handled in its own virtual thread.
     *
     * @param handler the message handler
     */
    public void start(Consumer<SyslogMessage> handler) {
        if (running) {
            throw new IllegalStateException("Collector already running");
        }
        running = true;
        Thread.ofVirtual().name("syslog-tcp-acceptor").start(() -> {
            while (running) {
                try {
                    Socket client = serverSocket.accept();
                    Thread.ofVirtual().name("syslog-tcp-client").start(() ->
                            handleConnection(client, handler));
                } catch (IOException e) {
                    if (running) {
                        LOG.error("Error accepting connection", e);
                    }
                }
            }
        });
        LOG.info("TCP collector started on port {}", serverSocket.getLocalPort());
    }

    private void handleConnection(Socket client, Consumer<SyslogMessage> handler) {
        var decoder = new SyslogFrameDecoder();
        try (client; InputStream in = client.getInputStream()) {
            var chunk = new byte[8192];
            while (running) {
                int n = in.read(chunk);
                if (n < 0) break; // peer closed

                for (var payload : decoder.append(ByteBuffer.wrap(chunk, 0, n))) {
                    String messageText = new String(payload, StandardCharsets.UTF_8);
                    if (!messageText.isEmpty()) {
                        try {
                            handler.accept(SyslogCodec.decode(messageText));
                        } catch (Exception e) {
                            // Bad message, good connection: drop and continue
                            // (a framing error below kills the connection).
                            LOG.warn("Error parsing syslog message: {}", messageText, e);
                        }
                    }
                }
            }
        } catch (IOException e) {
            if (running) {
                LOG.debug("Connection error", e);
            }
        } catch (IllegalArgumentException e) {
            // Malformed framing (bad octet-count header): the connection is
            // unrecoverable — close it; other connections are unaffected.
            LOG.debug("Connection framing error", e);
        }
    }

    @Override
    public void close() throws IOException {
        running = false;
        serverSocket.close();
        LOG.debug("TCP collector closed");
    }
}
