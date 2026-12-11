package ssg.legoflow.service.util;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;

/**
 * Contract tests for the lock-free buffer pool: allocation/reuse sizing,
 * the zero-capacity no-op, pool-cap discarding, the named-pool lookup,
 * the metrics counters, and a concurrent get/return smoke.
 */
class BufferPoolTest {

    /** The static DEFAULT_POOL is shared across tests — drain it after each. */
    @AfterEach
    void drainDefaultPool() {
        while (BufferPool.DEFAULT_POOL.currentPoolSize() > 0) {
            BufferPool.getBuffer(1); // poll and drop one pooled buffer
        }
        BufferPool.DEFAULT_POOL.resetMetrics();
    }

    @BeforeEach
    void resetMetrics() {
        BufferPool.DEFAULT_POOL.resetMetrics();
    }

    @Test
    void createPoolRejectsNonPositiveSize() {
        assertThatThrownBy(() -> BufferPool.createPool("x", 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must be positive");
        assertThatThrownBy(() -> BufferPool.createPool("x", -1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void freshGetAllocatesAtLeastDefaultCapacity() {
        ByteBuffer buf = BufferPool.getBuffer(64);
        assertThat(buf.capacity()).isGreaterThanOrEqualTo(1024);
        assertThat(buf.position()).isZero();
        assertThat(buf.limit()).isEqualTo(buf.capacity());
    }

    @Test
    void zeroCapacityGetReturnsEmptyBuffer() {
        ByteBuffer buf = BufferPool.getBuffer(0);
        assertThat(buf.capacity()).isZero();
        BufferPool.returnBuffer(buf);
    }

    @Test
    void returnedBufferIsReusedCleared() {
        ByteBuffer first = BufferPool.getBuffer(128);
        first.put((byte) 7);
        first.flip();
        BufferPool.returnBuffer(first);

        ByteBuffer second = BufferPool.getBuffer(128);
        assertThat(second).isSameAs(first);
        assertThat(second.position()).as("reused buffers are cleared").isZero();
        assertThat(second.limit()).isEqualTo(second.capacity());
    }

    @Test
    void poolDiscardsBuffersPastMaxSize() {
        // DEFAULT_POOL is capped at 100 — the only pool reachable through
        // the public return API (named pools resolve to null by design).
        for (int i = 0; i < 105; i++) {
            BufferPool.returnBufferToPool("default", ByteBuffer.allocate(8));
        }
        assertThat(BufferPool.DEFAULT_POOL.currentPoolSize())
                .as("pool capped at maxPoolSize, excess discarded").isEqualTo(100);
    }

    @Test
    void nullReturnIsIgnored() {
        BufferPool.returnBuffer(null);
        assertThat(BufferPool.DEFAULT_POOL.totalPooled()).isZero();
    }

    @Test
    void getBufferFromUnknownPoolAllocates() {
        ByteBuffer buf = BufferPool.getBufferFromPool("no-such-pool", 32);
        assertThat(buf.capacity()).isGreaterThanOrEqualTo(32);
    }

    @Test
    void returnToUnknownPoolIsNoOp() {
        BufferPool.returnBufferToPool("no-such-pool", ByteBuffer.allocate(16));
        assertThatNoException();
    }

    @Test
    void getFromNamedDefaultPoolUsesDefaultPool() {
        var before = BufferPool.DEFAULT_POOL.totalGets();
        BufferPool.getBufferFromPool("default", 128);
        assertThat(BufferPool.DEFAULT_POOL.totalGets()).isEqualTo(before + 1);
    }

    @Test
    void metricsTrackGetsAllocsHitsPooled() {
        resetMetrics();
        ByteBuffer b1 = BufferPool.getBuffer(128); // alloc
        BufferPool.returnBuffer(b1);                // pooled
        BufferPool.getBuffer(128);                  // hit
        var pool = BufferPool.DEFAULT_POOL;
        assertThat(pool.totalGets()).isEqualTo(2);
        assertThat(pool.totalAllocated()).isEqualTo(1);
        assertThat(pool.totalHits()).isEqualTo(1);
        assertThat(pool.totalPooled()).isEqualTo(1);
        assertThat(pool.hitRatio()).isEqualTo(0.5); // pooled / gets
    }

    @Test
    void hitRatioWithNoGetsIsZero() {
        assertThat(BufferPool.DEFAULT_POOL.hitRatio()).isZero();
    }

    @Test
    void resetMetricsZerosCounters() {
        BufferPool.getBuffer(128);
        BufferPool.DEFAULT_POOL.resetMetrics();
        assertThat(BufferPool.DEFAULT_POOL.totalGets()).isZero();
        assertThat(BufferPool.DEFAULT_POOL.totalAllocated()).isZero();
        assertThat(BufferPool.DEFAULT_POOL.totalHits()).isZero();
        assertThat(BufferPool.DEFAULT_POOL.totalPooled()).isZero();
    }

    @Test
    void accessorsReportPoolShape() {
        var pool = BufferPool.createPool("named", 42);
        assertThat(pool.name()).isEqualTo("named");
        assertThat(pool.maxPoolSize()).isEqualTo(42);
        assertThat(pool.currentPoolSize()).isZero();
        assertThat(pool.toString()).contains("named").contains("42");
    }

    @Test
    void concurrentGetReturnKeepsCountersConsistent() throws Exception {
        // The public get/return API is static over DEFAULT_POOL (named pools
        // are a documented extension point that resolves to null) — the
        // concurrent smoke runs on the default pool after a metrics reset.
        int threads = 8;
        int perThread = 200;
        var latch = new CountDownLatch(threads);
        List<Throwable> errors = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            Thread.ofVirtual().start(() -> {
                try {
                    for (int i = 0; i < perThread; i++) {
                        ByteBuffer buf = BufferPool.getBuffer(64);
                        buf.put((byte) i);
                        BufferPool.returnBuffer(buf);
                    }
                } catch (Throwable e) {
                    errors.add(e);
                } finally {
                    latch.countDown();
                }
            });
        }
        assertThat(latch.await(30, TimeUnit.SECONDS)).isTrue();
        assertThat(errors).isEmpty();
        assertThat(BufferPool.DEFAULT_POOL.totalGets()).isEqualTo((long) threads * perThread);
        assertThat(BufferPool.DEFAULT_POOL.currentPoolSize())
                .isLessThanOrEqualTo(BufferPool.DEFAULT_POOL.maxPoolSize());
    }
}
