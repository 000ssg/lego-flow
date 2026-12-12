package ssg.legoflow.database.mysql.transport;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.WritableByteChannel;

/**
 * Adapter that wraps a {@link MysqlTransport} as an {@link InputStream} and {@link OutputStream}.
 *
 * <p>Allows existing MySQL protocol code that uses streams to work with the transport SPI.
 * Note: this adapter is blocking and should only be used in tests or single-connection contexts.
 *
 * @since 0.3.0
 */
public final class MysqlTransportStreamAdapter {

    private final MysqlTransport transport;
    private final InputStream inputStream;
    private final OutputStream outputStream;

    /**
     * Default cap on how long a single stream read waits for the next byte
     * across repeated timeout attempts. A silent peer is not EOF (see the
     * {@link MysqlTransport} contract), so a read retries after each
     * transport timeout — but must not retry forever: an unresponsive peer
     * surfaces as a bounded {@link SocketTimeoutException} instead of an
     * eternal build hang.
     */
    public static final long DEFAULT_MAX_READ_WAIT_MS = 60_000;

    private final long maxReadWaitMs;

    public MysqlTransportStreamAdapter(MysqlTransport transport) {
        this(transport, DEFAULT_MAX_READ_WAIT_MS);
    }

    /**
     * Creates an adapter with a custom read-wait cap (for tests).
     */
    public MysqlTransportStreamAdapter(MysqlTransport transport, long maxReadWaitMs) {
        this.transport = transport;
        this.maxReadWaitMs = maxReadWaitMs;
        this.inputStream = new InputStream() {
            @Override
            public int read(byte[] buffer, int off, int len) throws IOException {
                if (len == 0) {
                    // InputStream contract: no bytes read. InputStream.readNBytes
                    // also issues a zero-length read as its loop-termination
                    // sentinel, so this must return immediately.
                    return 0;
                }
                ByteBuffer bb = ByteBuffer.wrap(buffer, off, len);
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(maxReadWaitMs);
                while (true) {
                    int n = transport.receive(bb);
                    if (n > 0) {
                        return n;
                    }
                    if (!transport.isOpen()) {
                        return -1; // closed and drained: true EOF
                    }
                    if (System.nanoTime() > deadline) {
                        throw new SocketTimeoutException(
                                "No data received within " + maxReadWaitMs + " ms");
                    }
                    // n == -1 with transport still open: transport timeout, keep waiting
                }
            }

            @Override
            public int read() throws IOException {
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(maxReadWaitMs);
                while (true) {
                    ByteBuffer bb = ByteBuffer.allocate(1);
                    int n = transport.receive(bb);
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
                    // n == -1 with transport still open: transport timeout, keep waiting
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

    public MysqlTransport getTransport() {
        return transport;
    }
}
