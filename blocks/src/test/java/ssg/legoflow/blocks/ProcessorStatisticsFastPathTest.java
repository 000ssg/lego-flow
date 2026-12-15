package ssg.legoflow.blocks;

import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * opt_2 P1-7 regression: the per-direction fast pair (same {@code AtomicLong}
 * instances as the full path — no merge on fallback), the multi-type
 * fallback, the {@code statisticsEnabled} flag, and reset invalidation.
 */
class ProcessorStatisticsFastPathTest {

    @Test
    void fastPathRecordsCountsAndAmounts() {
        var stats = new ProcessorStatistics();

        stats.recordIn(String.class, 3, 100);
        stats.recordIn(String.class, 2, 50);
        stats.recordOut(String.class, 1, 10);

        assertThat(stats.getInCount(String.class)).isEqualTo(5);
        assertThat(stats.getInAmount(String.class)).isEqualTo(150);
        assertThat(stats.getOutCount(String.class)).isEqualTo(1);
        assertThat(stats.getOutAmount(String.class)).isEqualTo(10);
    }

    @Test
    void fastAndFullPathsWriteTheSameCounters() {
        var stats = new ProcessorStatistics();
        stats.recordIn(String.class, 5, 50); // resolves the fast pair
        stats.recordInFull(String.class, 3, 30); // full path, same type

        // one counter behind both paths — the totals combine
        assertThat(stats.getInCount(String.class)).isEqualTo(8);
        assertThat(stats.getInAmount(String.class)).isEqualTo(80);
    }

    @Test
    void multiTypeFallsBackWithoutLosingCounts() {
        var stats = new ProcessorStatistics();
        stats.recordIn(String.class, 5, 50); // fast pair resolves for String
        stats.recordIn(Integer.class, 3, 30); // second type — fallback
        stats.recordIn(String.class, 2, 20); // back on the full path

        assertThat(stats.getInCount(String.class)).isEqualTo(7);
        assertThat(stats.getInCount(Integer.class)).isEqualTo(3);
        assertThat(stats.getInAmount(String.class)).isEqualTo(70);
        assertThat(stats.getInAmount(Integer.class)).isEqualTo(30);
    }

    @Test
    void directionsResolveIndependently() {
        var stats = new ProcessorStatistics();
        stats.recordIn(String.class, 5, 50); // in-side fast pair: String
        stats.recordOut(Integer.class, 4, 40); // out-side fast pair: Integer
        stats.recordIn(Integer.class, 1, 10); // in-side second type — in falls back

        assertThat(stats.getInCount(String.class)).isEqualTo(5);
        assertThat(stats.getInCount(Integer.class)).isEqualTo(1);
        assertThat(stats.getOutCount(Integer.class)).isEqualTo(4);
        assertThat(stats.getOutAmount(Integer.class)).isEqualTo(40);
    }

    @Test
    void multiTypeOutputFallsBackWithoutLosingCounts() {
        var stats = new ProcessorStatistics();
        stats.recordOut(String.class, 2, 20);
        stats.recordOut(Integer.class, 3, 30);
        stats.recordOut(String.class, 1, 10);

        assertThat(stats.getOutCount(String.class)).isEqualTo(3);
        assertThat(stats.getOutCount(Integer.class)).isEqualTo(3);
    }

    @Test
    void statisticsDisabledRecordsNothing() {
        var stats = new ProcessorStatistics();
        stats.recordIn(String.class, 5, 50); // enabled by default
        assertThat(stats.getInCount(String.class)).isEqualTo(5);

        stats.setStatisticsEnabled(false);
        stats.recordIn(String.class, 100, 1000);
        stats.recordOut(String.class, 100, 1000);
        assertThat(stats.getInCount(String.class)).isEqualTo(5);
        assertThat(stats.getOutCount(String.class)).isZero();

        stats.setStatisticsEnabled(true);
        stats.recordIn(String.class, 1, 10);
        assertThat(stats.getInCount(String.class)).isEqualTo(6);
    }

    @Test
    void resetInvalidatesTheResolvedFastPair() {
        var stats = new ProcessorStatistics();
        stats.recordIn(String.class, 10, 100); // fast pair resolves
        stats.reset();
        stats.recordIn(String.class, 4, 40); // re-resolves after reset

        assertThat(stats.getInCount(String.class)).isEqualTo(4);
        assertThat(stats.getInAmount(String.class)).isEqualTo(40);
    }

    @Test
    void resetThenMultiTypeStartsClean() {
        var stats = new ProcessorStatistics();
        stats.recordIn(String.class, 1, 1);
        stats.reset();
        stats.recordIn(Integer.class, 5, 5); // single type after reset

        assertThat(stats.getInCount(Integer.class)).isEqualTo(5);
        assertThat(stats.getInCount(String.class)).isZero();
    }

    @Test
    void concurrentSingleTypeIsExact() throws InterruptedException {
        var stats = new ProcessorStatistics();
        var threads = 8;
        var perThread = 100_000L;
        var start = new CountDownLatch(1);
        var done = new CountDownLatch(threads);
        var runners = new ArrayList<Thread>();

        for (int t = 0; t < threads; t++) {
            var thread = new Thread(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                for (long i = 0; i < perThread; i++) {
                    stats.recordIn(String.class, 1, 1);
                }
                done.countDown();
            });
            runners.add(thread);
            thread.start();
        }
        start.countDown();
        done.await();

        assertThat(stats.getInCount(String.class)).isEqualTo(threads * perThread);
        assertThat(stats.getInAmount(String.class)).isEqualTo(threads * perThread);
        for (var thread : runners) {
            try {
                thread.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Test
    void concurrentMixedTypesAreExact() throws InterruptedException {
        var stats = new ProcessorStatistics();
        var threads = 8;
        var perThread = 100_000L;
        var start = new CountDownLatch(1);
        var done = new CountDownLatch(threads);
        var runners = new ArrayList<Thread>();

        for (int t = 0; t < threads; t++) {
            final boolean firstType = (t % 2) == 0;
            var thread = new Thread(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                for (long i = 0; i < perThread; i++) {
                    if (firstType) {
                        stats.recordIn(String.class, 1, 1);
                    } else {
                        stats.recordIn(Integer.class, 1, 1);
                    }
                }
                done.countDown();
            });
            runners.add(thread);
            thread.start();
        }
        start.countDown();
        done.await();

        assertThat(stats.getInCount(String.class)).isEqualTo(threads / 2 * perThread);
        assertThat(stats.getInCount(Integer.class)).isEqualTo(threads / 2 * perThread);
        for (var thread : runners) {
            try {
                thread.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
