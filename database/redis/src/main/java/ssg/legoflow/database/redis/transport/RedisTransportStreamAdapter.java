package ssg.legoflow.database.redis.transport;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.concurrent.TimeUnit;

/**
 * Adapter that wraps a {@link RedisTransport} as an {@link InputStream} and {@link OutputStream}.
 *
 * <p>A silent peer is not EOF (see the {@link RedisTransport} contract): a read
 * retries after each transport timeout — but must not retry forever: an
 * unresponsive peer surfaces as a bounded {@link SocketTimeoutException}
 * instead of an eternal hang. Only a closed-and-drained peer is true EOF.
 * (enforce_dpdf Phase 11: this adapter previously mapped ANY non-positive
 * timeout result to -1, so a peer that was merely silent for 5 s looked
 * exactly like a closed connection.)
 *
 * @since 0.3.0
 */
public final class RedisTransportStreamAdapter {

    /**
     * Default cap on how long a single stream read waits for the next byte
     * across repeated timeout attempts (see the class javadoc).
     */
    public static final long DEFAULT_MAX_READ_WAIT_MS = 60_000;

    private final RedisTransport transport;
    private final InputStream inputStream;
    private final OutputStream outputStream;
    private final long maxReadWaitMs;

    public RedisTransportStreamAdapter(RedisTransport transport) {
        this(transport, DEFAULT_MAX_READ_WAIT_MS);
    }

    /**
     * Creates an adapter with a custom read-wait cap (for tests and the
     * service branch's configurable per-read budget).
     *
     * @param transport     the transport to wrap
     * @param maxReadWaitMs cap on a single read's wait for the next byte
     */
    public RedisTransportStreamAdapter(RedisTransport transport, long maxReadWaitMs) {
        this.transport = transport;
        this.maxReadWaitMs = maxReadWaitMs;
        this.inputStream = new InputStream() {
            @Override
            public int read(byte[] buffer, int off, int len) throws IOException {
                if (len == 0) {
                    // InputStream contract: no bytes read. readNBytes also
                    // issues a zero-length read as its loop-termination
                    // sentinel, so this must return immediately.
                    return 0;
                }
                ByteBuffer bb = ByteBuffer.wrap(buffer, off, len);
                long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(maxReadWaitMs);
                while (true) {
                    int n = transport.receiveWithTimeout(bb, 5, TimeUnit.SECONDS);
                    if (n > 0) return n;
                    if (!transport.isOpen()) {
                        return -1; // closed and drained: true EOF
                    }
                    if (System.nanoTime() > deadline) {
                        throw new SocketTimeoutException(
                                "No data received within " + maxReadWaitMs + " ms");
                    }
                    // n <= 0 with the transport still open: transport timeout, keep waiting
                }
            }

            @Override
            public int read() throws IOException {
                long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(maxReadWaitMs);
                while (true) {
                    ByteBuffer bb = ByteBuffer.allocate(1);
                    int n = transport.receiveWithTimeout(bb, 5, TimeUnit.SECONDS);
                    if (n > 0) {
                        bb.flip();
                        return bb.get() & 0xFF;
                    }
                    if (!transport.isOpen()) {
                        return -1; // closed and drained: true EOF
                    }
                    if (System.nanoTime() > deadline) {
                        throw new SocketTimeoutException(
                                "No data received within " + maxReadWaitMs + " ms");
                    }
                    // n <= 0 with the transport still open: transport timeout, keep waiting
                }
            }
        };
        this.outputStream = new OutputStream() {
            @Override
            public void write(byte[] buffer, int off, int len) throws IOException {
                transport.send(ByteBuffer.wrap(buffer, off, len));
            }

            @Override
            public void write(int b) throws IOException {
                transport.send(ByteBuffer.wrap(new byte[]{(byte) b}));
            }
        };
    }

    public InputStream getInputStream() {
        return inputStream;
    }

    public OutputStream getOutputStream() {
        return outputStream;
    }

    public RedisTransport getTransport() {
        return transport;
    }
}
