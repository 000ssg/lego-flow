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
 * loses a wake, reorders bytes, or stalls a parked reader. The per-call
 * receive budgets are fast-fail hang detectors for a load-free
 * µs-scale handoff — the D-38 30 s load-tolerance scale does not apply
 * to this micro-suite (no full-graph parallel load behind it).
 */
class PipelineByteTransportSpscHandoffTest {

    private static final long JOIN_BUDGET_MS = 60_000;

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
                    // every round is a real park/unpark handoff.
                    if (!window.tryAcquire(1, 30, TimeUnit.SECONDS)) {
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
                    int n = transport.receiveWithTimeout(dst, 5, TimeUnit.SECONDS);
                    if (n < 0) break; // EOF after close — all bytes delivered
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
                    int n = transport.receiveWithTimeout(dst, 5, TimeUnit.SECONDS);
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
                    int n = transport.receiveWithTimeout(dst, 5, TimeUnit.SECONDS);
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
                result.set(transport.receiveWithTimeout(dst, 5, TimeUnit.SECONDS));
            } catch (Throwable t) {
                consumerError.set(t);
            }
        });
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(200); // race setup: let the reader park on the empty ring
        long t0 = System.nanoTime();
        wake.accept(transport);
        consumer.join(JOIN_BUDGET_MS);
        long wakeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        assertThat(consumer.isAlive()).as("consumer finished").isFalse();
        assertThat(consumerError.get()).as("consumer").isNull();
        assertThat(result.get()).as("receive result after wake").isEqualTo(-1);
        assertThat(wakeMs).as("wake must not wait out the 5 s budget")
                .isLessThan(2000);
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
                results[0] = transport.receiveWithTimeout(dst, 5, TimeUnit.SECONDS);
                pattern.check(dst);
                dst.clear(); // a full buffer returns 0 without touching the ring
                results[1] = transport.receiveWithTimeout(dst, 5, TimeUnit.SECONDS);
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
                transport.receiveWithTimeout(dst, 10, TimeUnit.SECONDS);
                interruptedAfter.set(Thread.currentThread().isInterrupted());
            } catch (Throwable t) {
                consumerError.set(t);
            }
        });
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(200); // let the reader park
        long t0 = System.nanoTime();
        consumer.interrupt();
        consumer.join(JOIN_BUDGET_MS);
        long exitMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        assertThat(consumer.isAlive()).as("consumer finished").isFalse();
        assertThat(consumerError.get()).as("consumer").isNull();
        assertThat(exitMs).as("interrupted wait exits fast, not at the 10 s budget")
                .isLessThan(2000);
        assertThat(interruptedAfter.get()).as("interrupt flag preserved").isTrue();
    }
}
