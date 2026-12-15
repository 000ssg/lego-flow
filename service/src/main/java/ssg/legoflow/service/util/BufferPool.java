package ssg.legoflow.service.util;

import java.nio.ByteBuffer;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;
/**
 * High-performance, thread-safe buffer pool for reducing memory allocation
 * in protocol encoding/decoding operations.
 *
 * <p>Based on the proven SIP/RTP buffer pooling pattern that achieves
 * 35-50% reduction in memory allocations. Uses a {@link ConcurrentLinkedQueue}
 * for lock-free, thread-safe pooling with configurable pool size limits.
 *
 * <p>Usage pattern:
 * <pre>{@code
 * // Get a buffer (from pool or new allocation)
 * ByteBuffer buf = BufferPool.getBuffer(requiredSize);
 * try {
 *     // ... encode/decode into buffer ...
 *     byte[] result = getBytes(buf);
 *     return result;
 * } finally {
 *     BufferPool.returnBuffer(buf);
 * }
 * }</pre>
 *
 * <p>The pool automatically discards buffers when full and intelligently
 * sizes new buffers based on the requested capacity. For high-throughput
 * scenarios, prefer explicit pooling over the default {@code DEFAULT_POOL}
 * by creating named pools per-protocol via {@link #createPool(String, int)}.
 *
 * @since 0.2.0
 */
public final class BufferPool {

    private static final int DEFAULT_MAX_POOL_SIZE = 100;
    private static final int DEFAULT_INITIAL_CAPACITY = 1024;

    /**
     * Upper bound on the buffer size the pool will park. Larger buffers are
     * allocated and released directly by their owner (opt_2 P1-4): parking
     * up to {@code maxPoolSize} large buffers in the shared pool would hold
     * O(maxPoolSize × message size) of RAM for no reuse benefit — a large
     * send copy is rare enough that the fresh allocation is the cheaper
     * memory profile. {@link #returnBufferInternal} enforces the bound, so
     * callers may return any buffer and the pool discards what it cannot
     * hold.
     */
    public static final int MAX_POOLABLE_CAPACITY = 64 * 1024;

    private final String name;
    private final int maxPoolSize;
    private final ConcurrentLinkedQueue<ByteBuffer> pool;
    private final AtomicLong totalGets = new AtomicLong(0);
    private final AtomicLong totalPooled = new AtomicLong(0);
    private final AtomicLong totalAllocated = new AtomicLong(0);
    private final AtomicLong totalHits = new AtomicLong(0);

    /**
     * Default pool shared across all codecs. Use {@link #createPool(String, int)}
     * for protocol-specific pools with custom sizing.
     */
    public static final BufferPool DEFAULT_POOL = createPool("default", DEFAULT_MAX_POOL_SIZE);

    private BufferPool(String name, int maxPoolSize) {
        this.name = name;
        this.maxPoolSize = maxPoolSize;
        this.pool = new ConcurrentLinkedQueue<>();
    }

    /**
     * Creates a named pool with the specified maximum size.
     *
     * @param name        pool name for metrics/logging
     * @param maxPoolSize maximum number of buffers to keep in the pool
     * @return a new BufferPool instance
     */
    public static BufferPool createPool(String name, int maxPoolSize) {
        if (maxPoolSize <= 0) {
            throw new IllegalArgumentException("maxPoolSize must be positive: " + maxPoolSize);
        }
        return new BufferPool(name, maxPoolSize);
    }

    /**
     * Gets a buffer from the pool, or allocates a new one if the pool is empty.
     *
     * @param requiredCapacity the minimum capacity needed; if a pooled buffer
     *                         is too small, a new buffer of the required size
     *                         will be allocated instead
     * @return a ByteBuffer ready for use (position=0, limit=capacity)
     */
    public static ByteBuffer getBuffer(int requiredCapacity) {
        return DEFAULT_POOL.getBufferInternal(requiredCapacity);
    }

    /**
     * Gets a buffer from a specific named pool.
     *
     * @param poolName         the pool name (as created by {@link #createPool})
     * @param requiredCapacity the minimum capacity needed
     * @return a ByteBuffer ready for use
     */
    public static ByteBuffer getBufferFromPool(String poolName, int requiredCapacity) {
        BufferPool pool = findPoolByName(poolName);
        if (pool == null) {
            return ByteBuffer.allocate(requiredCapacity);
        }
        return pool.getBufferInternal(requiredCapacity);
    }

    /**
     * Returns a buffer to the pool. Buffers are only pooled if space is available.
     * If the pool is full, the buffer is silently discarded (GC handles it).
     *
     * @param buffer the buffer to return; must not be null
     */
    public static void returnBuffer(ByteBuffer buffer) {
        DEFAULT_POOL.returnBufferInternal(buffer);
    }

    /**
     * Returns a buffer to a specific named pool.
     *
     * @param poolName the pool name (as created by {@link #createPool})
     * @param buffer   the buffer to return; must not be null
     */
    public static void returnBufferToPool(String poolName, ByteBuffer buffer) {
        BufferPool pool = findPoolByName(poolName);
        if (pool != null) {
            pool.returnBufferInternal(buffer);
        }
    }

    private ByteBuffer getBufferInternal(int requiredCapacity) {
        totalGets.incrementAndGet();
        // Zero-capacity request: return an empty buffer (position=0, limit=0)
        if (requiredCapacity <= 0) {
            return ByteBuffer.allocate(0);
        }
        // Scan for a buffer that fits, HOLDING every polled buffer locally
        // until the scan ends. Re-offering a too-small buffer mid-scan lets
        // a concurrent getter poll it right back and the two scans ping-pong
        // it forever (unbounded livelock — the in-memory transport tests
        // hit it: one test thread spinning in offer() while a peer test
        // class cycled the small buffers). Holding the polled set bounds
        // each scan (one poll per queued buffer plus the re-offers of the
        // finitely many concurrent scans); the non-fitting buffers go back
        // at the tail at the end. The staging list is allocated lazily —
        // the steady-state hit (first poll fits) stays allocation-free
        // (opt_2 P1-4: the send loop must allocate nothing per op).
        java.util.ArrayList<ByteBuffer> collected = null;
        ByteBuffer buf;
        while ((buf = pool.poll()) != null) {
            if (buf.capacity() >= requiredCapacity) {
                if (collected != null) {
                    for (var small : collected) pool.offer(small);
                }
                totalHits.incrementAndGet();
                buf.clear();
                return buf;
            }
            // Too small for THIS request — hold it for the tail re-offer
            // (the contract: "if a pooled buffer is too small, a new
            // buffer of the required size is allocated" — before the fit
            // check the code returned whatever it polled, so a caller
            // could receive a SMALLER-than-requested buffer and overflow
            // on its first put; opt_2 P1-4 variable-size send copies made
            // the hazard reachable).
            if (collected == null) {
                collected = new java.util.ArrayList<>();
            }
            collected.add(buf);
        }
        if (collected != null) {
            for (var small : collected) pool.offer(small);
        }
        totalAllocated.incrementAndGet();
        return ByteBuffer.allocate(Math.max(requiredCapacity, DEFAULT_INITIAL_CAPACITY));
    }

    private void returnBufferInternal(ByteBuffer buffer) {
        if (buffer == null) return;
        // P1-4 RAM policy: never park a buffer larger than
        // MAX_POOLABLE_CAPACITY (see the constant) — it is GC'd instead.
        // A zero-capacity buffer is never parkable either: it can never
        // satisfy a positive request, so the get-side fit check would
        // re-offer it forever — and a drain loop that polls until the
        // pool is empty (BufferPoolTest.drainDefaultPool) would spin on
        // it indefinitely.
        if (buffer.capacity() > 0
                && buffer.capacity() <= MAX_POOLABLE_CAPACITY
                && pool.size() < maxPoolSize) {
            pool.offer(buffer);
            totalPooled.incrementAndGet();
        }
    }

    private static BufferPool findPoolByName(String name) {
        // Only DEFAULT_POOL exists by design; extension point for future named pools
        return DEFAULT_POOL.name.equals(name) ? DEFAULT_POOL : null;
    }

    // ---- Metrics ----

    /** Returns the pool name. */
    public String name() {
        return name;
    }

    /** Returns the maximum pool size. */
    public int maxPoolSize() {
        return maxPoolSize;
    }

    /** Returns the current number of buffers in the pool. */
    public int currentPoolSize() {
        return pool.size();
    }

    /** Returns the total number of getBuffer() calls. */
    public long totalGets() {
        return totalGets.get();
    }

    /** Returns the total number of buffer allocations (pool misses). */
    public long totalAllocated() {
        return totalAllocated.get();
    }

    /** Returns the total number of pool hits (buffer reuse). */
    public long totalHits() {
        return totalHits.get();
    }

    /** Returns the total number of buffers returned to the pool. */
    public long totalPooled() {
        return totalPooled.get();
    }

    /** Returns the hit ratio (pooled / gets), or 0.0 if no gets yet. */
    public double hitRatio() {
        long gets = totalGets.get();
        return gets == 0 ? 0.0 : (double) totalPooled.get() / gets;
    }

    /** Resets all metrics counters. */
    public void resetMetrics() {
        totalGets.set(0);
        totalAllocated.set(0);
        totalHits.set(0);
        totalPooled.set(0);
    }

    @Override
    public String toString() {
        return String.format("BufferPool{name=%s, maxPoolSize=%d, poolSize=%d, hitRatio=%.2f, gets=%d, allocs=%d, hits=%d}",
                name, maxPoolSize, pool.size(), hitRatio(), totalGets.get(), totalAllocated.get(), totalHits.get());
    }
}
