package ssg.legoflow.service.channel;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.util.ArrayDeque;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * {@link ByteTransport} implementation backed by a {@link DataChannel} in the service pipeline.
 *
 * <p>This is the production transport. It owns <b>no sockets</b>: the channel is created,
 * registered, and driven by the {@code SelectableChannelManager} selector thread, and this
 * class only moves bytes between that channel and the protocol core.
 *
 * <p>Inbound buffer (growable, see {@link #add}): one writer ({@link #onRead}),
 * one reader ({@link #receiveWithTimeout}).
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
    /** Initial inbound buffer; grows as bursts demand (see {@link #add}). */
    private static final int BUFFER_SIZE = 65536;
    /** Growth cap: one SSH connection-layer window (2 MB) plus headroom.
     *  A burst past this means a stalled or abusive peer, not a workload. */
    private static final int MAX_INBOUND = 4 * 1024 * 1024;

    private final DataChannel channel;

    // Inbound buffer (growable, contiguous): data is buffer[start, start+count).
    // One writer ({@link #onRead}/{@link #add}), one reader ({@link #fetch}).
    // Both run under the monitor, so the layout is plain.
    private byte[] buffer = new byte[BUFFER_SIZE];
    private int start;
    private volatile int count;
    /** Latched at end-of-data (peer closed cleanly, or {@link #close()}).
     *  Buffered bytes stay deliverable until drained; afterwards receives
     *  return -1 immediately instead of burning the timeout. */
    private final AtomicBoolean eof = new AtomicBoolean(false);
    /** Protected so subclasses can override receiveWithTimeout with their own semantics. */
    protected final Semaphore available = new Semaphore(0);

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
        this.channel = channel;
    }

    /** Called by the pipeline when data arrives from the channel. */
    public void onRead(DataChannel ch, ByteBuffer data) {
        if (!open.get()) return;
        int n = data == null ? 0 : data.remaining();
        add(data);
        if (n > 0) available.release(1);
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
        byte[] copy = new byte[n];
        data.get(copy);
        synchronized (writeLock) {
            outboundQueue.addLast(ByteBuffer.wrap(copy));
            allOnWire = false;
        }
        registerOps();
    }

    @Override
    public int receiveWithTimeout(ByteBuffer buffer, long timeout, TimeUnit unit) {
        if (!open.get()) return -1;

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

            // Wait for more data
            try {
                if (!available.tryAcquire(1, remainingMs, TimeUnit.MILLISECONDS)) {
                    return fetched > 0 ? fetched : -1;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return fetched > 0 ? fetched : -1;
            }

            // Data arrived — fetch it
            int n = fetch(buffer);
            fetched += n;
            if (n == 0) continue; // semaphore false positive — retry
        }

        return fetched;
    }

    /**
     * Latches end-of-data: the peer closed the connection cleanly, so no
     * further inbound bytes will arrive. Bytes already in the inbound buffer
     * stay deliverable; once drained, {@link #receiveWithTimeout} returns -1
     * immediately instead of waiting out the timeout. Wakes a reader parked
     * in the wait so it can finish promptly.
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

    public void markEof() {
        if (eof.compareAndSet(false, true)) {
            // Wake a reader parked in tryAcquire: it fetches 0 (false positive),
            // loops, and returns -1 at the eof check above.
            available.release(1);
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
        available.release(1); // wake a reader parked in tryAcquire
        synchronized (writeLock) {
            outboundQueue.clear();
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
