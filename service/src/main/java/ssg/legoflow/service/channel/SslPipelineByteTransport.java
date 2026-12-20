package ssg.legoflow.service.channel;

import java.nio.ByteBuffer;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * {@link PipelineByteTransport} with a TLS {@link SslByteFilter} layered
 * on the byte stream — the DP/DF form of TLS for the production pipeline
 * (enforce_dpdf R-4). The ring buffer holds <b>plaintext</b>; the
 * filter converts at the edges:
 * <ul>
 *   <li>{@link #send} wraps plaintext before enqueueing (the selector
 *       thread writes ciphertext, exactly as the plain transport does —
 *       the D-4 FIFO discipline and the D-12 flush contract are
 *       inherited unchanged);</li>
 *   <li>{@link #onRead} unwraps the channel ciphertext before the bytes
 *       enter the ring, and queues any handshake output the engine
 *       produced on the inbound side.</li>
 * </ul>
 *
 * <p>Handshake completion is observed asynchronously on the selector
 * thread; {@link #handshakeComplete()} reports it, and a blocked
 * {@link #receiveWithTimeout} is woken when it flips (a reader parked
 * before the handshake finished gets a false positive, re-checks, and
 * sees the completed flag — the same wake discipline as
 * {@link PipelineByteTransport#markEof()}).
 *
 * <p>One instance per connection, one filter (engine) per connection.
 *
 * @since 0.3.0
 */
public final class SslPipelineByteTransport extends PipelineByteTransport {

    private final SslByteFilter filter;
    /** Latched on the selector thread when the handshake completes. */
    private final AtomicBoolean handshakeDone = new AtomicBoolean(false);
    /** Wakes a caller parked in {@link #flushHandshake}. */
    private final Semaphore handshakeReady = new Semaphore(0);

    public SslPipelineByteTransport(DataChannel channel, SslByteFilter filter) {
        super(channel);
        this.filter = filter;
    }

    /** The TLS filter (handshake status, failure). */
    public SslByteFilter filter() {
        return filter;
    }

    /** True once the handshake has completed on the wire. */
    public boolean handshakeComplete() {
        return handshakeDone.get();
    }

    /**
     * Called by the pipeline when data arrives from the channel
     * (ciphertext). Unwraps into the plaintext ring and queues the
     * engine's handshake output.
     */
    @Override
    public void onRead(DataChannel ch, ByteBuffer data) {
        if (!isOpen()) return;
        var plaintext = filter.decrypt(data);
        boolean delivered = false;
        for (var buf : plaintext) {
            if (buf.hasRemaining()) {
                add(buf);
                delivered = true;
            }
        }
        if (delivered) {
            wakeReader();
        }
        for (var buf : filter.drainWrap()) {
            if (buf.hasRemaining()) {
                super.send(buf); // queues + arms OP_WRITE (D-7)
            }
        }
        observeHandshake();
        var failure = filter.failure();
        if (failure != null) {
            // Do not hide: surface it to the pipeline (the handler's
            // onError path tears the connection down) after latching
            // EOF so a parked reader fails fast.
            markEof();
            close();
            throw new java.lang.RuntimeException("TLS failure", failure);
        }
    }

    /**
     * Wraps plaintext and enqueues the ciphertext (the filter returns
     * the record buffers in wire order — they are queued as returned,
     * preserving the D-4 FIFO discipline). Throws if the handshake is
     * not complete (the service gates connects on
     * {@link #handshakeComplete()}; an early send is a programming
     * error, not a condition to hide).
     */
    @Override
    public void send(ByteBuffer data) {
        if (!handshakeDone.get()) {
            throw new IllegalStateException(
                    "TLS transport: send before handshake completion");
        }
        var ciphertext = filter.encrypt(data);
        for (var buf : ciphertext) {
            if (buf.hasRemaining()) {
                super.send(buf); // enqueue the ciphertext, wake the selector
            }
        }
        observeHandshake();
        var failure = filter.failure();
        if (failure != null) {
            // Do not hide: latch EOF, tear the connection down, surface
            // the error (a wrap failure means the engine is broken).
            markEof();
            close();
            throw new RuntimeException("TLS failure", failure);
        }
    }

    /**
     * Queues handshake output produced before the handshake gate opens
     * — the client hello, from {@code filter.drainWrap()} right after
     * construction. Application data goes through {@link #send} (gated);
     * the handshake flight itself has to get onto the wire, and this is
     * that path.
     */
    public void sendHandshakeOutput(ByteBuffer ciphertext) {
        super.send(ciphertext);
    }

    /**
     * Blocks until the handshake completes on the wire: the engine has
     * reached FINISHED, so the peer's flight was received, decrypted,
     * and validated (a wrong-protocol or MITM peer cannot reach this
     * state — the detector the connect gate exists to provide).
     *
     * <p>The handshake tail still queued for the socket (the client's
     * TLS 1.3 {@code Finished}, produced by the final {@code wrap}
     * inside the last {@code onRead} — see {@link #onRead}'s ordering:
     * {@code drainWrap} queues the ciphertext, THEN
     * {@link #observeHandshake} latches) is deliberately NOT drained
     * here. A drain wait gates the connect on the selector's write-task
     * pickup latency — a 1 ms budget lost that race under full-graph
     * CI load and failed the connect with "TLS handshake failed" while
     * the engine was healthy and the transfer would have completed (CI
     * run 130773133753, reproduced 8×/55 under 17 CPU hogs). The
     * queued tail is safe without the wait: it is written in FIFO order
     * ahead of any application data (D-4), and the D-12
     * flush-before-close drains whatever remains at teardown.
     *
     * @param timeout maximum time to wait for the handshake to complete
     * @param unit    time unit of the timeout argument
     * @return true if the handshake completed; false if a TLS failure
     *         was recorded ({@link SslByteFilter#failure()}) or the
     *         budget expired (a peer that connects but never completes
     *         the handshake)
     */
    public boolean flushHandshake(long timeout, TimeUnit unit) {
        long deadline = System.currentTimeMillis() + unit.toMillis(timeout);
        while (!handshakeDone.get()) {
            var failure = filter.failure();
            if (failure != null) {
                return false;
            }
            long remainingMs = deadline - System.currentTimeMillis();
            if (remainingMs <= 0) {
                return false;
            }
            try {
                if (!handshakeReady.tryAcquire(1, remainingMs, TimeUnit.MILLISECONDS)) {
                    return false;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }

    /**
     * The parent waits on the plaintext ring; a reader parked before
     * the handshake completes must not wait out the full timeout when
     * the handshake flips — so the flip wakes the reader (a false
     * positive that the parent's loop handles: it re-checks and
     * returns promptly).
     */
    @Override
    public int receiveWithTimeout(ByteBuffer buffer, long timeout, TimeUnit unit) {
        observeHandshake();
        return super.receiveWithTimeout(buffer, timeout, unit);
    }

    /**
     * The idle-drain path runs the parent's fetch + wait-section loop —
     * observe the handshake first, same as the receiveWithTimeout override
     * (a reader parked before the flip must see it on entry, and the flip
     * itself wakes the parent's wait section via the onRead append).
     */
    @Override
    public int receiveUntilIdle(ByteBuffer dst, long idleMs, long timeout, TimeUnit unit) {
        observeHandshake();
        return super.receiveUntilIdle(dst, idleMs, timeout, unit);
    }

    private void observeHandshake() {
        if (!handshakeDone.get() && filter.handshakeComplete()) {
            if (handshakeDone.compareAndSet(false, true)) {
                // Wake a reader parked in receiveWithTimeout (false
                // positive → re-check → return) and a caller parked in
                // flushHandshake.
                wakeReader();
                handshakeReady.release(1);
            }
        }
    }
}
