package ssg.legoflow.service.channel;

import java.nio.ByteBuffer;
import java.util.concurrent.TimeUnit;

/**
 * Byte-level transport SPI for protocol implementations.
 *
 * <p>Implementations provide the actual mechanism for sending and receiving raw bytes
 * (e.g. TCP sockets, in-memory queues, WebSocket). The invariant protocol core uses
 * this interface for all I/O, enabling transport-agnostic protocol logic.
 *
 * <p>Two reference implementations are provided:
 * <ul>
 *   <li>{@link InMemoryByteTransport} — test pair, no network</li>
 *   <li>{@link PipelineByteTransport} — production transport backed by a {@link DataChannel},
 *       driven by the {@code SelectableChannelManager} selector thread</li>
 * </ul>
 *
 * <p>A protocol module's transport interface should extend this interface and add any
 * protocol-specific methods (if any). See {@code AmqpTransport}, {@code KafkaTransport},
 * etc.
 *
 * @since 0.2.0
 */
public interface ByteTransport {

    /**
     * Sends raw bytes through this transport.
     *
     * <p><b>Contract:</b> This method MUST advance the caller's buffer position to limit,
     * consuming all bytes in the buffer. Implementations should duplicate the buffer
     * (preserving position/limit) before enqueuing, then advance the caller's position.
     *
     * <p>Non-blocking with respect to the caller: bytes are queued and flushed by the
     * transport's I/O. Never blocks on the wire for a long time.
     *
     * @param data the bytes to send (will be consumed — position advanced to limit)
     */
    void send(ByteBuffer data);

    /**
     * Receives raw bytes from this transport, blocking until data is available.
     * Default timeout is 5 seconds.
     *
     * @param buffer the buffer to read into
     * @return bytes read (>= 1), or -1 if the transport is closed
     */
    default int receive(ByteBuffer buffer) {
        return receiveWithTimeout(buffer, 5, TimeUnit.SECONDS);
    }

    /**
     * Receives raw bytes, waiting at most the given timeout for the next read.
     *
     * <p>Returns at least one byte, or -1 if the transport is closed <b>or</b> the timeout
     * expired with nothing to read. Callers that must distinguish the two (a silent peer
     * must not look like EOF) should check {@link #isOpen()} on -1.
     *
     * <p><b>Short reads are the norm, not an anomaly</b> — mirroring
     * {@code Socket.read()} with {@code SO_TIMEOUT}: the call returns as soon as
     * any data is available, it does NOT wait until the requested buffer fills.
     * Stream callers must loop (which {@link java.io.InputStream}-style wrappers
     * such as {@link ByteTransportStreamAdapter} do) and treat a timeout-while-open
     * as a {@code SocketTimeoutException}, never as EOF.
     *
     * @param buffer  the buffer to read into
     * @param timeout how long to wait
     * @param unit    timeout unit
     * @return bytes read (>= 0), or -1 if closed or timed out
     */
    int receiveWithTimeout(ByteBuffer buffer, long timeout, TimeUnit unit);

    /**
     * Closes this transport and releases associated resources. Idempotent.
     */
    void close();

    /**
     * Returns whether this transport is currently open and usable.
     *
     * @return true if open
     */
    boolean isOpen();

    /**
     * Returns whether the inbound stream has reached end-of-data: the peer
     * closed the connection cleanly (or the transport was closed). Once true,
     * all bytes buffered so far are still deliverable, but no more will come —
     * a {@code receiveWithTimeout} call that drains the buffer returns -1
     * immediately instead of waiting out the timeout.
     *
     * <p>Defaults to {@code false} — transports without a distinct end-of-data
     * state (in-memory pairs, WebSocket) treat close as the only terminal.
     *
     * @return true when no further inbound data will arrive
     * @since 0.3.0
     */
    default boolean hasReachedEof() {
        return false;
    }
}
