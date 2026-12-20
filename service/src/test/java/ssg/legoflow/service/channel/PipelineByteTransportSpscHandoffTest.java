package ssg.legoflow.service.channel;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import static org.assertj.core.api.Assertions.*;

/**
 * P0-3 soak for the SPSC inbound handoff (volatile flag +
 * {@code LockSupport} park, the Semaphore this replaced): 100k
 * producer-fire × consumer-drain iterations with value-verified order,
 * burst coalescing through the ring's grow/compact path, and the wake
 * contract for EOF / close / interrupt while the reader is parked.
 *
 * <p>The one-writer (selector thread via {@code onRead}) / one-reader
 * (protocol thread via {@code receiveWithTimeout}) discipline is the
 * transport's contract; these tests pin that the new signaling never
 * loses a wake, reorders bytes, or stalls a parked reader.
 *
 * <p><b>Budgets ride the D-38/D-39 scale, not a "load-free micro-suite"
 * presumption.</b> This class runs in the {@code :lego-flow-service:test}
 * worker inside part c — under full-graph parallel load with the
 * documented 5–15 s virtual-thread dispatch regime (a 3 min whole-
 * machine stall has been observed, run 134701147783). Both handoff
 * sides are virtual threads, so a per-call wait budget shorter than
 * the regime is a load-dependent failure, not a hang detector: run
 * 136373492986's 5 s consumer budget expired while the producer
 * vthread was mid-stall (exactly one 1024-byte chunk short), and the
 * test read that as a lost wake. The budgets below therefore outlast
 * the regime (30 s scale; 90 s where a side must outlast the peer's
 * own 30 s+ budget, the D-39 client-outlasts-server shape), and the
 * wake-latency pins assert against the BUDGET (a lost wake burns the
 * full budget) with regime headroom, not against a µs-scale local
 * number.
 *
 * <p><b>The endpoint never reads -1 as EOF blindly.</b> The SPI's -1
 * is ambiguous (timeout OR EOF); the lockstep consumer distinguishes
 * via {@code isOpen()} and retries a timeout-while-open (a stalled
 * handoff, not the end of the stream). Run 136648972422's same
 * one-chunk-short signature was the SECOND shape of this coupling:
 * the producer's final {@code onRead} + {@code close()} ran in the
 * consumer's between-call gap under load (a vthread deschedule of
 * milliseconds, no 90 s stall — the whole job ran 2 m 55 s), the
 * consumer re-entered after the close, and the transport's entry
 * check returned -1 with 1024 bytes still buffered in the ring —
 * read as clean EOF, tail discarded. The transport now drains a
 * closed ring before -1 (pinned in
 * {@code PipelineByteTransportEofTest}), so this loop's retry path
 * terminates on the close's -1 with every byte delivered; a genuine
 * hang still burns the 180 s JOIN backstop instead of reading as a
 * shortfall.
 */
class PipelineByteTransportSpscHandoffTest {

    /** D-38 30 s load-tolerance scale: the receive/wake wait budgets
     *  (a vthread dispatch stall up to the documented 15 s regime must
     *  not read as a lost wake or a hang). */
    private static final long WAIT_BUDGET_S = 30;
    /** D-39 scale: outlasts the PEER's 30 s budget plus the dispatch
     *  regime (the lockstep consumer waits on the producer's window
     *  wait and vice versa — a whole-machine stall burns both budgets
     *  at once, so both sides ride 90 s). */
    private static final long LOCKSTEP_WAIT_BUDGET_S = 90;
    /** Class backstop: outlasts a single 90 s stall regime plus the
     *  run's remaining work (the 90 s / 120 s upnp latch/backstop
     *  shape, applied to the 100k-iteration run). */
    private static final long JOIN_BUDGET_MS = 180_000;

    /** Write-accepting, read-empty channel: the null selection key makes
     *  {@code registerOps} a no-op (the same rig {@code PipelineTransportTest} runs on). */
    static final class NoopChannel implements DataChannel {
        final AtomicBoolean open = new AtomicBoolean(true);
        @Override public int read(ByteBuffer buffer) { return 0; }
        @Override public int write(ByteBuffer buffer) {
            int n = buffer.remaining();
            buffer.position(buffer.limit());
            return n;
        }
        @Override public boolean isOpen() { return open.get(); }
        @Override public SelectionKey getSelectionKey() { return null; }
        @Override public void close() throws IOException { open.set(false); }
    }

    /**
     * Chunk-pattern checker: chunk {@code i} is filled with
     * {@code (byte)(i % 251)}; verifies exact value AND position for
     * every byte consumed (a reorder or drop fails instantly).
     */
    static final class Pattern {
        final int chunkSize;
        long pos;

        Pattern(int chunkSize) { this.chunkSize = chunkSize; }

        void check(ByteBuffer bytes) {
            bytes.flip(); // the receive filled from 0 — flip to read state
            while (bytes.hasRemaining()) {
                byte expected = (byte) ((pos / chunkSize) % 251);
                byte actual = bytes.get();
                if (actual != expected) {
                    throw new AssertionError("byte mismatch at stream position " + pos
                            + ": expected " + expected + " got " + actual);
                }
                pos++;
            }
        }

        byte[] chunk(int i) {
            byte[] b = new byte[chunkSize];
            java.util.Arrays.fill(b, (byte) (i % 251));
            return b;
        }
    }

    @Test
    void lockstepHandoff100kIterationsKeepsOrderAndNoLostWake() throws Exception {
        final int CHUNKS = 100_000;
        final int CHUNK = 1024;
        var channel = new NoopChannel();
        var transport = new PipelineByteTransport(channel);
        var pattern = new Pattern(CHUNK);
        var window = new Semaphore(1);
        var src = ByteBuffer.allocate(CHUNK);
        var producerDone = new CountDownLatch(1);
        var consumerDone = new CountDownLatch(1);
        var producedError = new AtomicReference<Throwable>();
        var consumed = new AtomicLong();
        var consumerError = new AtomicReference<Throwable>();

        var producer = Thread.ofVirtual().name("spsc-producer").start(() -> {
            try {
                for (int i = 0; i < CHUNKS; i++) {
                    // Lockstep: the producer may lead by at most one
                    // chunk, so the consumer is PARKED on most rounds —
                    // every round is a real park/unpark handoff. The
                    // window wait must outlast a whole-machine stall
                    // (90 s — the consumer's own wait budget, D-39).
                    if (!window.tryAcquire(1, LOCKSTEP_WAIT_BUDGET_S, TimeUnit.SECONDS)) {
                        throw new AssertionError("window budget exhausted at chunk " + i);
                    }
                    src.clear();
                    src.put(pattern.chunk(i));
                    src.flip();
                    transport.onRead(channel, src);
                }
            } catch (Throwable t) {
                producedError.set(t);
            } finally {
                transport.close(); // delivers the final drain, then -1
                producerDone.countDown();
            }
        });
        var consumer = Thread.ofVirtual().name("spsc-consumer").start(() -> {
            ByteBuffer dst = ByteBuffer.allocate(CHUNK);
            try {
                while (true) {
                    dst.clear();
                    // 90 s (D-39): must outlast the producer's 90 s
                    // window wait + the dispatch regime — a 5 s budget
                    // read a mid-stall producer as EOF (run
                    // 136373492986: one chunk short).
                    int n = transport.receiveWithTimeout(dst, LOCKSTEP_WAIT_BUDGET_S, TimeUnit.SECONDS);
                    if (n < 0) {
                        if (!transport.isOpen()) break; // closed — the close
                        // drain delivered every byte; this is the end
                        // (the SPI contract: -1 is ambiguous, callers
                        // distinguish via isOpen()).
                        // Timeout-while-open: a whole-machine stall burned
                        // the wait budget mid-handoff — NOT EOF. Retry: the
                        // producer's own 90 s window bounds its next
                        // handoff, the stalled chunk lands, and the
                        // close's tail drain delivers it before the next
                        // -1. A genuine hang burns the 180 s JOIN backstop
                        // instead of reading as a one-chunk shortfall.
                        continue;
                    }
                    pattern.check(dst);
                    consumed.addAndGet(n);
                    window.release();
                }
            } catch (Throwable t) {
                consumerError.set(t);
            } finally {
                consumerDone.countDown();
            }
        });

        assertThat(producerDone.await(JOIN_BUDGET_MS / 1000, TimeUnit.SECONDS))
                .as("producer finished").isTrue();
        assertThat(consumerDone.await(JOIN_BUDGET_MS / 1000, TimeUnit.SECONDS))
                .as("consumer finished").isTrue();
        producer.join(JOIN_BUDGET_MS);
        consumer.join(JOIN_BUDGET_MS);
        assertThat(producedError.get()).as("producer").isNull();
        assertThat(consumerError.get()).as("consumer").isNull();
        assertThat(consumed.get()).as("every byte delivered, in order")
                .isEqualTo((long) CHUNKS * CHUNK);
        assertThat(pattern.pos).isEqualTo((long) CHUNKS * CHUNK);
    }

    @Test
    void burstBiggerThanInitialRingDrainsInOrder() throws Exception {
        // 64 × 1 KB = 64 KB fills the initial ring exactly, so the burst
        // rides the grow/compact path of add() while the consumer drains
        // in 4 KB rounds — multiple wakes per drain cycle.
        final int CHUNKS = 64;
        final int CHUNK = 1024;
        var channel = new NoopChannel();
        var transport = new PipelineByteTransport(channel);
        var pattern = new Pattern(CHUNK);
        var src = ByteBuffer.allocate(CHUNK);
        // Fire the whole burst before the consumer's first round.
        for (int i = 0; i < CHUNKS; i++) {
            src.clear();
            src.put(pattern.chunk(i));
            src.flip();
            transport.onRead(channel, src);
        }
        transport.markEof();

        var consumerError = new AtomicReference<Throwable>();
        var consumer = Thread.ofVirtual().name("spsc-burst-consumer").start(() -> {
            ByteBuffer dst = ByteBuffer.allocate(4 * CHUNK);
            try {
                while (true) {
                    dst.clear();
                    int n = transport.receiveWithTimeout(dst, WAIT_BUDGET_S, TimeUnit.SECONDS);
                    if (n < 0) break;
                    pattern.check(dst);
                }
            } catch (Throwable t) {
                consumerError.set(t);
            }
        });
        consumer.join(JOIN_BUDGET_MS);
        assertThat(consumer.isAlive()).as("consumer finished").isFalse();
        assertThat(consumerError.get()).as("consumer").isNull();
        assertThat(pattern.pos).as("burst drained in order")
                .isEqualTo((long) CHUNKS * CHUNK);
    }

    @Test
    void repeatedFiresWhileReaderParkedAllDelivered() throws Exception {
        // Ten fires spaced 10 ms apart: the reader is parked between
        // most of them — each fire must land a wake the reader cannot
        // miss (the lost-wake window of the new flag/permit shape is
        // the regression risk this pins).
        final int CHUNKS = 10;
        final int CHUNK = 1024;
        var channel = new NoopChannel();
        var transport = new PipelineByteTransport(channel);
        var pattern = new Pattern(CHUNK);
        var src = ByteBuffer.allocate(CHUNK);
        var done = new CountDownLatch(1);
        var consumerError = new AtomicReference<Throwable>();

        var consumer = Thread.ofVirtual().name("spsc-paced-consumer").start(() -> {
            ByteBuffer dst = ByteBuffer.allocate(CHUNK);
            long got = 0;
            try {
                while (got < (long) CHUNKS * CHUNK) {
                    dst.clear();
                    // The consumer parks between the test thread's 10 ms-
                    // spaced fires — a starved fire (15 s regime) must not
                    // read as EOF (30 s scale).
                    int n = transport.receiveWithTimeout(dst, WAIT_BUDGET_S, TimeUnit.SECONDS);
                    if (n < 0) throw new AssertionError("EOF before full stream");
                    pattern.check(dst);
                    got += n;
                }
            } catch (Throwable t) {
                consumerError.set(t);
            } finally {
                done.countDown();
            }
        });
        for (int i = 0; i < CHUNKS; i++) {
            src.clear();
            src.put(pattern.chunk(i));
            src.flip();
            transport.onRead(channel, src);
            Thread.sleep(10); // fire pacing — the reader parks between fires
        }
        transport.markEof();
        assertThat(done.await(JOIN_BUDGET_MS / 1000, TimeUnit.SECONDS))
                .as("consumer drained all fires").isTrue();
        assertThat(consumerError.get()).as("consumer").isNull();
        assertThat(pattern.pos).isEqualTo((long) CHUNKS * CHUNK);
    }

    @Test
    void markEofWakesParkedReaderPromptly() throws Exception {
        assertParkedReaderWoken(t -> t.markEof());
    }

    @Test
    void closeWakesParkedReaderPromptly() throws Exception {
        assertParkedReaderWoken(PipelineByteTransport::close);
    }

    private static void assertParkedReaderWoken(
            java.util.function.Consumer<PipelineByteTransport> wake) throws Exception {
        var channel = new NoopChannel();
        var transport = new PipelineByteTransport(channel);
        var result = new AtomicInteger(Integer.MIN_VALUE);
        var consumerError = new AtomicReference<Throwable>();
        var started = new CountDownLatch(1);
        var consumer = Thread.ofVirtual().name("spsc-parked").start(() -> {
            ByteBuffer dst = ByteBuffer.allocate(1024);
            started.countDown();
            try {
                result.set(transport.receiveWithTimeout(dst, WAIT_BUDGET_S, TimeUnit.SECONDS));
            } catch (Throwable t) {
                consumerError.set(t);
            }
        });
        assertThat(started.await(WAIT_BUDGET_S, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(200); // race setup: let the reader park on the empty ring
        long t0 = System.nanoTime();
        wake.accept(transport);
        consumer.join(JOIN_BUDGET_MS);
        long wakeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        assertThat(consumer.isAlive()).as("consumer finished").isFalse();
        assertThat(consumerError.get()).as("consumer").isNull();
        assertThat(result.get()).as("receive result after wake").isEqualTo(-1);
        // The wake must arrive, but its LATENCY legitimately stretches to
        // the 15 s vthread dispatch regime under full-graph load — assert
        // against the BUDGET (a lost wake burns the full 30 s and reads as
        // -1 indistinguishably from a timeout), with regime headroom.
        assertThat(wakeMs).as("wake must not wait out the 30 s budget")
                .isLessThan(25_000);
    }

    @Test
    void bufferedBytesDeliveredBeforeEofMinusOne() throws Exception {
        var channel = new NoopChannel();
        var transport = new PipelineByteTransport(channel);
        var pattern = new Pattern(1024);
        var src = ByteBuffer.wrap(pattern.chunk(0));
        transport.onRead(channel, src);
        transport.markEof();

        var results = new int[2];
        var consumerError = new AtomicReference<Throwable>();
        var consumer = Thread.ofVirtual().name("spsc-buffered-eof").start(() -> {
            ByteBuffer dst = ByteBuffer.allocate(1024);
            try {
                results[0] = transport.receiveWithTimeout(dst, WAIT_BUDGET_S, TimeUnit.SECONDS);
                pattern.check(dst);
                dst.clear(); // a full buffer returns 0 without touching the ring
                results[1] = transport.receiveWithTimeout(dst, WAIT_BUDGET_S, TimeUnit.SECONDS);
            } catch (Throwable t) {
                consumerError.set(t);
            }
        });
        consumer.join(JOIN_BUDGET_MS);
        assertThat(consumer.isAlive()).as("consumer finished").isFalse();
        assertThat(consumerError.get()).as("consumer").isNull();
        assertThat(results[0]).as("buffered bytes delivered").isEqualTo(1024);
        assertThat(results[1]).as("drained, then immediate -1").isEqualTo(-1);
        assertThat(pattern.pos).isEqualTo(1024);
    }

    @Test
    void interruptedWaitExitsWithinOneParkSlice() throws Exception {
        // The old Semaphore wait returned on interrupt; LockSupport park
        // does not — the slice check must make an interrupted reader exit
        // within ~one slice, preserving the interrupt flag (contract).
        var channel = new NoopChannel();
        var transport = new PipelineByteTransport(channel);
        var started = new CountDownLatch(1);
        var interruptedAfter = new AtomicBoolean(false);
        var consumerError = new AtomicReference<Throwable>();
        var consumer = Thread.ofVirtual().name("spsc-interrupted").start(() -> {
            ByteBuffer dst = ByteBuffer.allocate(1024);
            started.countDown();
            try {
                transport.receiveWithTimeout(dst, WAIT_BUDGET_S, TimeUnit.SECONDS);
                interruptedAfter.set(Thread.currentThread().isInterrupted());
            } catch (Throwable t) {
                consumerError.set(t);
            }
        });
        assertThat(started.await(WAIT_BUDGET_S, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(200); // let the reader park
        long t0 = System.nanoTime();
        consumer.interrupt();
        consumer.join(JOIN_BUDGET_MS);
        long exitMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        assertThat(consumer.isAlive()).as("consumer finished").isFalse();
        assertThat(consumerError.get()).as("consumer").isNull();
        // The interrupt must reach the reader within one park slice —
        // but the slice itself stretches to the 15 s dispatch regime
        // under full-graph load (parkNanos is a floor, not a ceiling).
        // Assert against the BUDGET: a lost interrupt burns the full
        // 30 s and reads indistinguishably from a clean timeout.
        assertThat(exitMs).as("interrupted wait exits before the 30 s budget")
                .isLessThan(25_000);
        assertThat(interruptedAfter.get()).as("interrupt flag preserved").isTrue();
    }
}
