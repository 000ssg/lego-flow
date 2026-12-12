package ssg.legoflow.email.imap.transport;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.concurrent.TimeUnit;

/**
 * Blocking-socket implementation of {@link ImapTransport} for the direct-socket
 * branch (enforce_dpdf Phase 13).
 *
 * <p>Read semantics mirror the module's bounded-read contract (the
 * pg/mysql/redis wrappers): a clean peer close is true EOF (the transport
 * closes, reads return -1 immediately); a silent peer is a timeout (the
 * transport stays open, reads return -1 for this attempt, the stream
 * adapter retries up to its cap); a write failure closes the transport (the
 * read path surfaces the EOF — do not hide issues behind a dead connection).
 *
 * <p>Reads park in the kernel until data, EOF, or the configured SO_TIMEOUT.
 * {@link #setReadWaitMs(long)} re-arms the SO_TIMEOUT at runtime — the IDLE
 * accommodation (RFC 2177): the session raises it while idling and restores
 * the session bound on DONE.
 *
 * @since 0.3.0
 */
public final class SocketImapTransport implements ImapTransport {

    /**
     * Client-branch default: parity with the socket-branch read bound the
     * service client uses (30 s = the socket client's readTimeout default).
     */
    public static final long CLIENT_SO_TIMEOUT_MS = 30_000;

    /**
     * Server-session default: parity with the service server's session
     * read-wait (600 s = the D-13c silent-client bound).
     */
    public static final long SESSION_SO_TIMEOUT_MS = 600_000;

    private final Socket socket;
    private volatile boolean open = true;

    /**
     * Opens the socket and connects (the socket-branch client).
     *
     * @param host           the server host
     * @param port           the server port
     * @param connectTimeoutMs the connect budget
     * @param soTimeoutMs    the read timeout (silence bound, NOT an EOF signal)
     * @throws IOException if the connection fails
     */
    public SocketImapTransport(String host, int port, long connectTimeoutMs, long soTimeoutMs)
            throws IOException {
        this.socket = new Socket();
        socket.connect(new InetSocketAddress(host, port), (int) connectTimeoutMs);
        setReadWaitMs(soTimeoutMs);
    }

    /**
     * Wraps an already-connected socket (the socket-branch server accept loop).
     *
     * @param socket      the connected socket
     * @param soTimeoutMs the read timeout (silence bound, NOT an EOF signal)
     */
    public SocketImapTransport(Socket socket, long soTimeoutMs) {
        this.socket = socket;
        setReadWaitMs(soTimeoutMs);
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
    public void setReadWaitMs(long waitMs) {
        try {
            // 0 = unbounded (the IDLE wait); negative is not a valid
            // SO_TIMEOUT — treat it as unbounded too.
            socket.setSoTimeout((int) Math.max(0, waitMs));
        } catch (IOException ignored) {
            // best effort — the read path handles errors per call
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
