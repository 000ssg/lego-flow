package ssg.legoflow.service.channel;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import static org.assertj.core.api.Assertions.*;

/**
 * P1-5 regression for the idle-drain receive
 * ({@code ByteTransport.receiveUntilIdle} + the ring-native
 * {@code PipelineByteTransport} override): the quiet-gap contract
 * (first-byte wait = full budget, then one {@code idleMs} gap ends the
 * read), the EOF/close and interrupt exit paths, the dst-full stop, and
 * the generic SPI default layered over
 * {@link InMemoryByteTransport}.
 *
 * <p>The per-call budgets here are sized for the specific timing property
 * under test (a gap MUST be shorter/longer than the idle), not hang
 * detectors — a load-free loopback rig, the same shape as
 * {@code PipelineByteTransportSpscHandoffTest}.
 */
class PipelineByteTransportIdleDrainTest {

    /** Write-accepting, read-empty channel; the null selection key makes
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

    private static ByteBuffer bytes(char value, int n) {
        // put (NOT Arrays.fill on the backing array) — fill does not
        // advance the position, so a following flip would zero the limit.
        var b = ByteBuffer.allocate(n);
        b.put(filled(value, n));
        b.flip();
        return b;
    }

    /** Pushes {@code size} bytes of {@code value} onto the transport. */
    private static void push(PipelineByteTransport t, DataChannel ch, char value, int size) {
        t.onRead(ch, bytes(value, size));
    }

    private static byte[] filled(char value, int n) {
        byte[] b = new byte[n];
        java.util.Arrays.fill(b, (byte) value);
        return b;
    }

    private static byte[] concat(byte[]... parts) {
        int total = 0;
        for (var p : parts) total += p.length;
        byte[] out = new byte[total];
        int pos = 0;
        for (var p : parts) {
            System.arraycopy(p, 0, out, pos, p.length);
            pos += p.length;
        }
        return out;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void lineArrivingInThreeChunksReturnsInOneCall() throws Exception {
        var t = new PipelineByteTransport(new NoopChannel());
        var ch = t.getChannel();
        var start = new CountDownLatch(1);

        // Three chunks ~50 ms apart — each inside the 300 ms idle window,
        // so one call must deliver the whole line.
        var producer = new Thread(() -> {
            try {
                start.await();
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
            push(t, ch, 'a', 100);
            sleep(50);
            push(t, ch, 'b', 100);
            sleep(50);
            push(t, ch, 'c', 100);
        }, "idle-producer");
        producer.start();

        var dst = ByteBuffer.allocate(512);
        start.countDown();
        int n = t.receiveUntilIdle(dst, 300, 10_000, TimeUnit.MILLISECONDS);
        producer.join(10_000);

        assertThat(n).isEqualTo(300);
        dst.flip();
        assertThat(dst.remaining()).isEqualTo(300); // full line consumed
        var got = new byte[300]; // the buffer has spare capacity — read the
        dst.get(got);            // delivered 300, not the whole backing array
        assertThat(got)
                .isEqualTo(concat(
                        filled('a', 100), filled('b', 100), filled('c', 100)));
        // After the final chunk the reader must have waited out the idle
        // gap — the ring is empty and the transport is open.
        assertThat(t.peek()).isEqualTo(0);
        assertThat(t.isOpen()).isTrue();
    }

    @Test
    void quietGapLongerThanIdleEndsTheRead() throws Exception {
        var t = new PipelineByteTransport(new NoopChannel());
        var ch = t.getChannel();
        push(t, ch, 'a', 64);

        var dst = ByteBuffer.allocate(512);
        long t0 = System.nanoTime();
        // The next chunk lands 400 ms out — far past the 100 ms idle:
        // the call must return after chunk 'a' + ~100 ms, NOT 400 ms.
        var producer = new Thread(() -> {
            sleep(400);
            push(t, ch, 'b', 64);
        }, "idle-late-producer");
        producer.start();

        int n = t.receiveUntilIdle(dst, 100, 10_000, TimeUnit.MILLISECONDS);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
        producer.join(10_000);

        assertThat(n).isEqualTo(64);
        assertThat(elapsedMs).isBetween(80L, 380L); // idle-bound, not gap-bound
        assertThat(t.peek()).isEqualTo(64); // the late chunk is still queued

        // The follow-up call picks it up (a quiet peer, so it must return
        // promptly after the idle gap).
        dst.clear();
        int n2 = t.receiveUntilIdle(dst, 100, 10_000, TimeUnit.MILLISECONDS);
        assertThat(n2).isEqualTo(64);
        assertThat(dst.get(0)).isEqualTo((byte) 'b');
    }

    @Test
    void firstByteWaitHonorsFullTimeout() {
        var t = new PipelineByteTransport(new NoopChannel());
        var dst = ByteBuffer.allocate(64);

        long t0 = System.nanoTime();
        // Silent peer: idle (50 ms) must NOT bound the first-byte wait —
        // the full budget (500 ms) runs, then -1 with the transport open.
        int n = t.receiveUntilIdle(dst, 50, 500, TimeUnit.MILLISECONDS);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000;

        assertThat(n).isEqualTo(-1);
        assertThat(elapsedMs).isBetween(450L, 2000L);
        assertThat(t.isOpen()).isTrue();
    }

    @Test
    void overallBudgetBeatsIdleGate() {
        var t = new PipelineByteTransport(new NoopChannel());
        var ch = t.getChannel();
        push(t, ch, 'a', 32);

        var dst = ByteBuffer.allocate(64);
        // Idle (2 s) outlives the overall budget (150 ms): with one chunk
        // delivered the call must stop at the budget, not the idle gate.
        long t0 = System.nanoTime();
        int n = t.receiveUntilIdle(dst, 2_000, 150, TimeUnit.MILLISECONDS);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000;

        assertThat(n).isEqualTo(32);
        assertThat(elapsedMs).isBetween(130L, 900L);
    }

    @Test
    void eofDeliversBufferedDataThenMinusOne() {
        var t = new PipelineByteTransport(new NoopChannel());
        var ch = t.getChannel();
        push(t, ch, 'a', 64);
        push(t, ch, 'b', 32);
        t.markEof();

        var dst = ByteBuffer.allocate(256);
        int n = t.receiveUntilIdle(dst, 100, 1_000, TimeUnit.MILLISECONDS);
        assertThat(n).isEqualTo(96);

        dst.clear();
        assertThat(t.receiveUntilIdle(dst, 100, 1_000, TimeUnit.MILLISECONDS)).isEqualTo(-1);
        assertThat(t.hasReachedEof()).isTrue();
    }

    @Test
    void closeWithPendingDataDeliversItThenMinusOne() {
        var t = new PipelineByteTransport(new NoopChannel());
        var ch = t.getChannel();
        push(t, ch, 'x', 48);

        var dst = ByteBuffer.allocate(256);
        t.close();
        int n = t.receiveUntilIdle(dst, 100, 1_000, TimeUnit.MILLISECONDS);
        assertThat(n).isEqualTo(48);

        dst.clear();
        assertThat(t.receiveUntilIdle(dst, 100, 1_000, TimeUnit.MILLISECONDS)).isEqualTo(-1);
        assertThat(t.isOpen()).isFalse();
    }

    @Test
    void closedTransportWithNothingQueuedReturnsMinusOne() {
        var t = new PipelineByteTransport(new NoopChannel());
        t.close();
        var dst = ByteBuffer.allocate(64);
        assertThat(t.receiveUntilIdle(dst, 100, 1_000, TimeUnit.MILLISECONDS)).isEqualTo(-1);
    }

    @Test
    void dstFullStopsAtBufferLimit() {
        var t = new PipelineByteTransport(new NoopChannel());
        var ch = t.getChannel();
        push(t, ch, 'a', 64);
        push(t, ch, 'b', 64);

        // dst fits exactly one chunk: the call fills it and stops; the
        // second chunk stays in the ring for the next call.
        var dst = ByteBuffer.allocate(64);
        int n = t.receiveUntilIdle(dst, 100, 1_000, TimeUnit.MILLISECONDS);
        assertThat(n).isEqualTo(64);
        assertThat(dst.position()).isEqualTo(64);
        assertThat(t.peek()).isEqualTo(64);

        dst.clear();
        int n2 = t.receiveUntilIdle(dst, 100, 1_000, TimeUnit.MILLISECONDS);
        assertThat(n2).isEqualTo(64);
        assertThat(dst.get(0)).isEqualTo((byte) 'b');
    }

    @Test
    void idleMsZeroIsASingleShortRead() throws Exception {
        var t = new PipelineByteTransport(new NoopChannel());
        var ch = t.getChannel();
        push(t, ch, 'a', 32);

        var dst = ByteBuffer.allocate(256);
        // idleMs == 0: deliver what is in the ring now, do not wait for
        // the chunk that arrives 200 ms later.
        var producer = new Thread(() -> {
            sleep(200);
            push(t, ch, 'b', 32);
        }, "idle-zero-producer");
        producer.start();

        int n = t.receiveUntilIdle(dst, 0, 10_000, TimeUnit.MILLISECONDS);
        producer.join(10_000);

        assertThat(n).isEqualTo(32);
        assertThat(dst.get(0)).isEqualTo((byte) 'a');
        assertThat(t.peek()).isEqualTo(32);
    }

    @Test
    void interruptReturnsDeliveredBytesAndPreservesFlag() throws Exception {
        var t = new PipelineByteTransport(new NoopChannel());
        var ch = t.getChannel();
        var got = new AtomicReference<Integer>();
        var flag = new AtomicBoolean();

        var reader = new Thread(() -> {
            var dst = ByteBuffer.allocate(256);
            // Chunk 1 lands, then the peer goes silent — the idle gate
            // (2 s) outlives the interrupt, so the reader is in the idle
            // wait when main interrupts; the 10 ms park slice makes the
            // interrupt observable within one slice.
            int n = t.receiveUntilIdle(dst, 2_000, 30_000, TimeUnit.MILLISECONDS);
            got.set(n);
            flag.set(Thread.currentThread().isInterrupted());
        }, "idle-interrupted-reader");
        reader.start();

        push(t, ch, 'a', 64);
        sleep(400); // chunk 1 delivered, reader now in the idle wait
        reader.interrupt();
        reader.join(10_000);

        assertThat(got.get()).isEqualTo(64); // delivered bytes are returned, not lost
        assertThat(flag.get()).isTrue();    // the interrupt flag survives (contract)
    }

    @Test
    void inMemoryPairDefaultImplCoalescesChunkedLine() throws Exception {
        var pair = InMemoryByteTransport.createPair();
        pair[0].withTcpSemantics(InMemoryByteTransport.TcpSemantics.DEFAULT); // 256 B async chunks

        // 700 B → 3 chunks + a 252 B tail, delivered asynchronously
        pair[0].send(bytes('a', 700));

        var dst = ByteBuffer.allocate(1024);
        int n = pair[1].receiveUntilIdle(dst, 300, 5_000, TimeUnit.MILLISECONDS);
        assertThat(n).isEqualTo(700);

        // Nothing else is coming — the follow-up call must hit the idle
        // gap and return -1 with the transport still open (a silent peer
        // must not look like EOF).
        dst.clear();
        assertThat(pair[1].receiveUntilIdle(dst, 200, 5_000, TimeUnit.MILLISECONDS)).isEqualTo(-1);
        assertThat(pair[1].isOpen()).isTrue();
    }
}
