package ssg.legoflow.service.channel;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Stateful TLS byte filter — the DP/DF form of TLS for byte pipelines
 * (enforce_dpdf R-4). TLS is treated as what it is in this architecture:
 * a <b>data filter</b> — an {@code SSLEngine} wrap/unwrap transform
 * between a byte producer and a byte consumer — not a channel type.
 *
 * <p>Usage, one instance per connection:
 * <ul>
 *   <li>outbound: {@link #encrypt(ByteBuffer)} — queues plaintext, wraps
 *       whatever the engine can currently produce (ciphertext buffers
 *       come back in FIFO wire order — queue them as returned);</li>
 *   <li>inbound: {@link #decrypt(ByteBuffer)} — feeds wire ciphertext,
 *       returns the plaintext produced (possibly empty: the engine is
 *       accumulating a record or driving the handshake);</li>
 *   <li>after construction and after every {@link #decrypt}: call
 *       {@link #drainWrap()} and queue the returned ciphertext —
 *       handshake responses are produced on the inbound side.</li>
 * </ul>
 * The handshake is driven by these calls through the engine's
 * {@code HandshakeStatus} pump ({@code NEED_WRAP} → wrap,
 * {@code NEED_UNWRAP} → unwrap, {@code NEED_TASK} → run the
 * {@code getDelegatedTask()} loop), i.e. by the same read/write events
 * that already drive the connection — no extra mechanism.
 *
 * <p><b>API note (verified against this platform's JDK javadoc):</b>
 * {@code SSLEngineResult.Status} has exactly four constants
 * ({@code OK, BUFFER_UNDERFLOW, BUFFER_OVERFLOW, CLOSED}); the
 * {@code NEED_WRAP}/{@code NEED_UNWRAP}/{@code NEED_TASK} states are
 * {@code HandshakeStatus} values read from
 * {@code SSLEngine#getHandshakeStatus()} or the result object. And
 * {@code FINISHED} appears only in a {@code wrap}/{@code unwrap}
 * result — {@code getHandshakeStatus()} returns
 * {@code NOT_HANDSHAKING} once the handshake is over — so this filter
 * latches completion itself in {@link #handshakeComplete()}.
 *
 * <p><b>Thread discipline:</b> the engine is not thread-safe; every
 * public method is synchronized, so one filter instance may be driven
 * from the selector thread (decrypt) and the caller thread (encrypt)
 * under the service module's single-writer discipline. One instance per
 * connection — engines are not reusable across handshakes.
 *
 * <p><b>Failures:</b> a handshake or record error is latched in
 * {@link #failure()}; subsequent calls throw, and the connection should
 * be torn down (do not hide — the caller surfaces it as a channel
 * error).
 *
 * @since 0.3.0
 */
public final class SslByteFilter {

    /** Initial engine I/O buffer; grown on {@code BUFFER_OVERFLOW}. */
    private static final int IO_BUFFER_SIZE = 16 * 1024;

    private final SSLEngine engine;
    /**
     * Ciphertext accumulated between decrypt calls (records split across
     * reads). Plain arrays, and every engine call gets a fresh
     * position-0 buffer built from them — no position/limit state to
     * confuse the engine across calls.
     */
    private byte[] pendingCipher = new byte[0];
    /** Plaintext queued because it could not be wrapped yet (handshake in flight). */
    private byte[] pendingSend = new byte[0];
    /** Ciphertext produced on the inbound side (handshake responses), FIFO. */
    private final List<ByteBuffer> outQueue = new ArrayList<>();
    /** Scratch slots handed to the engine; grown on overflow. */
    private ByteBuffer[] scratch = {ByteBuffer.allocate(IO_BUFFER_SIZE)};
    private volatile Throwable failure;
    /** Latched when a wrap/unwrap result reports {@code FINISHED}. */
    private volatile boolean done;
    /** Set when the engine consumed the peer's close_notify. */
    private volatile boolean inboundClosed;

    /**
     * Wraps the engine, pins its client/server mode, and arms the
     * handshake state machine. The mode is set explicitly because the
     * SunJSSE provider defaults engines to <b>server</b> mode regardless
     * of which {@code createSSLEngine} overload produced them (per the
     * provider javadoc); on the client side call
     * {@link #drainWrap()} afterwards — it returns the client hello.
     *
     * @param engine     a fresh engine per connection
     * @param clientMode true for the connecting side, false for the
     *                   accepting side
     */
    public SslByteFilter(SSLEngine engine, boolean clientMode) {
        this.engine = engine;
        engine.setUseClientMode(clientMode);
        try {
            engine.beginHandshake();
        } catch (SSLException e) {
            this.failure = e;
        }
        // The engine overflows unless the destination capacity reaches the
        // session buffer sizes — size the scratch up front (16 KiB is
        // below SunJSSE's packet buffer).
        var session = engine.getSession();
        var io = Math.max(IO_BUFFER_SIZE,
                Math.max(session.getPacketBufferSize(), session.getApplicationBufferSize()));
        scratch = new ByteBuffer[]{ByteBuffer.allocate(io)};
    }

    /**
     * Queues plaintext for the wire and wraps whatever the engine can
     * currently produce.
     *
     * @param plaintext application data (a duplicate is consumed; the
     *                  caller's buffer is left untouched)
     * @return the ciphertext buffers produced, in wire order
     */
    public synchronized List<ByteBuffer> encrypt(ByteBuffer plaintext) {
        checkAlive();
        pendingSend = join(pendingSend, plaintext);
        pumpWrap();
        return flushOutQueue();
    }

    /**
     * Unwraps ciphertext from the wire. Partial records are accumulated
     * internally across calls; a peer close_notify leaves the engine
     * inbound-done (no further plaintext will be produced).
     *
     * @param ciphertext the next wire bytes (consumed)
     * @return the plaintext produced so far (possibly empty)
     */
    public synchronized List<ByteBuffer> decrypt(ByteBuffer ciphertext) {
        checkAlive();
        // Fresh position-0 buffer per call: previously accumulated
        // (partial-record) bytes first, then the new wire bytes. The
        // caller's buffer is consumed in full.
        var n = ciphertext.remaining();
        var data = ByteBuffer.allocate(pendingCipher.length + n);
        if (pendingCipher.length > 0) {
            data.put(pendingCipher);
        }
        data.put(ciphertext);
        data.flip();
        var out = new ArrayList<ByteBuffer>();
        try {
        decrypt_loop:
            while (!engine.isInboundDone()) {
                var hs = engine.getHandshakeStatus();
                if (hs == SSLEngineResult.HandshakeStatus.NEED_TASK) {
                    runTasks();
                    if (engine.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.NEED_TASK
                            && engine.getDelegatedTask() == null) {
                        throw new SSLException("Engine stuck in NEED_TASK with no task");
                    }
                    continue;
                }
                if (hs == SSLEngineResult.HandshakeStatus.NEED_WRAP) {
                    pumpWrap();
                    if (engine.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.NEED_WRAP) {
                        // Handshake output exhausted; progress now needs
                        // more peer data — stop, keep the remainder.
                        break decrypt_loop;
                    }
                    continue;
                }
                // NOT_HANDSHAKING / FINISHED / NEED_UNWRAP: consume a record
                if (!data.hasRemaining()) {
                    break decrypt_loop; // nothing completable; wait for more wire bytes
                }
                var r = engine.unwrap(data, nextSlot(out));
                switch (r.getStatus()) {
                    case BUFFER_UNDERFLOW -> {
                        // Record incomplete: keep the pending bytes for
                        // the next call. (Arrow-case `break` exits only
                        // the switch — an unlabeled loop here spins on
                        // the same incomplete data forever.)
                        break decrypt_loop;
                    }
                    case BUFFER_OVERFLOW -> {
                        replaceScratch(engine.getSession().getApplicationBufferSize(), out);
                        continue decrypt_loop;
                    }
                    case CLOSED -> {
                        inboundClosed = true;
                        engine.closeInbound();
                        collect(out);
                        break decrypt_loop;
                    }
                    default -> { // OK
                        checkFinished(r);
                        collect(out);
                        // More records may follow in the same chunk.
                    }
                }
            }
            savePending(data);
            return out;
        } catch (SSLException e) {
            latchFailure(e);
            throw new IllegalStateException("TLS operation failed", e);
        }
    }

    /**
     * Wraps whatever the engine can currently produce: handshake output
     * while one is in flight, queued application data once it is
     * complete. The caller queues the returned buffers, in order.
     *
     * @return the ciphertext buffers, or an empty list
     */
    public synchronized List<ByteBuffer> drainWrap() {
        checkAlive();
        pumpWrap();
        return flushOutQueue();
    }

    /** Moves the queued ciphertext (in wire order) out of the filter. */
    private List<ByteBuffer> flushOutQueue() {
        if (outQueue.isEmpty()) {
            return List.of();
        }
        var out = new ArrayList<ByteBuffer>(outQueue);
        outQueue.clear();
        return out;
    }

    /** True once a wrap/unwrap result reported the handshake finished. */
    public boolean handshakeComplete() {
        return done;
    }

    /** True after the engine consumed the peer's close_notify. */
    public boolean inboundClosed() {
        return inboundClosed;
    }

    /** The latched handshake/record failure, if any. */
    public Throwable failure() {
        return failure;
    }

    /** The wrapped engine (for advanced use / tests). */
    public SSLEngine engine() {
        return engine;
    }

    // --- internals (called with the monitor held) ---

    private static ByteBuffer emptyIn() {
        return ByteBuffer.wrap(new byte[0]);
    }

    private void checkAlive() {
        var f = failure;
        if (f != null) {
            throw new IllegalStateException("TLS filter failed", f);
        }
    }

    private void latchFailure(SSLException e) {
        if (failure == null) {
            failure = e;
        }
    }

    private void checkFinished(SSLEngineResult r) {
        // FINISHED appears only in results, never in getHandshakeStatus().
        if (r.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.FINISHED) {
            done = true;
        }
    }

    private void runTasks() {
        var task = engine.getDelegatedTask();
        while (task != null) {
            task.run();
            task = engine.getDelegatedTask();
        }
    }

    /**
     * Wraps until the engine has nothing more to produce right now:
     * handshake output (empty src, the engine does not consume
     * application data before the handshake is complete) and, once
     * complete, the queued plaintext from {@link #pendingSend}.
     */
    private void pumpWrap() {
        var src = ByteBuffer.wrap(pendingSend);
        var out = outQueue;
        try {
            while (true) {
                var hs = engine.getHandshakeStatus();
                if (hs == SSLEngineResult.HandshakeStatus.NEED_TASK) {
                    runTasks();
                    if (engine.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.NEED_TASK
                            && engine.getDelegatedTask() == null) {
                        throw new SSLException("Engine stuck in NEED_TASK with no task");
                    }
                    continue;
                }
                if (hs == SSLEngineResult.HandshakeStatus.NEED_WRAP) {
                    // Handshake in flight: the engine emits the remaining
                    // flight first and wraps application data only once
                    // the handshake is complete, so always pump with an
                    // empty src (queued data stays in pendingOut).
                    var r = engine.wrap(emptyIn(), nextSlot(out));
                    handleWrap(r, 0, out);
                    if (r.getStatus() != SSLEngineResult.Status.BUFFER_OVERFLOW
                            && r.bytesProduced() == 0
                            && engine.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.NEED_WRAP
                            && engine.getDelegatedTask() == null) {
                        // No handshake output left: progress needs the
                        // peer's flight, which arrives through decrypt.
                        // Spinning would loop forever. (An OVERFLOW means
                        // there IS output — the retry with the grown slot
                        // must happen, so keep looping.)
                        break;
                    }
                    continue;
                }
                // NOT_HANDSHAKING / FINISHED: wrap queued application data.
                if (!src.hasRemaining()) {
                    break;
                }
                var r = engine.wrap(src, nextSlot(out));
                if (r.getStatus() == SSLEngineResult.Status.OK
                        && r.bytesConsumed() == 0 && r.bytesProduced() == 0
                        && src.hasRemaining()) {
                    // An application-data wrap must consume or produce —
                    // a 0/0 OK with data queued would spin this loop
                    // forever. Do not hide it.
                    throw new SSLException(
                            "Engine made no progress wrapping application data");
                }
                handleWrap(r, src.remaining(), out);
            }
        } catch (SSLException e) {
            latchFailure(e);
            throw new IllegalStateException("TLS operation failed", e);
        } finally {
            saveSend(src);
        }
    }

    private void handleWrap(SSLEngineResult r, int inputRemaining, List<ByteBuffer> out)
            throws SSLException {
        switch (r.getStatus()) {
            case BUFFER_OVERFLOW -> {
                replaceScratch(engine.getSession().getPacketBufferSize(), out);
            }
            case CLOSED -> {
                if (inputRemaining > 0) {
                    throw new SSLException(
                            "Engine closed with " + inputRemaining + " bytes of input unprocessed");
                }
                // Closing handshake data (close_notify flush) — keep it.
            }
            default -> { // OK, BUFFER_UNDERFLOW (empty-input wrap: nothing to do)
            }
        }
        checkFinished(r);
        collect(out);
    }

    /** Joins the queued plaintext with the caller's bytes (consumed); the caller's position advances. */
    private static byte[] join(byte[] head, ByteBuffer tail) {
        var n = tail.remaining();
        if (head.length == 0) {
            var out = new byte[n];
            tail.get(out);
            return out;
        }
        var out = new byte[head.length + n];
        System.arraycopy(head, 0, out, 0, head.length);
        tail.get(out, head.length, n);
        return out;
    }

    /** Keeps the engine-consumed remainder of the send buffer for the next call. */
    private void saveSend(ByteBuffer src) {
        var remaining = src.remaining();
        pendingSend = remaining == 0
                ? new byte[0]
                : Arrays.copyOfRange(src.array(), src.position(), src.limit());
    }

    /** Keeps the engine-unconsumed remainder of the read buffer for the next call. */
    private void savePending(ByteBuffer data) {
        var remaining = data.remaining();
        pendingCipher = remaining == 0
                ? new byte[0]
                : Arrays.copyOfRange(data.array(), data.position(), data.limit());
    }

    /**
     * Overflow handling: the engine wrote nothing on the failed call, so
     * flush the slots in order and hand it a single slot of at least the
     * session-required size — retrying against the same undersized slot
     * would overflow again forever.
     */
    private void replaceScratch(int need, List<ByteBuffer> out) {
        collect(out);
        scratch = new ByteBuffer[]{ByteBuffer.allocate(Math.max(IO_BUFFER_SIZE, need))};
    }

    /**
     * Returns a slot with room, flushing fully-consumed slots into
     * {@code out} first. Slots are FIFO: the engine writes into one slot
     * at a time and {@code collect} moves the written bytes (in order)
     * into the result, so wire byte order is preserved.
     */
    private ByteBuffer nextSlot(List<ByteBuffer> out) {
        for (var buf : scratch) {
            if (buf.hasRemaining()) {
                return buf;
            }
        }
        // Every slot is full of written output — flush them all (in
        // order) and reuse the first.
        collect(out);
        return scratch[0];
    }

    /**
     * Moves engine-written output into {@code out}, in slot order. The
     * bytes are <b>copied</b>: the slot is reused for the next engine
     * call, and a live view would show the overwritten bytes (wire
     * corruption).
     */
    private void collect(List<ByteBuffer> out) {
        for (var buf : scratch) {
            if (buf.position() > 0) {
                buf.flip();
                var n = buf.remaining();
                var copy = ByteBuffer.allocate(n); // position 0, limit n
                buf.get(copy.array(), 0, n);
                out.add(copy);
                buf.clear();
            }
        }
    }
}
