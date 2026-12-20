package ssg.legoflow.service.channel;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ssg.legoflow.service.util.BufferPool;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.util.ArrayDeque;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;

/**
 * {@link ByteTransport} implementation backed by a {@link DataChannel} in the service pipeline.
 *
 * <p>This is the production transport. It owns <b>no sockets</b>: the channel is created,
 * registered, and driven by the {@code SelectableChannelManager} selector thread, and this
 * class only moves bytes between that channel and the protocol core.
 *
 * <p>Inbound buffer (growable, see {@link #add}): one writer ({@link #onRead}),
 * one reader ({@link #receiveWithTimeout}). The SPSC handoff (opt_2 P0-3) is a
 * volatile {@code ready} flag plus a {@link LockSupport} unpark of the reader
 * thread — no AQS: the reader parks in the wait section, the writer wakes it
 * on every append, and the reader drains the whole ring per wake, so a burst
 * of fires within one select cycle costs one release.
 * <p>Outbound queue: {@link #send} enqueues and wakes the selector for OP_WRITE; the actual
 * write happens in {@link #onWrite} — never write the channel from the calling thread.
 *
 * <p><b>Single-writer discipline:</b> the manager may dispatch concurrent {@code fireWrite}
 * events (one task per writable event), so {@link #onWrite} drains under a lock and a
 * partially written buffer is re-inserted at the <b>head</b> of the queue. Both guarantees
 * keep the on-the-wire byte stream exactly FIFO even when drains overlap and the socket
 * accepts only part of a buffer.
 *
 * <p>One instance per connection.
 *
 * @since 0.2.0
 */
public class PipelineByteTransport implements ByteTransport {

    private static final Logger LOG = LoggerFactory.getLogger(PipelineByteTransport.class);
    /** Default initial inbound ring; grows as bursts demand (see
     *  {@link #add}). Sized for the worst-case burst of the heaviest
     *  consumer (the SSH 2×32 KB handoff). Protocols whose bursts are
     *  smaller pay no penalty — pass a protocol-sized initial ring to
     *  {@link #PipelineByteTransport(DataChannel, int)}: the ring grows
     *  on demand either way, so the smaller start only saves the
     *  pre-allocation multiplied by thousands of short-lived
     *  connections (64 KB × ~3000 one-shot DNS connections on a 1 g CI
     *  test worker — run 136373492986). */
    public static final int BUFFER_SIZE = 65536;
    /** Growth cap: one SSH connection-layer window (2 MB) plus headroom.
     *  A burst past this means a stalled or abusive peer, not a workload. */
    private static final int MAX_INBOUND = 4 * 1024 * 1024;
    /** Max park slice in the wait section (P0-3): bounds how long an
     *  interrupted reader stays parked before observing the interrupt
     *  (the old Semaphore wait returned on interrupt immediately). */
    private static final long PARK_SLICE_NS = 10_000_000; // 10 ms

    private final DataChannel channel;

    // Inbound buffer (growable, contiguous): data is buffer[start, start+count).
    // One writer ({@link #onRead}/{@link #add}), one reader ({@link #fetch}).
    // Both run under the monitor, so the layout is plain.
    private byte[] buffer;
    private int start;
    private volatile int count;
    /** Latched at end-of-data (peer closed cleanly, or {@link #close()}).
     *  Buffered bytes stay deliverable until drained; afterwards receives
     *  return -1 immediately instead of burning the timeout. */
    private final AtomicBoolean eof = new AtomicBoolean(false);
    // Inbound handoff (opt_2 P0-3): the AQS Semaphore this replaced was a
    // park/unpair + permit bookkeeping on every wait round (the inbound
    // handoff cost measured in the opt_2 B-1 ledger). The SPSC discipline
    // is already the ring's contract (one writer via onRead, one reader),
    // so the signaling shrinks to a flag + LockSupport.unpark(thread).
    /** Park blocker for the inbound handoff: per-instance, so thread
     *  dumps name this transport for a parked reader (a shared static
     *  blocker would label every connection's reader alike). */
    private final Object readWake = new Object();
    /** The reader thread, published by the reader before it parks. The
     *  writer unparks it (LockSupport has no unpark-by-blocker — the
     *  wake targets a thread). Stable in practice: one protocol virtual
     *  thread per connection for the transport's lifetime; even a
     *  replaced reference cannot stall the reader, because the wait
     *  section re-checks the ring every park slice (see
     *  {@link #waitForData}). */
    private volatile Thread readerThread;
    /** Inbound data (or EOF/close state) has landed since the reader's
     *  last pre-park clear. The writer sets it on every append; the
     *  reader clears it right before parking. A writer racing ahead of
     *  the reader's unpark-before-park edge still grants the park
     *  permit (LockSupport semantics) and the park returns immediately —
     *  and the reader's post-wake re-check trusts the ring as well,
     *  because the pre-park clear can erase a writer's flag write (see
     *  {@link #waitForData}). */
    private volatile boolean ready;

    // Outbound queue — guarded by writeLock; head-ordered FIFO.
    private final Object writeLock = new Object();
    private final ArrayDeque<ByteBuffer> outboundQueue = new ArrayDeque<>();
    private final AtomicBoolean open = new AtomicBoolean(true);
    /** Wakes {@link #flush} when the outbound queue finishes draining
     *  (or the transport is closed while a flusher is parked). */
    private final Semaphore drained = new Semaphore(0);
    /** Every byte sent so far has been handed to the socket (queue empty
     *  after a full drain — or nothing was ever sent). Written under
     *  {@code writeLock}; NOT touched by {@link #close()}, which clears
     *  the queue — so "empty because close() discarded it" stays false. */
    private volatile boolean allOnWire = true;

    public PipelineByteTransport(DataChannel channel) {
        this(channel, BUFFER_SIZE);
    }

    /**
     * Creates a transport with a protocol-sized initial inbound ring.
     *
     * <p>The growth semantics of {@link #add} are unchanged: a burst past
     * the initial ring doubles it (up to {@link #MAX_INBOUND}). The
     * initial size only sets the PRE-ALLOCATION — right-size it to the
     * protocol's actual burst when the transport is short-lived and
     * numerous (one-shot connections), so the ×N-connections churn fits
     * a capped CI test worker (the 64 KB default × ~3000 DNS one-shot
     * connections OOMed the 1 g worker of run 136373492986; DNS carries
     * a ~60 B query and a ≤1.5 KB response and starts at 4 KB).
     *
     * @param channel             the channel this transport serves
     * @param initialRingCapacity initial inbound ring size in bytes,
     *                            {@code 1}..{@link #MAX_INBOUND}
     */
    public PipelineByteTransport(DataChannel channel, int initialRingCapacity) {
        if (initialRingCapacity < 1 || initialRingCapacity > MAX_INBOUND) {
            throw new IllegalArgumentException(
                    "initialRingCapacity must be 1.." + MAX_INBOUND + " bytes: "
                            + initialRingCapacity);
        }
        this.channel = channel;
        this.buffer = new byte[initialRingCapacity];
    }

    /** Called by the pipeline when data arrives from the channel. */
    public void onRead(DataChannel ch, ByteBuffer data) {
        if (!open.get()) return;
        int n = data == null ? 0 : data.remaining();
        add(data);
        if (n > 0) wakeReader();
    }

    /**
     * Appends all remaining bytes of {@code src}. Grows the buffer (double,
     * compacting first) when the burst does not fit — a protocol consumer
     * that is briefly busy (e.g. SSH's per-command pipe handoff) must not
     * lose wire bytes: the selector keeps reading while the protocol thread
     * is blocked, and a fixed 64 KB ring overflowed on a 2×32 KB SSH burst
     * (silent drop → crypto desync → dead connection). Only a burst past
     * the {@link #MAX_INBOUND} cap is dropped, with a loud warning.
     *
     * @return the number of bytes appended (all of them, unless at the cap)
     */
    public synchronized int add(ByteBuffer src) {
        int n = src.remaining();
        if (n == 0) return 0;

        if (count + n > MAX_INBOUND) {
            LOG.warn("Inbound buffer cap exceeded: {} + {} > {} — dropping {} bytes",
                    count, n, MAX_INBOUND, n);
            return 0;
        }
        if (start + n > buffer.length - count) {
            // Not enough room at the tail: compact to the front, then grow.
            if (start > 0) {
                System.arraycopy(buffer, start, buffer, 0, count);
                start = 0;
            }
            if (n > buffer.length - count) {
                int newLen = buffer.length;
                while (newLen < count + n) {
                    newLen *= 2;
                }
                buffer = java.util.Arrays.copyOf(buffer, newLen);
            }
        }
        src.get(buffer, start + count, n);
        count += n;
        return n;
    }

    /**
     * Reads up to {@code dst.remaining()} bytes into {@code dst}.
     *
     * @return the number of bytes read
     */
    public synchronized int fetch(ByteBuffer dst) {
        if (count == 0) return 0;
        int n = Math.min(count, dst.remaining());
        dst.put(buffer, start, n);
        start += n;
        count -= n;
        if (count == 0) {
            start = 0; // fully drained — reset for the next add
        } else if (start > buffer.length / 2) {
            // Reclaim the front half so growth stays infrequent.
            System.arraycopy(buffer, start, buffer, 0, count);
            start = 0;
        }
        return n;
    }

    public int peek() {
        return count;
    }

    /** Called by the pipeline when the channel is writable. */
    public void onWrite(DataChannel ch) {
        synchronized (writeLock) {
            if (!open.get()) return;
            ByteBuffer buf = outboundQueue.pollFirst();
            while (buf != null) {
                if (buf.hasRemaining()) {
                    try {
                        channel.write(buf);
                    } catch (IOException e) {
                        LOG.warn("Outbound flush failed", e);
                        // The checked-out copy never completed its drain —
                        // return the pooled array BEFORE close() clears the
                        // queue (close() releases only what is queued).
                        if (buf.capacity() > 0) {
                            BufferPool.returnBuffer(buf);
                        }
                        close();
                        return;
                    }
                    if (buf.hasRemaining()) {
                        // Partial write — the socket accepted only part of the buffer.
                        // Re-insert at the HEAD so the next drain continues this buffer
                        // before anything queued behind it (FIFO byte order on the wire).
                        outboundQueue.addFirst(buf);
                        allOnWire = false;
                        break;
                    }
                }
                // The buffer's last byte has been handed to the socket (or
                // it was an empty marker) — the send-copy has served its
                // purpose; return the pooled array (P1-4).
                if (buf.capacity() > 0) {
                    BufferPool.returnBuffer(buf);
                }
                buf = outboundQueue.pollFirst();
            }
            if (outboundQueue.isEmpty()) {
                // Every queued byte has been handed to the socket — record
                // it (the flush-before-close contract, WIP D-12) and wake a
                // parked flusher.
                allOnWire = true;
                drained.release();
            } else {
                allOnWire = false;
            }
            registerOps();
        }
    }

    private void registerOps() {
        var key = channel.getSelectionKey();
        if (key == null) return;
        try {
            int ops = SelectionKey.OP_READ;
            int prev;
            boolean hasPending;
            // The queue-state check and the interest-set write MUST be atomic
            // under writeLock (enforce_dpdf Phase 10, PostgreSQL E2E): the
            // protocol thread arms OP_WRITE after each enqueue, the drain
            // thread removes it after each empty drain. With the check and
            // the write split across the lock, a drain whose check saw an
            // empty queue could still land its interestOps(OP_READ) AFTER
            // the protocol thread re-armed OP_WRITE for bytes queued in
            // between — stranding those bytes: no OP_WRITE armed, no wakeup
            // sent, nothing re-arms until the next send (observed: a stranded
            // ReadyForQuery stalled a PostgreSQL exchange for the full read
            // budget and then desynced the stream). Under the lock, a
            // removal only ever reflects a queue that was empty AT THE
            // MOMENT of the write, and any later enqueue re-arms (and
            // edge-wakes) in its own atomic section; a persistently armed
            // OP_WRITE is selected immediately (a TCP socket is always
            // writable), so the next select() iteration drains it.
            synchronized (writeLock) {
                hasPending = !outboundQueue.isEmpty();
                if (hasPending) ops |= SelectionKey.OP_WRITE;
                prev = key.interestOps();
                key.interestOps(ops);
            }
            if ((prev & SelectionKey.OP_WRITE) == 0
                    && (ops & SelectionKey.OP_WRITE) != 0) {
                // OP_WRITE interest just armed. A select() blocked in another
                // thread does NOT notice an interest-set change on its own —
                // it would sit out the full select timeout (observed: ~50 ms
                // added to every exchange round trip). Wake the selector so
                // the flush is dispatched immediately (the class contract:
                // send() "enqueues and wakes the selector for OP_WRITE").
                key.selector().wakeup();
            }
        } catch (Exception e) {
            LOG.debug("Failed to update interest ops", e);
        }
    }

    @Override
    public void send(ByteBuffer data) {
        if (!open.get()) return;
        // Copy at enqueue time: the drain happens LATER, on the selector's
        // write event, in another thread — a queued view of the caller's
        // array (duplicate() is still a view of the same array) holds
        // whatever the array contains AT DRAIN TIME, not at send time.
        // Stream-based protocol cores write through a BufferedOutputStream
        // whose 8 KB working buffer is re-filled on every flush, so a batch
        // of messages enqueued back to back all alias one array: the drain
        // writes near-identical copies of the last flush (enforce_dpdf
        // Phase 10, PostgreSQL: a startup batch R/S×7/K/Z drained as
        // Z-duplicates — the AuthenticationOk view's 'R' type byte had
        // become 'S' by drain time; InMemoryByteTransport.send copies for
        // exactly this reason). The copy also preserves the old consume
        // contract: the caller's position advances to the limit.
        int n = data.remaining();
        // P1-4: the copy's backing array comes from BufferPool — steady-
        // state send traffic allocates nothing. The buffer is returned in
        // onWrite after its LAST byte has been handed to the socket (a
        // partial write keeps it checked out — the head-requeue tracks the
        // live buffer) and in close() for whatever the queue still holds.
        // Copies above BufferPool.MAX_POOLABLE_CAPACITY allocate directly
        // (the shared pool must not park large buffers); the pool never
        // blocks, so exhaustion falls back to a fresh allocation per the
        // doc's risk note.
        ByteBuffer copy;
        if (n <= BufferPool.MAX_POOLABLE_CAPACITY) {
            copy = BufferPool.getBuffer(n); // n == 0: the pool's empty-buffer case
            if (copy.capacity() > n) copy.limit(n);
        } else {
            copy = ByteBuffer.allocate(n);
        }
        // JDK 25 has no ByteBuffer.get(ByteBuffer) transfer — copy via
        // put (reads from data's position; the caller's position advances
        // to the limit, as the old get(byte[]) copy did).
        copy.put(data);
        copy.flip(); // position 0, limit n — ready for the drain
        synchronized (writeLock) {
            outboundQueue.addLast(copy);
            allOnWire = false;
        }
        registerOps();
    }

    @Override
    public int receiveWithTimeout(ByteBuffer buffer, long timeout, TimeUnit unit) {
        if (!open.get()) {
            // Closed: the writer's final onRead can land bytes AFTER the
            // close flips `open` (a writer's last loop iteration + the
            // close in its finally — the SPSC handoff's last round).
            // close() latches eof, so those bytes are FINAL data — drain
            // them before the -1 (the eof contract: buffered bytes stay
            // deliverable until drained; the in-loop exit returns -1 only
            // with an empty ring, and receiveUntilIdle drains the same
            // tail). An entry -1 reads as clean EOF and silently
            // discards the tail (run 136648972422: the 100k-iteration
            // lockstep's final chunk, one 1024-byte short).
            int n = fetch(buffer);
            return n > 0 ? n : -1;
        }

        long deadline = System.currentTimeMillis() + unit.toMillis(timeout);
        int fetched = 0;

        while (buffer.hasRemaining()) {
            long remainingMs = deadline - System.currentTimeMillis();
            if (remainingMs <= 0) return fetched > 0 ? fetched : -1;

            // Fast path: data already in buffer
            if (peek() >= buffer.remaining()) {
                int n = fetch(buffer);
                fetched += n;
                if (n == 0) break;
                continue;
            }

            // Short read — socket semantics: this call already delivered bytes
            // and the ring is now drained, so return what we have. The caller
            // (e.g. BufferedReader) invokes read() again; that call blocks
            // while the ring is empty. Waiting here until the requested buffer
            // FILLS would stall line-based protocols on a persistent
            // connection (an FTP reply line costs the full soTimeout per
            // readLine) — Socket.read() returns as soon as data is available,
            // and this mirrors it.
            if (fetched > 0 && count == 0) return fetched;

            // End of data with the buffer drained: true EOF, return immediately
            // (a peer that closed after sending must not cost the full timeout —
            // observed with DNS-over-TCP, where the server closes right after
            // the response and the reader would otherwise wait out the deadline
            // before seeing the -1).
            if (count == 0 && eof.get()) return fetched > 0 ? fetched : -1;

            // Wait for more data (P0-3: flag + bounded park, no AQS)
            if (!waitForData(remainingMs)) {
                return fetched > 0 ? fetched : -1; // budget exhausted or interrupt
            }

            // Data (or EOF state) landed — fetch it
            int n = fetch(buffer);
            fetched += n;
            if (n == 0) continue; // false positive — re-check and retry
        }

        return fetched;
    }

    /**
     * Ring-native idle-drain receive (opt_2 P1-5): fetch directly from the
     * ring and wait through the wait section between batches — one call
     * per logical line instead of one per chunk. Same contract as
     * {@link ByteTransport#receiveUntilIdle}; this override skips the
     * {@link #receiveWithTimeout} loop bookkeeping per continuation batch
     * (its short-read return + reader re-entry is exactly what the idle
     * gate collapses). The idle gate itself is the wait section with a
     * bounded budget: {@code waitForData} parks in bounded slices and
     * returns false when the budget expires or the thread is interrupted
     * (interrupt flag preserved — the read then returns what it delivered,
     * matching the SPI's -1/total contract).
     */
    @Override
    public int receiveUntilIdle(ByteBuffer dst, long idleMs, long timeout, TimeUnit unit) {
        long deadlineMs = System.currentTimeMillis() + unit.toMillis(timeout);
        int total = 0;
        while (dst.hasRemaining()) {
            long remainingMs = deadlineMs - System.currentTimeMillis();
            if (remainingMs <= 0) break;
            int n = fetch(dst);
            if (n > 0) {
                total += n;
                continue;
            }
            // Ring empty: first-byte wait runs the full budget, then the
            // idle gate ends the read at the first quiet gap.
            long sliceMs = total > 0 ? Math.min(idleMs, remainingMs) : remainingMs;
            if (sliceMs <= 0) {
                return total > 0 ? total : -1; // idleMs == 0 — single short read
            }
            if (!waitForData(sliceMs)) {
                return total > 0 ? total : -1; // budget exhausted or interrupt
            }
            if (eof.get() || !open.get()) {
                // End of data: deliver whatever landed with the EOF, then
                // stop (no more will come).
                int tail = fetch(dst);
                if (tail > 0) total += tail;
                return total > 0 ? total : -1;
            }
            // Data landed — the loop fetches it
        }
        return total; // dst filled
    }

    /**
     * The wait section of {@link #receiveWithTimeout}: parks until inbound
     * data, EOF, or close lands, or the budget expires.
     *
     * <p>SPSC discipline: the single writer (selector thread:
     * {@link #onRead}/{@link #markEof}/{@link #close()}) releases the reader
     * through {@link #wakeReader()}; the single reader (this protocol thread)
     * publishes itself in {@link #readerThread} and is the only thread ever
     * parked under {@link #readWake}. The wake is <b>unconditional</b> — a
     * false→true guard on the writer races with the reader's pre-park clear
     * and can drop the last wake of a cycle; the consumer-side batching
     * instead comes from draining the whole ring per wake (the extra wakes
     * in a burst grant the same single park permit and are no-ops). The
     * post-wake re-check trusts the ring, not the flag alone: the reader's
     * pre-park clear can erase a writer's flag write (append → flag →
     * unpark vs clear → park interleaving) before the writer's unpark lands
     * — the data is in the ring either way, and a stale {@code readerThread}
     * (a replaced reader) costs at most one park slice.
     *
     * <p>Parks in bounded slices so an INTERRUPTED reader exits within one
     * slice instead of the full budget (the old
     * {@code Semaphore.tryAcquire} returned on interrupt; {@code LockSupport}
     * park does not, so the flag is checked slice by slice).
     *
     * @param timeoutMs budget for the wait (the caller's remaining deadline)
     * @return true once the caller should fetch or re-check its exit
     *         conditions; false when the budget expired or the thread was
     *         interrupted (interrupt flag preserved — the old contract)
     */
    protected boolean waitForData(long timeoutMs) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        readerThread = Thread.currentThread(); // publish before the first park
        while (true) {
            if (!open.get() || eof.get()) return true;
            long remainingNs = deadline - System.nanoTime();
            if (remainingNs <= 0) return false;
            ready = false; // pre-park clear — the writer's wake of this cycle
                           // lands the permit either before the park (returns
                           // immediately) or after (wakes it): no lost wake
            LockSupport.parkNanos(readWake,
                    Math.min(remainingNs, PARK_SLICE_NS));
            if (Thread.currentThread().isInterrupted()) {
                Thread.currentThread().interrupt(); // preserve (contract)
                return false;
            }
            if (ready || count > 0 || !open.get() || eof.get()) return true;
            // otherwise: spurious or budget-expired wake — re-check, re-park
        }
    }

    /**
     * Inbound handoff wake: set the flag and release the reader's park
     * permit. Called from the single-writer paths (selector thread:
     * {@link #onRead}) and the EOF/close latches; the TLS subclass calls it
     * on the handshake flip (a false positive the reader's loop handles —
     * it re-checks and returns promptly).
     *
     * <p>Protected so the TLS/MQTT subclasses and the handoff benchmarks
     * drive the exact production wait section.
     */
    protected void wakeReader() {
        ready = true;
        var reader = readerThread;
        if (reader != null) {
            LockSupport.unpark(reader);
        }
    }

    /**
     * Blocks until every queued byte has been handed to the socket (the
     * outbound queue fully drained by {@link #onWrite}), or the timeout
     * expires.
     *
     * <p>{@link #send} is enqueue-only — the selector thread performs the
     * actual write asynchronously. A caller that closes the connection
     * right after its final write (DNS-over-TCP: the server answers, then
     * closes the one-shot connection) MUST flush first: {@link #close()}
     * clears the queue, so closing with bytes still queued silently
     * discards the peer's last message (observed: the DNS TCP-fallback
     * client receiving a bare EOF instead of the untruncated answer).
     *
     * @param timeout maximum time to wait for the drain
     * @param unit    time unit of the timeout argument
     * @return {@code true} if every byte sent so far has been handed to
     *         the socket — queue empty after a full drain, or nothing was
     *         ever sent; a peer close landing between the last drain and
     *         this check (the benign one-shot teardown: the client read
     *         the full response, then closed) is still a success;
     *         {@code false} on timeout, or if the transport was closed
     *         with bytes still queued (they were discarded)
     */
    public boolean flush(long timeout, TimeUnit unit) {
        long deadline = System.currentTimeMillis() + unit.toMillis(timeout);
        while (true) {
            synchronized (writeLock) {
                if (outboundQueue.isEmpty()) {
                    return allOnWire;
                }
            }
            if (!open.get()) {
                return false; // closed with bytes still queued — discarded
            }
            long remainingMs = deadline - System.currentTimeMillis();
            if (remainingMs <= 0) {
                return false;
            }
            try {
                if (!drained.tryAcquire(1, remainingMs, TimeUnit.MILLISECONDS)) {
                    return false;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    /**
     * Latches end-of-data: the peer closed the connection cleanly, so no
     * further inbound bytes will arrive. Bytes already in the inbound buffer
     * stay deliverable; once drained, {@link #receiveWithTimeout} returns -1
     * immediately instead of waiting out the timeout. Wakes a reader parked
     * in the wait section so it can finish promptly.
     *
     * <p>Call this from the channel handler's disconnect/error path for
     * protocols where a peer-initiated close is a normal exchange terminator
     * (e.g. DNS-over-TCP: one request/response per connection, server closes
     * after the response). For protocols where a mid-stream close is a defect,
     * keep calling {@link #close()} — which also latches EOF, so a reader
     * blocked on a dead transport fails fast on the next call instead of
     * burning its deadline.
     *
     * @since 0.3.0
     */
    public void markEof() {
        if (eof.compareAndSet(false, true)) {
            // Wake a reader parked in waitForData: it re-checks and returns
            // -1 at the eof check in receiveWithTimeout.
            wakeReader();
        }
    }

    @Override
    public boolean hasReachedEof() {
        return eof.get();
    }

    @Override
    public void close() {
        if (!open.compareAndSet(true, false)) return;
        eof.set(true);
        wakeReader(); // wake a reader parked in waitForData
        synchronized (writeLock) {
            // P1-4: the queued send-copies are discarded here — return the
            // pooled arrays as they come off the queue (close() throws
            // away unflushed bytes, so the buffers have served their last
            // purpose; the pool's size guard discards any directly
            // allocated large buffer).
            var buf = outboundQueue.pollFirst();
            while (buf != null) {
                if (buf.capacity() > 0) {
                    BufferPool.returnBuffer(buf);
                }
                buf = outboundQueue.pollFirst();
            }
        }
        drained.release(); // wake a flusher parked in flush — it sees closed
        try {
            channel.close();
        } catch (IOException e) {
            LOG.debug("Error closing channel", e);
        }
    }

    @Override
    public boolean isOpen() {
        return open.get() && channel.isOpen();
    }

    public DataChannel getChannel() {
        return channel;
    }

    /**
     * Returns the number of buffers currently queued for outbound write.
     * Used by tests to verify enqueue-only behavior and by integration tests
     * to poll until the transport has drained its queue.
     */
    public int getOutboundQueueSize() {
        synchronized (writeLock) {
            return outboundQueue.size();
        }
    }

    /** Exposed for testing — dequeues the first buffer from the outbound queue. */
    public ByteBuffer getOutboundQueue() {
        synchronized (writeLock) {
            return outboundQueue.pollFirst();
        }
    }
}
