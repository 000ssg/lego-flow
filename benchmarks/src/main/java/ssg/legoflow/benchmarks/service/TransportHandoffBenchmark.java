package ssg.legoflow.benchmarks.service;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Group;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Warmup;
import ssg.legoflow.service.channel.DataChannel;
import ssg.legoflow.service.channel.PipelineByteTransport;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Phase-2 instruments for the service-branch transport hot sections
 * (PERFORMANCE_IMPROVEMENTS_2.md §3, P2-11): the inbound ring handoff
 * (P0-3), the outbound send-copy allocation (P1-4), the outbound drain
 * thread-hop (P0-1), and the line-receive park cycles (P1-5).
 *
 * <p>The shapes mirror the production discipline exactly: one producer
 * (the selector thread) feeding {@code onRead}, one consumer (the
 * protocol virtual thread) parked in the transport's wait section.
 * Each P-item's change is measured in the SAME benchmark — the group
 * names are stable across the optimization phases, so the before/after
 * pairs land in the opt_2 WIP ledger.
 *
 * <p><b>Group-benchmark tail rule.</b> JMH's generated group loop is
 * {@code do { op() } while (!isDone)} on a time window, and JMH 1.37
 * exposes NO iteration-end signal to user code ({@code Control} has only
 * the startMeasurement/stopMeasurement flags; the peer thread is ALIVE
 * at the tail — parked at the preTearDown barrier or already in the next
 * phase's state). So a paced wait that depends on the peer can neither
 * run unbounded (it parks until JMH's 10-minute interrupt) nor detect
 * the tail by peer liveness. The only robust shape: every paced wait is
 * bounded to {@link #PAUSE_BUDGET} and returns early when the budget
 * exhausts. Steady-state waits are microsecond-scale, so the budget
 * bites only (a) at the iteration tail — where graceful exit is correct
 * (cost: ≤ budget per phase boundary), or (b) after a peer stall ≥
 * budget — where a short iteration is the honest outcome (no assert:
 * tail and stall are indistinguishable from user code; JMH's own
 * interrupt stays the backstop).
 *
 * <p>Baseline (pre-optimization) results: doc/plans/opt_2/WIP.md B-1.
 */
public class TransportHandoffBenchmark {

    static final int CHUNK = 1024;

    /** Budget for one paced wait: 3 × 1 s attempts (see the class javadoc). */
    static final int PAUSE_BUDGET = 3;

    /**
     * I/O-free channel: the stub accepts every write (the socket-ready
     * case), reads are not part of these sections, and a null selection
     * key makes {@code registerOps} a no-op (the same rig
     * {@code PipelineTransportTest} runs on).
     */
    static final class NoopChannel implements DataChannel {
        private volatile boolean open = true;
        @Override public int read(ByteBuffer buffer) { return 0; }
        @Override public int write(ByteBuffer buffer) {
            int n = buffer.remaining();
            buffer.position(buffer.limit());
            return n;
        }
        @Override public boolean isOpen() { return open; }
        @Override public SelectionKey getSelectionKey() { return null; }
        @Override public void close() { open = false; }
    }

    /**
     * Exposes the transport's wait section to the consumer-side
     * benchmarks — the exact production consumer step (park, then fetch)
     * without the {@code receiveWithTimeout} deadline bookkeeping, so the
     * measured op is the handoff itself. P0-3: this is the SPSC flag +
     * {@code LockSupport} park the Semaphore handoff was replaced with —
     * the same op shape, so the before/after pair isolates the mechanism.
     */
    static final class MeasuredTransport extends PipelineByteTransport {
        MeasuredTransport(DataChannel channel) {
            super(channel);
        }

        boolean acquireForRead(long timeoutMs) {
            return waitForData(timeoutMs);
        }
    }

    /**
     * Bounded paced wait (the tail rule, class javadoc): 3 × 1 s
     * attempts; a fresh success returns true, an exhausted budget
     * returns false (graceful op exit).
     */
    private static boolean waitFor(java.util.function.Supplier<Boolean> attempt) {
        for (int i = 0; i < PAUSE_BUDGET; i++) {
            if (attempt.get()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Inbound handoff: one 1 KB chunk transferred producer → consumer.
     * Lockstep pacing ({@code window} = 1): the producer may lead by at most
     * one chunk, so the consumer is PARKED exactly as in production — the
     * measured op is one real park/unpark handoff, not a full-ring push.
     * The pacing semaphore is a constant added to both sides of every
     * before/after comparison, so the diff isolates the transport hop.
     */
    @org.openjdk.jmh.annotations.State(Scope.Benchmark)
    public static class InboundState {
        NoopChannel channel = new NoopChannel();
        MeasuredTransport transport = new MeasuredTransport(channel);
        ByteBuffer src = ByteBuffer.allocate(CHUNK);
        ByteBuffer dst = ByteBuffer.allocate(CHUNK);
        final java.util.concurrent.Semaphore window = new java.util.concurrent.Semaphore(1);

        @org.openjdk.jmh.annotations.Setup
        public void setup() {
            src.clear();
            dst.clear();
        }

        @org.openjdk.jmh.annotations.TearDown
        public void teardown() {
            transport.close();
        }
    }

    /**
     * P0-3 before/after pair (opt_2 WIP B-1): the same op shape measures
     * the Semaphore handoff (baseline) and the SPSC flag + park handoff
     * (post-phase). One producer thread + one consumer thread (1:1 — the
     * group default; the window pacing requires exactly one of each per
     * iteration).
     */
    @Benchmark
    @BenchmarkMode(Mode.Throughput)
    @Group("inboundHandoff")
    public void inboundProducer(InboundState s, org.openjdk.jmh.infra.Blackhole bh) throws InterruptedException {
        // Lockstep: wait for the consumer to drain the previous chunk.
        // Steady-state wait is microsecond-scale; the bounded budget bites
        // only at the iteration tail (peer left its loop) or after a peer
        // stall — both exit gracefully (tail rule, class javadoc).
        if (!waitFor(() -> {
            try {
                return s.window.tryAcquire(1, 1000, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        })) {
            return;
        }
        s.src.clear();
        s.transport.onRead(s.channel, s.src);
        bh.consume(CHUNK);
    }

    @Benchmark
    @BenchmarkMode(Mode.Throughput)
    @Group("inboundHandoff")
    public void inboundConsumer(InboundState s) {
        // Steady-state lockstep: the producer's onRead precedes this op's
        // acquire. The bounded budget covers the iteration tail and peer
        // stalls with a graceful exit (tail rule, class javadoc).
        if (!waitFor(() -> s.transport.acquireForRead(1000))) {
            return;
        }
        s.transport.fetch(s.dst);
        if (s.dst.position() >= s.dst.capacity()) {
            s.dst.clear(); // steady-state: every acquire carried a full chunk
        }
        s.window.release();
    }

    /** Outbound send-copy allocation traffic (P1-4). */
    @org.openjdk.jmh.annotations.State(Scope.Benchmark)
    public static class SendState {
        NoopChannel channel = new NoopChannel();
        MeasuredTransport transport = new MeasuredTransport(channel);
        ByteBuffer payload = ByteBuffer.allocate(CHUNK);

        @org.openjdk.jmh.annotations.Setup
        public void setup() {
            byte[] b = new byte[CHUNK];
            for (int i = 0; i < CHUNK; i++) b[i] = (byte) (i % 128);
            payload.put(b);
            payload.flip();
        }
    }

    /**
     * Bytes allocated per send of a 1 KB payload (the Phase-10 mandatory
     * copy). Allocation traffic is read from the {@code --prof gc}
     * {@code gc.alloc.rate.norm} column when the suite runs (JMH 1.37 has
     * no Allocation mode; its built-in allocation profiler is the
     * {@code gc} profiler).
     *
     * <p>The op is the full production round trip: {@code send} enqueues
     * the copy, {@code onWrite} (the P0-1 inline drain) writes it out —
     * NoopChannel is the socket-ready case — and is where the pooled copy
     * comes back to the pool. P1-4: the steady-state loop MUST run through
     * onWrite, because that is where the pooled array is returned; the
     * Phase-B shape (drain via the {@code getOutboundQueue()} test helper)
     * bypassed the release and would starve the pool, so the baseline row
     * was re-measured in this shape the same day (opt_2 WIP B-1).
     */
    @Benchmark
    @BenchmarkMode(Mode.AverageTime)
    @OutputTimeUnit(TimeUnit.NANOSECONDS)
    public double sendCopyAlloc(SendState s, org.openjdk.jmh.infra.Blackhole bh) {
        s.payload.clear();
        s.transport.send(s.payload);
        s.transport.onWrite(s.channel);
        bh.consume(CHUNK);
        return 0.0;
    }

    /** Outbound drain: the queue-drain body, inline vs via the task hop (P0-1). */
    @org.openjdk.jmh.annotations.State(Scope.Benchmark)
    public static class DrainState {
        static final int BATCH = 4;
        NoopChannel channel = new NoopChannel();
        MeasuredTransport transport = new MeasuredTransport(channel);
        ByteBuffer[] payloads = new ByteBuffer[BATCH];
        ExecutorService processingPool = Executors.newVirtualThreadPerTaskExecutor();

        @org.openjdk.jmh.annotations.Setup
        public void setup() {
            for (int i = 0; i < BATCH; i++) {
                var buf = ByteBuffer.allocate(CHUNK);
                buf.put((byte) i);
                buf.flip();
                payloads[i] = buf;
            }
        }

        @org.openjdk.jmh.annotations.TearDown
        public void teardown() {
            processingPool.close();
        }
    }

    private static void seed(DrainState s) {
        for (var payload : s.payloads) {
            payload.clear();
            s.transport.send(payload);
        }
    }

    /** Baseline shape: the drain body (bounded socket-ready write loop). */
    @Benchmark
    @BenchmarkMode(Mode.AverageTime)
    @OutputTimeUnit(TimeUnit.MICROSECONDS)
    public double drainInline(DrainState s, org.openjdk.jmh.infra.Blackhole bh) {
        seed(s);
        s.transport.onWrite(s.channel);
        bh.consume(DrainState.BATCH);
        return 0.0;
    }

    /** Baseline shape: the writable-event task submission on top of the drain. */
    @Benchmark
    @BenchmarkMode(Mode.AverageTime)
    @OutputTimeUnit(TimeUnit.MICROSECONDS)
    public double drainViaPool(DrainState s, org.openjdk.jmh.infra.Blackhole bh) throws Exception {
        seed(s);
        s.processingPool.submit(() -> s.transport.onWrite(s.channel)).get();
        bh.consume(DrainState.BATCH);
        return 0.0;
    }

    /**
     * Line receive (P1-5): a 3-chunk reply line, the line-protocol reader
     * shape. Chunk-level pacing ({@code chunkWindow} = 1) keeps at most ONE
     * chunk in the ring, so the consumer's {@code receiveWithTimeout} returns
     * a true short read and PARKS once per chunk — the exact cost P1-5's
     * idle-drain removes. Producer ops = consumer ops = lines.
     */
    @org.openjdk.jmh.annotations.State(Scope.Benchmark)
    public static class LineState {
        static final int LINE_CHUNKS = 3;
        NoopChannel channel = new NoopChannel();
        MeasuredTransport transport = new MeasuredTransport(channel);
        ByteBuffer src = ByteBuffer.allocate(CHUNK);
        ByteBuffer dst = ByteBuffer.allocate(CHUNK * LINE_CHUNKS);
        final java.util.concurrent.Semaphore chunkWindow = new java.util.concurrent.Semaphore(1);

        @org.openjdk.jmh.annotations.Setup
        public void setup() {
            src.clear();
            dst.clear();
        }

        @org.openjdk.jmh.annotations.TearDown
        public void teardown() {
            transport.close();
        }
    }

    @Benchmark
    @BenchmarkMode(Mode.Throughput)
    @Group("receiveLine")
    public void lineProducer(LineState s, org.openjdk.jmh.infra.Blackhole bh) throws InterruptedException {
        for (int c = 0; c < LineState.LINE_CHUNKS; c++) {
            // Bounded wait for the consumer to drain the previous chunk
            // (tail rule, class javadoc): the steady-state wait is
            // microsecond-scale; an exhausted budget means the consumer
            // left its loop (tail) or stalled — exit mid-line, and the
            // consumer's own budgeted receive exits the partial line.
            if (!waitFor(() -> {
                try {
                    return s.chunkWindow.tryAcquire(1, 1000, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            })) {
                return;
            }
            s.src.clear();
            s.transport.onRead(s.channel, s.src);
        }
        bh.consume(LineState.LINE_CHUNKS);
    }

    @Benchmark
    @BenchmarkMode(Mode.Throughput)
    @Group("receiveLine")
    public void lineConsumer(LineState s) {
        s.dst.clear();
        int got = 0;
        int silenceRounds = 0;
        while (got < LineState.LINE_CHUNKS * CHUNK) {
            // A steady-state round is microsecond-scale, so ANY silence is
            // anomalous; allow PAUSE_BUDGET 1 s rounds before concluding
            // the producer left its loop (tail) or stalled — a partial
            // line is the honest outcome (tail rule, class javadoc).
            int n = s.transport.receiveWithTimeout(s.dst, 1000, TimeUnit.MILLISECONDS);
            if (n > 0) {
                got += n;
                // Release per CHUNK consumed (a call may fetch several
                // chunks at once when the producer was ahead) — the
                // window tracks chunks.
                s.chunkWindow.release(n / CHUNK);
                silenceRounds = 0;
            } else if (++silenceRounds >= PAUSE_BUDGET) {
                return;
            }
        }
    }

    /**
     * P1-5 park-cycle counter: every WAIT-SECTION ENTRY (the park cycle —
     * pre-park clear + park) is one increment, whatever slices the entry
     * parks in. Only the consumer thread ever waits, so the consumer-side
     * per-op delta is the op's park-cycle count.
     */
    static final class CountingTransport extends PipelineByteTransport {
        final java.util.concurrent.atomic.AtomicLong waitEntries = new java.util.concurrent.atomic.AtomicLong();
        CountingTransport(DataChannel channel) {
            super(channel);
        }
        @Override
        protected boolean waitForData(long timeoutMs) {
            waitEntries.incrementAndGet();
            return super.waitForData(timeoutMs);
        }
    }

    /**
     * Line receive, BURST regime (P1-5 before/after pair): the producer may
     * run a full line ahead ({@code chunkWindow} = LINE_CHUNKS) and spaces
     * the chunks ~1 ms apart — a segmented reply line, the regime where the
     * reader parks across the inter-chunk gaps. The unchanged
     * {@code receiveLine} group (window = 1) models the one-chunk-at-a-time
     * shape; this regime is where the idle gate pays (a reader parked in
     * one call across the gaps instead of re-entering the wait section per
     * short read). Both consumers read the SAME 3-chunk line through the
     * counting transport, so the wait-entry totals are the park-cycle
     * count the doc asks for. The per-line wall time is producer-paced
     * (2 × ~1 ms chunk gaps), so lines/s measures the regime, not the
     * reader; the reader delta shows in the per-op wait entries and in the
     * protocol A/B (smtp/imap) where the reader machinery per short read
     * is the cost.
     */
    @org.openjdk.jmh.annotations.State(Scope.Benchmark)
    public static class LineBurstState {
        static final int LINE_CHUNKS = 3;
        static final long CHUNK_GAP_MS = 1;
        static final int IDLE_MS = 50;
        NoopChannel channel = new NoopChannel();
        CountingTransport transport = new CountingTransport(channel);
        ByteBuffer src = ByteBuffer.allocate(CHUNK);
        ByteBuffer dst = ByteBuffer.allocate(CHUNK * LINE_CHUNKS);
        final java.util.concurrent.Semaphore chunkWindow = new java.util.concurrent.Semaphore(LINE_CHUNKS);
        final java.util.concurrent.atomic.AtomicLong parkCyclesTotal = new java.util.concurrent.atomic.AtomicLong();
        final java.util.concurrent.atomic.AtomicLong linesDone = new java.util.concurrent.atomic.AtomicLong();
        final java.util.concurrent.atomic.AtomicLong recvCallsTotal = new java.util.concurrent.atomic.AtomicLong();

        @org.openjdk.jmh.annotations.Setup
        public void setup() {
            src.clear();
            dst.clear();
        }

        @org.openjdk.jmh.annotations.TearDown
        public void teardown() {
            transport.close();
            long lines = linesDone.get();
            if (lines > 0) {
                System.out.printf("EVAL receiveLine wait_entries_per_line %.3f calls_per_line %.3f%n",
                        (double) parkCyclesTotal.get() / lines,
                        (double) recvCallsTotal.get() / lines);
            }
        }
    }

    /** One burst line: acquire the window per chunk, push, space.
     *  Returns false on a budget-exhausted tail exit (class javadoc). */
    private static boolean burstLine(LineBurstState s) throws InterruptedException {
        for (int c = 0; c < LineBurstState.LINE_CHUNKS; c++) {
            if (!waitFor(() -> {
                try {
                    return s.chunkWindow.tryAcquire(1, 1000, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            })) {
                return false;
            }
            s.src.clear();
            s.transport.onRead(s.channel, s.src);
            if (c < LineBurstState.LINE_CHUNKS - 1) {
                Thread.sleep(LineBurstState.CHUNK_GAP_MS);
            }
        }
        return true;
    }

    @Benchmark
    @BenchmarkMode(Mode.Throughput)
    @Group("receiveLineCurrentBurst")
    public void burstCurrentProducer(LineBurstState s, org.openjdk.jmh.infra.Blackhole bh) throws InterruptedException {
        burstLine(s);
        bh.consume(LineBurstState.LINE_CHUNKS);
    }

    @Benchmark
    @BenchmarkMode(Mode.Throughput)
    @Group("receiveLineCurrentBurst")
    public void burstCurrentConsumer(LineBurstState s) {
        s.dst.clear();
        long w0 = s.transport.waitEntries.get();
        int got = 0;
        int silenceRounds = 0;
        while (got < LineBurstState.LINE_CHUNKS * CHUNK) {
            s.recvCallsTotal.incrementAndGet();
            int n = s.transport.receiveWithTimeout(s.dst, 1000, TimeUnit.MILLISECONDS);
            if (n > 0) {
                got += n;
                s.chunkWindow.release(n / CHUNK);
                silenceRounds = 0;
            } else if (++silenceRounds >= PAUSE_BUDGET) {
                break;
            }
        }
        s.parkCyclesTotal.addAndGet(s.transport.waitEntries.get() - w0);
        if (got == LineBurstState.LINE_CHUNKS * CHUNK) {
            s.linesDone.incrementAndGet();
        }
    }

    @Benchmark
    @BenchmarkMode(Mode.Throughput)
    @Group("receiveLineIdle")
    public void burstIdleProducer(LineBurstState s, org.openjdk.jmh.infra.Blackhole bh) throws InterruptedException {
        burstLine(s);
        bh.consume(LineBurstState.LINE_CHUNKS);
    }

    @Benchmark
    @BenchmarkMode(Mode.Throughput)
    @Group("receiveLineIdle")
    public void burstIdleConsumer(LineBurstState s) {
        s.dst.clear();
        long w0 = s.transport.waitEntries.get();
        int got = 0;
        int silenceRounds = 0;
        while (got < LineBurstState.LINE_CHUNKS * CHUNK) {
            // One idle-drain call per batch: the quiet gap (IDLE_MS) ends
            // the read instead of a short-read re-entry per chunk.
            s.recvCallsTotal.incrementAndGet();
            int n = s.transport.receiveUntilIdle(s.dst, LineBurstState.IDLE_MS, 1000, TimeUnit.MILLISECONDS);
            if (n > 0) {
                got += n;
                s.chunkWindow.release(n / CHUNK);
                silenceRounds = 0;
            } else if (++silenceRounds >= PAUSE_BUDGET) {
                break; // producer left its loop (tail) — partial line
            }
        }
        s.parkCyclesTotal.addAndGet(s.transport.waitEntries.get() - w0);
        if (got == LineBurstState.LINE_CHUNKS * CHUNK) {
            s.linesDone.incrementAndGet();
        }
    }
}
