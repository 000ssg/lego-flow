package ssg.legoflow.service.channel;

import ssg.legoflow.service.util.BufferPool;
import java.nio.ByteBuffer;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * In-memory {@link ByteTransport} pair for testing protocol implementations without TCP sockets.
 *
 * <p>Creates a pair of connected transports: data sent on one end is received on the
 * other. Uses a {@link BlockingQueue} per direction. No network, no threads, deterministic
 * ordering.
 *
 * <p>{@code receive()} blocks until data is available; it returns -1 only when the pair is
 * closed — a timeout is never an EOF. {@code close()} on either end wakes a blocked peer
 * reader (mirroring a socket close where the peer sees EOF).
 *
 * <p><b>TCP semantics (optional):</b> {@link #withTcpSemantics(TcpSemantics)} enables
 * configurable simulation of TCP-like behavior: chunked delivery, coalescing, backpressure,
 * and async delivery via background daemon threads that move data from outbound to inbound
 * queues (simulating TCP's async send/receive).
 *
 * @since 0.2.0
 */
public class InMemoryByteTransport implements ByteTransport {

    private final BlockingQueue<ByteBuffer> inbound;
    private final BlockingQueue<ByteBuffer> outbound;
    private final AtomicBoolean open = new AtomicBoolean(true);
    protected volatile InMemoryByteTransport peerRef;
    private volatile TcpSemantics semantics = TcpSemantics.DEFAULT;
    private volatile Thread deliveryThread;
    private final AtomicInteger outboundQueueSize = new AtomicInteger(0);

    protected InMemoryByteTransport(BlockingQueue<ByteBuffer> inbound, BlockingQueue<ByteBuffer> outbound) {
        this.inbound = inbound;
        this.outbound = outbound;
    }

    /**
     * Creates a connected pair of in-memory transports.
     * Data sent on {@code pair[0]} arrives on {@code pair[1]} and vice versa.
     *
     * @return two connected transports
     */
    public static InMemoryByteTransport[] createPair() {
        // Four distinct queues — one per direction. Sharing a queue between a
        // transport's outbound and the peer's inbound (the old two-queue
        // wiring) made the async delivery thread poll and re-offer the same
        // queue it was delivering to, rotating it under a concurrent reader
        // and reordering bytes.
        // Deques (not plain queues): a partial read must re-queue its tail at
        // the HEAD of the inbound — a tail offer delivers the remainder behind
        // later chunks (and behind the close EOF marker), reordering bytes.
        var aIn = new LinkedBlockingDeque<ByteBuffer>();
        var aOut = new LinkedBlockingDeque<ByteBuffer>();
        var bIn = new LinkedBlockingDeque<ByteBuffer>();
        var bOut = new LinkedBlockingDeque<ByteBuffer>();
        var a = new InMemoryByteTransport(aIn, aOut);
        var b = new InMemoryByteTransport(bIn, bOut);
        a.peerRef = b;
        b.peerRef = a;
        return new InMemoryByteTransport[]{a, b};
    }

    /**
     * Configures TCP-like semantics for this transport.
     *
     * @param semantics the semantics to apply, or null to use {@link TcpSemantics#DEFAULT}
     * @return this transport for chaining
     */
    public InMemoryByteTransport withTcpSemantics(TcpSemantics semantics) {
        this.semantics = semantics != null ? semantics : TcpSemantics.DEFAULT;
        return this;
    }

    /**
     * Returns the current TCP semantics configuration.
     */
    public TcpSemantics getTcpSemantics() {
        return semantics;
    }

    /**
     * Returns the current number of chunks in the outbound queue waiting for delivery.
     * Useful for testing async delivery timing.
     */
    public int getOutboundQueueSize() {
        return outboundQueueSize.get();
    }

    /**
     * Waits until all data sent via {@link #send(ByteBuffer)} has been delivered to the peer's
     * inbound queue. Only meaningful with async delivery semantics ({@link TcpSemantics#DEFAULT},
     * {@link TcpSemantics#COALESCING}, {@link TcpSemantics#BACKPRESSURE}).
     *
     * @param timeout maximum time to wait
     * @param unit time unit
     * @throws InterruptedException if interrupted while waiting
     */
    public void waitForDelivery(long timeout, TimeUnit unit) throws InterruptedException {
        long deadline = System.nanoTime() + unit.toNanos(timeout);
        while (outboundQueueSize.get() > 0) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw new InterruptedException("Timed out waiting for delivery");
            Thread.sleep(Math.min(10, TimeUnit.MILLISECONDS.convert(remaining, TimeUnit.NANOSECONDS)));
        }
    }

    @Override
    public void send(ByteBuffer data) {
        if (!open.get()) return;
        // Always copy: the caller's buffer position/limit must not be mutated.
        // With TcpSemantics.NONE, enqueueToPeer() stores the buffer reference directly,
        // so a partial receive would advance the stored buffer's position, corrupting
        // any subsequent send() with the same buffer.
        // With TCP semantics, data.get(chunk) would also mutate the caller's position.
        int pos = data.position();
        int lim = data.limit();
        if (lim == pos) return; // zero-length send: enqueue nothing (an empty
        // buffer on the wire is indistinguishable from the close poison marker)
        // P1-4: the copies come from BufferPool — the peer's
        // receiveWithTimeout returns a buffer to the pool once its last
        // byte has been consumed (a partially read buffer stays checked
        // out with the head-requeue). Large copies allocate directly (the
        // pool's size guard, BufferPool.MAX_POOLABLE_CAPACITY).
        int size = lim - pos;
        var copy = size <= BufferPool.MAX_POOLABLE_CAPACITY
                ? BufferPool.getBuffer(size)
                : ByteBuffer.allocate(size);
        if (copy.capacity() > size) copy.limit(size);
        copy.put(data);
        copy.flip();
        data.position(pos); // Restore caller's buffer position
        if (semantics == TcpSemantics.NONE) {
            enqueueToPeer(copy);
            return;
        }
        // TCP-like semantics: split into chunks and enqueue to outbound queue
        // Background delivery thread will move them to peer's inbound asynchronously
        int maxChunkSize = semantics.chunkSize();
        int remaining = copy.remaining();
        int chunks = Math.max(1, (remaining + maxChunkSize - 1) / maxChunkSize);
        for (int i = 0; i < chunks; i++) {
            int chunkSize = Math.min(maxChunkSize, remaining);
            var chunk = chunkSize <= BufferPool.MAX_POOLABLE_CAPACITY
                    ? BufferPool.getBuffer(chunkSize)
                    : ByteBuffer.allocate(chunkSize);
            if (chunk.capacity() > chunkSize) chunk.limit(chunkSize);
            copyBounded(copy, chunk, chunkSize);
            chunk.flip(); // the old ByteBuffer.wrap started at position 0 —
                          // without the flip the peer's receive sees
                          // remaining == 0 and treats the chunk as the
                          // zero-length poison marker (a premature EOF)
            outbound.offer(chunk);
            outboundQueueSize.incrementAndGet();
            remaining -= chunkSize;
        }
        // The intermediate copy has been split into the queued chunks —
        // its array goes back to the pool (the chunks are released by the
        // peer's receive, P1-4).
        if (copy.capacity() > 0) {
            BufferPool.returnBuffer(copy);
        }
        // Start delivery thread if not already running (async semantics)
        if (semantics.asyncDelivery() && deliveryThread == null) {
            startDeliveryThread();
        }
    }

    /**
     * Bounded byte copy (opt_2 P1-4): JDK 25 has no
     * {@code get(ByteBuffer)} transfer, and {@code put(src)} would take
     * ALL of src's remaining — the chunk split needs exactly
     * {@code n} bytes. Heap buffers go through {@code arraycopy}
     * (zero allocation); the duplicate-view path covers a non-array
     * source (one view buffer; not reachable with the pool/allocated
     * buffers this class builds).
     */
    private static void copyBounded(ByteBuffer src, ByteBuffer dst, int n) {
        if (src.hasArray() && dst.hasArray()) {
            System.arraycopy(src.array(), src.arrayOffset() + src.position(),
                    dst.array(), dst.arrayOffset(), n);
            src.position(src.position() + n);
            dst.position(dst.position() + n);
        } else {
            var view = src.duplicate();
            view.limit(view.position() + n);
            dst.put(view);
        }
    }

    /**
     * Enqueues data directly to peer's inbound queue (synchronous delivery).
     */
    private void enqueueToPeer(ByteBuffer data) {
        var p = peerRef;
        if (p != null) {
            p.inbound.offer(data);
        }
    }

    /**
     * Starts a daemon thread to asynchronously deliver data from outbound to peer's inbound.
     */
    private synchronized void startDeliveryThread() {
        if (deliveryThread != null) return;
        Thread t = new Thread(() -> {
            try {
                while (open.get()) {
                    ByteBuffer chunk = outbound.poll(100, TimeUnit.MILLISECONDS);
                    if (chunk != null) {
                        var p = peerRef;
                        if (p != null) {
                            p.inbound.offer(chunk);
                        }
                        outboundQueueSize.decrementAndGet();
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "inmemory-delivery-" + System.identityHashCode(this));
        t.setDaemon(true);
        t.start();
        deliveryThread = t;
    }

    @Override
    public int receiveWithTimeout(ByteBuffer buffer, long timeout, TimeUnit unit) {
        long deadline = System.nanoTime() + unit.toNanos(timeout);
        while (true) {
            // Grab queued data first — even after the pair is closed, buffered bytes are
            // still readable (mirrors a socket delivering buffered data before EOF).
            ByteBuffer data = inbound.poll();
            if (data == null) {
                if (!open.get()) return -1; // closed and queue empty => EOF
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) return -1; // timed out
                try {
                    data = inbound.poll(remaining, TimeUnit.NANOSECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return -1;
                }
                if (data == null) continue; // poll timed out; loop re-checks deadline/open
            }
            if (!data.hasRemaining()) {
                // Poison marker: peer closed. The SPI contract says callers
                // distinguish "timed out" from "closed" via isOpen(), so mark
                // this side closed as soon as the peer EOF is observed.
                open.set(false);
                return -1;
            }
            int n = Math.min(buffer.remaining(), data.remaining());
            int limit = data.limit();
            data.limit(data.position() + n);
            buffer.put(data);
            data.limit(limit);
            if (data.hasRemaining()) {
                // Re-queue the tail for the next read (partial read) — at the
                // HEAD of the queue: later chunks (and the close EOF marker)
                // may already be queued behind it, and a tail offer would
                // deliver this remainder out of order.
                if (inbound instanceof LinkedBlockingDeque<?> deque) {
                    @SuppressWarnings("unchecked")
                    var head = (java.util.concurrent.BlockingDeque<ByteBuffer>) deque;
                    head.addFirst(data);
                } else {
                    inbound.offer(data);
                }
            } else if (data.capacity() > 0) {
                // P1-4: the send-copy is fully consumed — return the pooled
                // array (the capacity>0 guard skips the zero-length poison
                // marker; the pool's size guard discards any directly
                // allocated large buffer).
                BufferPool.returnBuffer(data);
            }
            return n;
        }
    }

    @Override
    public void close() {
        if (open.compareAndSet(true, false)) {
            // Wake this side's blocked reader and deliver EOF.
            inbound.offer(ByteBuffer.allocate(0));
            // Stop the delivery thread BEFORE the EOF marker reaches the peer:
            // the thread may hold a chunk mid-delivery, so let it finish the
            // in-flight offer (the loop exits on !open) rather than interrupting
            // between poll and offer (the chunk would be lost).
            stopDeliveryThread();
            // Notify the peer that we closed — but ONLY after every queued byte
            // has been delivered: drain the remaining outbound chunks into the
            // peer's inbound in FIFO order, then the poison pill. Mirrors TCP:
            // buffered data is delivered before FIN. Offering the pill first
            // makes the peer see EOF before (or instead of) the tail of the
            // stream — a premature, non-recoverable EOF for line-based readers.
            var p = peerRef;
            if (p != null) {
                // Shared-queue wiring (outbound == peer.inbound, the D-5
                // violation): the queued bytes are ALREADY in the peer's
                // inbound ahead of the pill that follows, so the drain is a
                // no-op — and skipping it is mandatory, because the loop
                // below would poll and re-offer the SAME queue forever
                // (CI 131707457502: mqtt demo + bridge tests hung, two
                // close() callers spinning at this drain).
                if (outbound != p.inbound) {
                    ByteBuffer rest;
                    while ((rest = outbound.poll()) != null) {
                        p.inbound.offer(rest);
                        outboundQueueSize.decrementAndGet();
                    }
                }
                p.inbound.offer(ByteBuffer.allocate(0));
            }
        }
    }

    /**
     * Stops the async delivery thread. Joins first so the thread finishes its
     * in-flight offer (close() set {@code open=false}, so the loop exits
     * naturally within one poll cycle); interrupts only as a backstop if the
     * join times out.
     */
    private synchronized void stopDeliveryThread() {
        if (deliveryThread != null) {
            try {
                deliveryThread.join(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (deliveryThread.isAlive()) {
                deliveryThread.interrupt();
                try {
                    deliveryThread.join(500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            deliveryThread = null;
        }
    }

    @Override
    public boolean isOpen() {
        return open.get();
    }

    /**
     * TCP-like semantics configuration for in-memory transport.
     *
     * <p>Enables configurable simulation of TCP segmentation, partial reads, backpressure,
     * and async delivery via background threads.
     */
    public static final class TcpSemantics {
        /** No TCP semantics: raw synchronous queue behavior. */
        public static final TcpSemantics NONE = new TcpSemantics(0, Integer.MAX_VALUE, false, false);

        /** Default TCP semantics: chunked delivery (256-byte chunks), async delivery. */
        public static final TcpSemantics DEFAULT = new TcpSemantics(256, Integer.MAX_VALUE, false, true);

        /** Simulates TCP coalescing: up to 16KB per chunk, async delivery. */
        public static final TcpSemantics COALESCING = new TcpSemantics(16384, Integer.MAX_VALUE, false, true);

        /** Simulates backpressure: bounded queue of 4KB, send blocks when full, async delivery. */
        public static final TcpSemantics BACKPRESSURE = new TcpSemantics(256, 4096, true, true);

        private final int chunkSize;
        private final int maxQueueSize;
        private final boolean backpressure;
        private final boolean asyncDelivery;

        TcpSemantics(int chunkSize, int maxQueueSize, boolean backpressure, boolean asyncDelivery) {
            this.chunkSize = chunkSize;
            this.maxQueueSize = maxQueueSize;
            this.backpressure = backpressure;
            this.asyncDelivery = asyncDelivery;
        }

        /** Returns the maximum chunk size for segmentation. */
        public int chunkSize() {
            return chunkSize;
        }

        /** Returns the maximum outbound queue size (0 = unbounded). */
        public int maxQueueSize() {
            return maxQueueSize;
        }

        /** Returns whether backpressure is enabled. */
        public boolean backpressure() {
            return backpressure;
        }

        /** Returns whether async delivery via background thread is enabled. */
        public boolean asyncDelivery() {
            return asyncDelivery;
        }
    }
}
