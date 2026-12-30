package ssg.legoflow.http.transport;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * Socket-based {@link HttpTransport} over a real TCP connection.
 *
 * <p>This is the wire implementation of the HTTP transport SPI: bytes
 * written via {@link #send} go to the peer's socket, bytes read via
 * {@link #receiveWithTimeout} come from it. It is the transport the
 * {@code HttpClient} uses for real request/response exchanges, in the
 * same role {@code InMemoryHttpTransport} plays for in-process testing.</p>
 *
 * <h2>Semantics</h2>
 * <ul>
 *   <li>{@link #send} writes all buffered bytes synchronously (the client
 *       facade calls it from the request's own thread).</li>
 *   <li>{@link #receiveWithTimeout} returns a short read as soon as any
 *       bytes are available, {@code -1} when the read timed out while the
 *       socket is still open (check {@link #isOpen()} — a silent peer
 *       must not look like EOF), or {@code -1} with
 *       {@link #hasReachedEof()} when the peer closed the connection.</li>
 *   <li>The requested per-call timeout is honored by setting the socket's
*       {@code SO_TIMEOUT} to the requested slice before each read —
*       slice-honoring, unlike a transport pinned to a fixed
*       {@code SO_TIMEOUT}.</li>
 * </ul>
 *
 * @since 0.3.0
 */
public final class SocketHttpTransport implements HttpTransport, AutoCloseable {

    /** Cap on the bytes one read call fetches (short reads are the norm). */
    private static final int READ_CHUNK = 1 << 16;

    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private volatile boolean eof;
    private volatile boolean closed;

    private SocketHttpTransport(Socket socket) {
        this.socket = socket;
        try {
            this.in = socket.getInputStream();
            this.out = socket.getOutputStream();
        } catch (IOException e) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // closing a fresh socket cannot fail meaningfully
            }
            throw new UncheckedIOException("Failed to open socket streams", e);
        }
    }

    /**
     * Opens a socket connection and returns a transport bound to it.
     *
     * @param host the peer host
     * @param port the peer port
     * @param connectTimeout the TCP connect budget
     * @param readTimeout the default read budget (the initial
     *        {@code SO_TIMEOUT}; {@link #receiveWithTimeout} may narrow it
     *        per call but never widens it past this value)
     * @return the open transport
     * @throws IOException if the connection fails
     * @since 0.3.0
     */
    public static SocketHttpTransport connect(String host, int port,
                                              Duration connectTimeout, Duration readTimeout)
            throws IOException {
        var socket = new Socket();
        try {
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(positiveMillis(readTimeout));
            socket.connect(new InetSocketAddress(host, port), positiveMillis(connectTimeout));
            return new SocketHttpTransport(socket);
        } catch (IOException e) {
            socket.close();
            throw e;
        }
    }

    private static int positiveMillis(Duration d) {
        long ms = d.toMillis();
        if (ms <= 0) {
            throw new IllegalArgumentException("Timeout must be positive: " + d);
        }
        return (int) Math.min(ms, Integer.MAX_VALUE);
    }

    @Override
    public void send(ByteBuffer data) {
        try {
            var tmp = new byte[Math.min(data.remaining(), READ_CHUNK)];
            while (data.hasRemaining()) {
                int n = Math.min(tmp.length, data.remaining());
                data.get(tmp, 0, n);
                out.write(tmp, 0, n);
            }
            out.flush();
        } catch (IOException e) {
            closed = true;
            throw new UncheckedIOException("HTTP send failed", e);
        }
    }

    @Override
    public int receiveWithTimeout(ByteBuffer buffer, long timeout, TimeUnit unit) {
        if (eof || closed || !buffer.hasRemaining()) {
            return -1;
        }
        // Honor the requested slice (never widen past the connect-time bound).
        int sliceMs = (int) Math.max(unit.toMillis(timeout), 1);
        try {
            int bound = socket.getSoTimeout();
            if (bound > 0) {
                sliceMs = Math.min(sliceMs, bound);
            }
            socket.setSoTimeout(sliceMs);
        } catch (IOException e) {
            // The socket is mid-close — the read below reports it as EOF.
        }
        var tmp = new byte[Math.min(buffer.remaining(), READ_CHUNK)];
        try {
            int n = in.read(tmp, 0, tmp.length);
            if (n == -1) {
                eof = true;
                return -1;
            }
            buffer.put(tmp, 0, n);
            return n;
        } catch (SocketTimeoutException e) {
            return -1; // timed out while open — isOpen() stays true
        } catch (IOException e) {
            eof = true;
            return -1;
        }
    }

    @Override
    public void close() {
        closed = true;
        try {
            socket.close();
        } catch (Exception ignored) {
            // closing a socket cannot fail in a way the caller must see
        }
    }

    @Override
    public boolean isOpen() {
        return !closed && !eof && !socket.isClosed();
    }

    @Override
    public boolean hasReachedEof() {
        return eof;
    }
}
