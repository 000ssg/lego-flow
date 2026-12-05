package ssg.legoflow.service.channel;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/**
 * {@code java.io} stream view of a {@link ByteTransport} for protocol cores
 * that read and write through streams (e.g. the SSH transport layer).
 *
 * <p>This is the seam where a stream-oriented protocol core plugs into the
 * DP/DF/service transport branch: the selector thread drives the channel
 * into the pipeline transport's ring buffer, and the protocol thread blocks
 * on these streams on a virtual thread (the service module's sync-primary
 * design).
 *
 * <p><b>Timeout/EOF contract:</b> {@code read} throws
 * {@link SocketTimeoutException} when the transport times out while still
 * open, and returns {@code -1} only once the transport is closed —
 * mirroring a socket stream with {@code SO_TIMEOUT}, so stream-based
 * protocol code treats both branches identically.
 *
 * @since 0.3.0
 */
public final class ByteTransportStreamAdapter implements AutoCloseable {

    private final ByteTransport transport;
    private final long timeoutMillis;

    /**
     * Creates a new stream adapter.
     *
     * @param transport     the transport to wrap
     * @param timeoutMillis per-read timeout; must be positive
     */
    public ByteTransportStreamAdapter(ByteTransport transport, long timeoutMillis) {
        this.transport = Objects.requireNonNull(transport, "transport");
        if (timeoutMillis <= 0) {
            throw new IllegalArgumentException("timeoutMillis must be positive: " + timeoutMillis);
        }
        this.timeoutMillis = timeoutMillis;
    }

    /** Returns an input stream over the transport's receive path. */
    public InputStream getInputStream() {
        return new Input();
    }

    /** Returns an output stream over the transport's send path. */
    public OutputStream getOutputStream() {
        return new Output();
    }

    /** Returns the wrapped transport. */
    public ByteTransport getTransport() {
        return transport;
    }

    /** Returns whether the transport is open. */
    public boolean isOpen() {
        return transport.isOpen();
    }

    @Override
    public void close() {
        transport.close();
    }

    private final class Input extends InputStream {

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xFF;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (!transport.isOpen()) {
                return -1;
            }
            var buf = ByteBuffer.wrap(b, off, len);
            int n = transport.receiveWithTimeout(buf, timeoutMillis, TimeUnit.MILLISECONDS);
            if (n <= 0) {
                // -1 means timed out OR EOF; the ByteTransport contract
                // distinguishes the two via isOpen().
                if (transport.isOpen()) {
                    throw new SocketTimeoutException(
                            "Stream read timed out after " + timeoutMillis + " ms");
                }
                return -1;
            }
            return n;
        }
    }

    private final class Output extends OutputStream {

        @Override
        public void write(int b) throws IOException {
            write(new byte[]{(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            if (!transport.isOpen()) {
                throw new IOException("Transport closed");
            }
            transport.send(ByteBuffer.wrap(b, off, len));
        }
    }
}
