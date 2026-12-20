package ssg.legoflow.benchmarks.service;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;
import java.io.IOException;
import java.nio.channels.Selector;
import java.util.concurrent.TimeUnit;

/**
 * Phase-2 instrument for the select poll timeout (PERFORMANCE_IMPROVEMENTS_2.md
 * P0-2): the wakeup latency of the selector loop and the cost of one idle
 * wake — the two quantities the P0-2 change moves.
 *
 * <p>Baseline (bounded 100 ms poll, pre-P0-2): {@code wakeupLatency}
 * 2.90 µs, {@code idleSelectCycle} (one quiet 100 ms poll = the full price
 * a stranded event paid) 101,739 µs — opt_2 WIP B-1.
 *
 * <p>Post-P0-2 the production shape is the <b>no-timeout mode</b>: the loop
 * parks in unbounded {@code select()} and is woken by the explicit
 * {@code wakeup()} calls (registration sites, the transport's OP_WRITE
 * edge-wake, stop); a backstop scheduler wakes it once per second. This
 * class now measures THAT shape — the parked thread runs unbounded
 * {@code select()} exactly as the loop does:
 * <ul>
 *   <li>{@link #wakeupLatency} — the normal-path event delivery cost
 *       (wakeup → select return). Must stay µs-scale: this is the latency
 *       every registration/OP_WRITE event pays in no-timeout mode.</li>
 *   <li>{@link #schedulerTickCost} — one full backstop tick (wakeup →
 *       select return → re-park). The doc gate: "measure wakeup latency to
 *       confirm the scheduler does not itself add tail" — a tick must be
 *       µs-scale, not a poll window.</li>
 * </ul>
 * The old {@code idleSelectCycle} (one quiet bounded poll) no longer exists
 * in no-timeout mode: the stranded path is the 1 s backstop by design, and
 * the normal delivery cost is {@link #wakeupLatency}.
 *
 * <p>JDK 25 rationale (opt_2 WIP O2-6): on kqueue a virtual thread in
 * unbounded {@code select()} parks via the JDK poller and is woken by any
 * kqueue event (inbound data OR the wakeup pipe), so both measurements
 * below exercise the real production wake path.
 */
public class SelectWakeupBenchmark {

    /** The pre-P0-2 poll window, kept only as documentation of the regime
     *  the no-timeout mode replaces (a stranded event paid this much). */
    static final long POLL_TIMEOUT_MS = 100;

    /** Bounded spin deadline for "parked thread inside select" waits —
     *  the steady state, so the deadline only bites on a rig fault. */
    static final long IN_SELECT_DEADLINE_NS = 200_000_000L;

    @org.openjdk.jmh.annotations.State(Scope.Benchmark)
    public static class State {

        /** The selector under test: bench thread wakes, parked thread selects. */
        Selector wakeupSelector;

        Thread parked;
        volatile boolean inSelect;
        volatile long parkedReturnNs;
        volatile boolean stop;

        @Setup
        public void setup() throws IOException {
            wakeupSelector = Selector.open();
            parked = Thread.ofVirtual().name("select-park").start(() -> {
                while (!stop) {
                    try {
                        // The post-P0-2 production shape: unbounded select
                        // (the no-timeout mode the data selectors now use).
                        inSelect = true;
                        wakeupSelector.select();
                        parkedReturnNs = System.nanoTime();
                        inSelect = false;
                    } catch (IOException e) {
                        return;
                    }
                }
            });
        }

        @TearDown
        public void teardown() throws IOException {
            stop = true;
            wakeupSelector.wakeup();
            try {
                parked.join(5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            wakeupSelector.close();
        }
    }

    /**
     * Normal-path event delivery: the parked thread is verified inside
     * {@code select()} before the timestamp starts, so the measured span is
     * the wakeup → select-return cost itself — what every registration or
     * OP_WRITE event pays in no-timeout mode.
     */
    @Benchmark
    @BenchmarkMode(Mode.AverageTime)
    @OutputTimeUnit(TimeUnit.MICROSECONDS)
    @Warmup(iterations = 3, time = 2)
    @Measurement(iterations = 5, time = 3)
    @Fork(1)
    public double wakeupLatency(State s, org.openjdk.jmh.infra.Blackhole bh) {
        long deadline = System.nanoTime() + IN_SELECT_DEADLINE_NS;
        while (!s.inSelect) {
            if (System.nanoTime() > deadline) {
                return -1; // parked thread never reached select — count as an error sample
            }
            Thread.onSpinWait();
        }
        long t0 = System.nanoTime();
        s.wakeupSelector.wakeup();
        while (s.parkedReturnNs <= t0) {
            Thread.onSpinWait();
        }
        long latency = s.parkedReturnNs - t0;
        bh.consume(latency);
        return latency / 1000.0; // µs
    }

    /**
     * One full backstop tick in the production shape: wakeup → select
     * return → the loop re-parks in {@code select()} again. Bounds the
     * per-tick cost of the 1 s scheduler (the doc's "does not itself add
     * tail" gate) from both sides: a tick that costs a poll window here
     * would show up in the dns A/B p99.
     */
    @Benchmark
    @BenchmarkMode(Mode.AverageTime)
    @OutputTimeUnit(TimeUnit.MICROSECONDS)
    @Warmup(iterations = 3, time = 2)
    @Measurement(iterations = 5, time = 3)
    @Fork(1)
    public double schedulerTickCost(State s, org.openjdk.jmh.infra.Blackhole bh) {
        long deadline = System.nanoTime() + IN_SELECT_DEADLINE_NS;
        while (!s.inSelect) {
            if (System.nanoTime() > deadline) {
                return -1; // parked thread never reached select — count as an error sample
            }
            Thread.onSpinWait();
        }
        long t0 = System.nanoTime();
        s.wakeupSelector.wakeup();
        while (s.parkedReturnNs <= t0) {
            Thread.onSpinWait();
        }
        // Re-park: the loop sets inSelect before each select() entry.
        deadline = System.nanoTime() + IN_SELECT_DEADLINE_NS;
        while (!s.inSelect) {
            if (System.nanoTime() > deadline) {
                return -1; // loop did not re-park — count as an error sample
            }
            Thread.onSpinWait();
        }
        long tick = System.nanoTime() - t0;
        bh.consume(tick);
        return tick / 1000.0; // µs
    }
}
