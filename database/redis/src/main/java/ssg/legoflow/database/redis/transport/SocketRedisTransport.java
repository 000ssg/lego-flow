package ssg.legoflow.database.redis.transport;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.concurrent.TimeUnit;

/**
 * Blocking-socket implementation of {@link RedisTransport} for the direct-socket
 * branch (enforce_dpdf Phase 11).
 *
 * <p>Read semantics mirror the module's bounded-read contract (the pg/mysql
 * Phase 9/10 wrappers): a clean peer close is true EOF (the transport closes,
 * reads return -1 immediately); a silent peer is a timeout (the transport stays
 * open, reads return -1 for this attempt, the stream adapter retries up to its
 * cap); a write failure closes the transport (the read path surfaces the EOF —
 * do not hide issues behind a dead connection).
 *
 * <p>Reads park in the kernel until data, EOF, or the configured SO_TIMEOUT.
 *
 * @since 0.3.0
 */
public final class SocketRedisTransport implements RedisTransport {

    /**
     * Client-branch default: parity with the socket-branch read bound the
     * service client uses (60 s, D-25/10 shape). Before Phase 11 the socket
     * client read was UNBOUNDED — a silent peer pinned the calling thread.
     */
    public static final long CLIENT_SO_TIMEOUT_MS = 60_000;

    /**
     * Server-session default: parity with the service server's session
     * read-wait (600 s = socket-branch session parity).
     */
    public static final long SESSION_SO_TIMEOUT_MS = 600_000;

    private final Socket socket;
    private volatile boolean open = true;

    /**
     * Opens the socket and connects.
     *
     * @param host       the server host
     * @param port       the server port
     * @param soTimeoutMs the read timeout (silence bound, NOT an EOF signal)
     * @throws IOException if the connection fails
     */
    public SocketRedisTransport(String host, int port, long soTimeoutMs) throws IOException {
        this.socket = new Socket();
        socket.connect(new InetSocketAddress(host, port), (int) soTimeoutMs);
        try {
            socket.setSoTimeout((int) soTimeoutMs);
        } catch (IOException ignored) {
            // best effort — the read path below handles errors per call
        }
    }

    /**
     * Wraps an already-connected socket (the socket-branch server accept loop).
     *
     * @param socket      the connected socket
     * @param soTimeoutMs the read timeout (silence bound, NOT an EOF signal)
     */
    public SocketRedisTransport(Socket socket, long soTimeoutMs) {
        this.socket = socket;
        try {
            socket.setSoTimeout((int) soTimeoutMs);
        } catch (IOException ignored) {
            // best effort — the read path below handles errors per call
        }
    }

    @Override
    public void send(ByteBuffer data) {
        try {
            var out = socket.getOutputStream();
            byte[] bytes = new byte[data.remaining()];
            data.get(bytes);
            out.write(bytes);
            out.flush();
        } catch (IOException e) {
            // A dead connection: close so the read path surfaces EOF.
            // The caller's stream view sees the failure on its next read.
            close();
        }
    }

    @Override
    public int receiveWithTimeout(ByteBuffer buffer, long timeout, TimeUnit unit) {
        try {
            // Parks in the kernel until data, EOF, or the SO_TIMEOUT.
            var in = socket.getInputStream();
            int n = in.read(buffer.array(), buffer.position(), buffer.remaining());
            if (n > 0) {
                buffer.position(buffer.position() + n);
                return n;
            }
            // n < 0: clean peer close — true EOF, transport no longer open.
            open = false;
            return -1;
        } catch (SocketTimeoutException e) {
            // Timeout is NOT EOF: the transport stays open; the stream
            // adapter retries up to its own cap.
            return -1;
        } catch (IOException e) {
            open = false;
            return -1;
        }
    }

    @Override
    public void close() {
        open = false;
        try {
            socket.close();
        } catch (IOException ignored) {
            // already closed
        }
    }

    @Override
    public boolean isOpen() {
        return open;
    }

    /**
     * The peer address as a string (for connection logging).
     */
    public String remoteAddress() {
        return socket.getRemoteSocketAddress() != null
                ? socket.getRemoteSocketAddress().toString()
                : "unknown";
    }
}
