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
     * Receives raw bytes, filling {@code dst} until a quiet gap, the overall
     * timeout, or the buffer limit — whichever comes first.
     *
     * <p>For line/framed protocol readers: a reply that arrives in several
     * chunks costs one wait per chunk with {@link #receiveWithTimeout}
     * (each short read returns to the reader, which re-enters the wait
     * section). This method returns only when the inbound has been quiet
     * for {@code idleMs} (after the first byte), so a complete line is
     * usually delivered in a single call. The quiet-gap cost is the price
     * of the detection: a reader pays up to one {@code idleMs} of perceived
     * latency per logical unit (1–5 ms on loopback).
     *
     * <p><b>Contract:</b>
     * <ul>
     *   <li>Waits for the FIRST byte up to the full {@code timeout} (the
     *       idle gate paces delivery, not first-byte latency).</li>
     *   <li>After the first byte, keeps fetching as long as bytes keep
     *       arriving within {@code idleMs} of the previous batch; stops at
     *       the first quiet gap of {@code idleMs}.</li>
     *   <li>{@code idleMs == 0} degenerates to a single short read: one
     *       first-byte wait, then returns whatever that first batch was.</li>
     *   <li>Returns the total bytes copied into {@code dst} (≥ 0), or -1
     *       when NOTHING arrived and the transport is closed or the
     *       overall timeout expired — {@link #isOpen()} distinguishes the
     *       two, exactly as for {@link #receiveWithTimeout}. Bytes delivered
     *       before an EOF are always returned, never -1.</li>
     * </ul>
     *
     * <p>The default layers over {@link #receiveWithTimeout} and works on
     * every transport; {@code PipelineByteTransport} overrides it with the
     * ring-native shape (direct {@code fetch} + the wait section).
     *
     * <p><b>Idle-gate requirement:</b> the gate is only as tight as the
     * transport's {@link #receiveWithTimeout} honors the requested slice.
     * A transport whose read blocks for a FIXED bound regardless of the
     * slice (a blocking socket read on a fixed {@code SO_TIMEOUT}) makes
     * each continuation wait cost that bound instead of {@code idleMs},
     * and one call can take up to TWO of the caller's per-call budgets
     * (first-byte wait + continuation) — a caller enforcing its own
     * deadline between calls loses that enforcement on a delivered-byte
     * return (the check runs only on non-delivery). opt_2 P1-5 measured
     * exactly this on the socket-branch IMAP reader (1 ms gate on a 5 s
     * {@code SO_TIMEOUT} read: ~1 ms/fetch became ~1 s/fetch, then a
     * hang) and rejected the reader opt-in while retaining this facility
     * for slice-honoring transports (doc/plans/opt_2/WIP.md O2-13).
     *
     * @param dst     the buffer to fill
     * @param idleMs  quiet gap that ends the read, in milliseconds (0 = no continuation wait)
     * @param timeout overall budget for the call
     * @param unit    unit of {@code timeout}
     * @return bytes copied, or -1 (nothing arrived; closed or budget exhausted)
     * @since 0.3.0
     */
    default int receiveUntilIdle(ByteBuffer dst, long idleMs, long timeout, TimeUnit unit) {
        long deadlineMs = System.currentTimeMillis() + unit.toMillis(timeout);
        int total = 0;
        while (dst.hasRemaining()) {
            long remainingMs = deadlineMs - System.currentTimeMillis();
            if (remainingMs <= 0) break;
            // First-byte wait runs the FULL budget; the idle gate applies
            // only after delivery has started.
            long sliceMs = total > 0 ? Math.min(idleMs, remainingMs) : remainingMs;
            int n = receiveWithTimeout(dst, sliceMs, TimeUnit.MILLISECONDS);
            if (n > 0) {
                total += n;
                continue;
            }
            // -1: the slice expired quiet (idle gap), the budget expired,
            // or the transport closed — in all three the inbound is empty
            // (a close drains whatever was queued before returning -1).
            return total > 0 ? total : -1;
        }
        return total; // dst filled
    }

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
