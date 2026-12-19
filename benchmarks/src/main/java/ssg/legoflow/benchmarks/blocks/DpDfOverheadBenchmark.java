package ssg.legoflow.benchmarks.blocks;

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
import ssg.legoflow.blocks.AbstractDataProcessor;
import ssg.legoflow.blocks.Context;
import ssg.legoflow.blocks.DataFilter;
import ssg.legoflow.blocks.DefaultContext;
import ssg.legoflow.blocks.ProcessorState;
import ssg.legoflow.blocks.ProcessorStatistics;
import java.util.concurrent.TimeUnit;

/**
 * Phase-2 instruments for the DP/DF core hot path
 * (PERFORMANCE_IMPROVEMENTS_2.md §1.1, P1-6/P1-7): a protocol read flows
 * ONE item through {@code consume} — varargs array, filter arrays, and
 * {@code recordIn/recordOut} on every call.
 *
 * <p>The shapes mirror the production protocol-core call: a single-item
 * consume with zero filters (the common case), with a pass-through
 * filter (the filter-may-return-the-input-array contract), and with a
 * transforming filter (the fresh-array worst case). {@code recordStats}
 * isolates the statistics section for P1-7.
 *
 * <p>Phase 6 (P1-6) adds the {@code consumeSingle} methods to this class;
 * the varargs methods are the before side of the ledger.
 */
public class DpDfOverheadBenchmark {

    /**
     * Identity processor — the minimal protocol-core shape: one item in,
     * one item out, no internal allocation in the convert.
     */
    static final class IdentityDP extends AbstractDataProcessor<byte[], byte[]> {
        IdentityDP() {
            super(byte[].class, byte[].class);
        }
        @Override
        protected byte[][] convertToOutput(Context ctx, byte[]... input) {
            return input;
        }
        @Override
        protected byte[][] convertToInput(Context ctx, byte[]... output) {
            return output;
        }
        @Override
        public void accept(Context ctx, byte[]... data) {
            // protocol core: hand to the protocol layer
        }
    }

    /**
     * Protocol-core shape (opt_2 P1-6): {@code accept} RETAINS the
     * output array (the element is handed to the protocol layer) — the
     * per-consume array escapes, so the allocation profiler sees the
     * array traffic the non-escaping shapes above scalar-replace away.
     * The rotating sink keeps exactly one array live at a time.
     */
    static final class EscapingDP extends AbstractDataProcessor<byte[], byte[]> {
        volatile byte[][] sink;

        EscapingDP() {
            super(byte[].class, byte[].class);
        }
        @Override
        protected byte[][] convertToOutput(Context ctx, byte[]... input) {
            return input;
        }
        @Override
        protected byte[][] convertToInput(Context ctx, byte[]... output) {
            return output;
        }
        @Override
        public void accept(Context ctx, byte[]... data) {
            sink = data; // retain: the array escapes
        }
    }

    /** Pass-through filter — returns the input array unchanged (in-contract). */
    static final class IdentityFilter implements DataFilter<byte[]> {
        @Override
        public byte[][] filter(Context ctx, byte[]... data) {
            return data;
        }
        @Override
        public ProcessorState getState() {
            return ProcessorState.READY;
        }
        @Override
        public ProcessorStatistics getStatistics() {
            return new ProcessorStatistics();
        }
        @Override
        public void close() {
        }
    }

    /** Transforming filter — allocates a fresh array even on a pass (worst case). */
    static final class CopyFilter implements DataFilter<byte[]> {
        @Override
        public byte[][] filter(Context ctx, byte[]... data) {
            var out = new byte[data.length][];
            for (int i = 0; i < data.length; i++) out[i] = data[i];
            return out;
        }
        @Override
        public ProcessorState getState() {
            return ProcessorState.READY;
        }
        @Override
        public ProcessorStatistics getStatistics() {
            return new ProcessorStatistics();
        }
        @Override
        public void close() {
        }
    }

    @org.openjdk.jmh.annotations.State(Scope.Benchmark)
    public static class State {
        Context ctx = new DefaultContext();
        IdentityDP noFilterDP = new IdentityDP();
        IdentityDP passThroughDP = new IdentityDP();
        IdentityDP transformingDP = new IdentityDP();
        IdentityDP statsOffDP = new IdentityDP();
        EscapingDP escapingDP = new EscapingDP();
        byte[] item = new byte[128];

        @Setup
        public void setup() {
            for (int i = 0; i < item.length; i++) item[i] = (byte) i;
            passThroughDP.addInputFilter(new IdentityFilter());
            transformingDP.addInputFilter(new CopyFilter());
            statsOffDP.getStatistics().setStatisticsEnabled(false); // opt_2 P1-7 bound
        }

        @TearDown
        public void teardown() {
            noFilterDP.close();
            passThroughDP.close();
            transformingDP.close();
            statsOffDP.close();
            escapingDP.close();
        }
    }

    /**
     * The protocol-core production shape (opt_2 P1-6): one varargs
     * consume where {@code accept} retains the array — the per-consume
     * array ALLOCATES (the non-escaping shapes above are
     * scalar-replaced away by C2, which is why they read ≈ 0 B/op).
     * The before side of the P1-6 pair; {@code consumeSingleEscaping}
     * is the after side, measured in the same run.
     */
    @Benchmark
    @BenchmarkMode(Mode.AverageTime)
    @OutputTimeUnit(TimeUnit.NANOSECONDS)
    @Warmup(iterations = 3, time = 2)
    @Measurement(iterations = 5, time = 3)
    @Fork(1)
    public void consumeEscaping(State s, org.openjdk.jmh.infra.Blackhole bh) {
        s.escapingDP.consume(s.ctx, s.item);
        bh.consume(1);
    }

    /** The single-item form on the same escaping shape (opt_2 P1-6 after side). */
    @Benchmark
    @BenchmarkMode(Mode.AverageTime)
    @OutputTimeUnit(TimeUnit.NANOSECONDS)
    @Warmup(iterations = 3, time = 2)
    @Measurement(iterations = 5, time = 3)
    @Fork(1)
    public void consumeSingleEscaping(State s, org.openjdk.jmh.infra.Blackhole bh) {
        s.escapingDP.consumeSingle(s.ctx, s.item);
        bh.consume(1);
    }

    /** The single-item form on the pass-through-filter shape (P1-6 after side of {@code consumePassThroughFilter}). */
    @Benchmark
    @BenchmarkMode(Mode.AverageTime)
    @OutputTimeUnit(TimeUnit.NANOSECONDS)
    @Warmup(iterations = 3, time = 2)
    @Measurement(iterations = 5, time = 3)
    @Fork(1)
    public void consumeSinglePassThroughFilter(State s, org.openjdk.jmh.infra.Blackhole bh) {
        s.passThroughDP.consumeSingle(s.ctx, s.item);
        bh.consume(1);
    }

    /** The single-item form on the transforming-filter shape (P1-6 after side of {@code consumeTransformingFilter}). */
    @Benchmark
    @BenchmarkMode(Mode.AverageTime)
    @OutputTimeUnit(TimeUnit.NANOSECONDS)
    @Warmup(iterations = 3, time = 2)
    @Measurement(iterations = 5, time = 3)
    @Fork(1)
    public void consumeSingleTransformingFilter(State s, org.openjdk.jmh.infra.Blackhole bh) {
        s.transformingDP.consumeSingle(s.ctx, s.item);
        bh.consume(1);
    }

    /** The single-item form on the non-escaping shape (P1-6 after side of {@code consumeNoFilters}). */
    @Benchmark
    @BenchmarkMode(Mode.AverageTime)
    @OutputTimeUnit(TimeUnit.NANOSECONDS)
    @Warmup(iterations = 3, time =  2)
    @Measurement(iterations = 5, time = 3)
    @Fork(1)
    public void consumeSingleNoFilters(State s, org.openjdk.jmh.infra.Blackhole bh) {
        s.noFilterDP.consumeSingle(s.ctx, s.item);
        bh.consume(1);
    }

    /** The protocol-read shape: one item, no filters registered. */
    @Benchmark
    @BenchmarkMode(Mode.AverageTime)
    @OutputTimeUnit(TimeUnit.NANOSECONDS)
    @Warmup(iterations = 3, time = 2)
    @Measurement(iterations = 5, time = 3)
    @Fork(1)
    public void consumeNoFilters(State s, org.openjdk.jmh.infra.Blackhole bh) {
        s.noFilterDP.consume(s.ctx, s.item);
        bh.consume(1);
    }

    /** Same, with a pass-through input filter (returns the input array). */
    @Benchmark
    @BenchmarkMode(Mode.AverageTime)
    @OutputTimeUnit(TimeUnit.NANOSECONDS)
    @Warmup(iterations = 3, time = 2)
    @Measurement(iterations = 5, time = 3)
    @Fork(1)
    public void consumePassThroughFilter(State s, org.openjdk.jmh.infra.Blackhole bh) {
        s.passThroughDP.consume(s.ctx, s.item);
        bh.consume(1);
    }

    /** Same, with a transforming filter (fresh array allocation). */
    @Benchmark
    @BenchmarkMode(Mode.AverageTime)
    @OutputTimeUnit(TimeUnit.NANOSECONDS)
    @Warmup(iterations = 3, time = 2)
    @Measurement(iterations = 5, time = 3)
    @Fork(1)
    public void consumeTransformingFilter(State s, org.openjdk.jmh.infra.Blackhole bh) {
        s.transformingDP.consume(s.ctx, s.item);
        bh.consume(1);
    }

    /** Allocation traffic per single-item consume (no filters); read from {@code --profiler alloc} (P1-6). */
    @Benchmark
    @BenchmarkMode(Mode.AverageTime)
    @OutputTimeUnit(TimeUnit.NANOSECONDS)
    @Warmup(iterations = 3, time = 2)
    @Measurement(iterations = 5, time = 3)
    @Fork(1)
    public double consumeNoFiltersAlloc(State s, org.openjdk.jmh.infra.Blackhole bh) {
        s.noFilterDP.consume(s.ctx, s.item);
        bh.consume(1);
        return 0.0;
    }

    /** Allocation traffic per single-item consume (pass-through filter). */
    @Benchmark
    @BenchmarkMode(Mode.AverageTime)
    @OutputTimeUnit(TimeUnit.NANOSECONDS)
    @Warmup(iterations = 3, time = 2)
    @Measurement(iterations = 5, time = 3)
    @Fork(1)
    public double consumePassThroughAlloc(State s, org.openjdk.jmh.infra.Blackhole bh) {
        s.passThroughDP.consume(s.ctx, s.item);
        bh.consume(1);
        return 0.0;
    }

    /** The statistics section in isolation (P1-7) — since P1-7 this is the FAST path (the after side). */
    @Benchmark
    @BenchmarkMode(Mode.AverageTime)
    @OutputTimeUnit(TimeUnit.NANOSECONDS)
    @Warmup(iterations = 3, time = 2)
    @Measurement(iterations = 5, time = 3)
    @Fork(1)
    public void recordStats(State s, org.openjdk.jmh.infra.Blackhole bh) {
        var stats = s.ctx.getStatistics();
        stats.recordIn(byte[].class, 1, s.item.length);
        stats.recordOut(byte[].class, 1, s.item.length);
        bh.consume(stats.getInCount(byte[].class));
    }

    /** The full-path shape — the pre-P1-7 code (the before side of the {@code recordStats} pair). */
    @Benchmark
    @BenchmarkMode(Mode.AverageTime)
    @OutputTimeUnit(TimeUnit.NANOSECONDS)
    @Warmup(iterations = 3, time = 2)
    @Measurement(iterations = 5, time = 3)
    @Fork(1)
    public void recordStatsFull(State s, org.openjdk.jmh.infra.Blackhole bh) {
        var stats = s.ctx.getStatistics();
        stats.recordInFull(byte[].class, 1, s.item.length);
        stats.recordOutFull(byte[].class, 1, s.item.length);
        bh.consume(stats.getInCount(byte[].class));
    }

    /** The no-filter consume with statistics DISABLED (opt_2 P1-7): bounds the statistics contribution to the consume path. */
    @Benchmark
    @BenchmarkMode(Mode.AverageTime)
    @OutputTimeUnit(TimeUnit.NANOSECONDS)
    @Warmup(iterations = 3, time = 2)
    @Measurement(iterations = 5, time = 3)
    @Fork(1)
    public void consumeNoFiltersStatsOff(State s, org.openjdk.jmh.infra.Blackhole bh) {
        s.statsOffDP.consume(s.ctx, s.item);
        bh.consume(1);
    }

    /** Allocation traffic per recordIn+recordOut (P1-7 fast path). */
    @Benchmark
    @BenchmarkMode(Mode.AverageTime)
    @OutputTimeUnit(TimeUnit.NANOSECONDS)
    @Warmup(iterations = 3, time = 2)
    @Measurement(iterations = 5, time = 3)
    @Fork(1)
    public double recordStatsAlloc(State s, org.openjdk.jmh.infra.Blackhole bh) {
        var stats = s.ctx.getStatistics();
        stats.recordIn(byte[].class, 1, s.item.length);
        stats.recordOut(byte[].class, 1, s.item.length);
        bh.consume(stats.getInCount(byte[].class));
        return 0.0;
    }
}
