package ssg.legoflow.service.channel;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.assertj.core.api.Assertions.*;

/**
 * Regression tests for outbound byte-stream ordering in {@link PipelineByteTransport}.
 *
 * <p>The manager dispatches one {@code fireWrite} task per writable event, so
 * {@link PipelineByteTransport#onWrite} drains may run concurrently. Combined with
 * non-blocking socket writes that return a partial count (send buffer full), the
 * old tail-requeue of a partially written buffer corrupted the on-the-wire byte
 * stream (observed as "Invalid chacha20-poly1305 packet length" on the peer).
 * These tests pin the contract: the stream is exactly FIFO, head-ordered, even
 * with partial writes and overlapping drains.
 */
class PipelineByteTransportWriteOrderingTest {

    /**
     * Records every byte written and accepts at most {@code maxBytesPerWrite}
     * bytes per {@code write} call, simulating a socket whose send buffer is
     * partially full. {@code getSelectionKey} returns null so no selector is
     * needed.
     */
    private static final class PartialWriteChannel implements DataChannel {
        private final int maxBytesPerWrite;
        private final List<byte[]> chunks = new ArrayList<>();
        private final Object recordLock = new Object();
        private volatile boolean open = true;
        private volatile long receivedBytes;

        PartialWriteChannel(int maxBytesPerWrite) {
            this.maxBytesPerWrite = maxBytesPerWrite;
        }

        @Override
        public int read(ByteBuffer buffer) {
            return 0;
        }

        @Override
        public int write(ByteBuffer buffer) {
            int n = Math.min(maxBytesPerWrite, buffer.remaining());
            if (n == 0) return 0;
            byte[] chunk = new byte[n];
            buffer.get(chunk);
            synchronized (recordLock) {
                chunks.add(chunk);
            }
            receivedBytes += n;
            return n;
        }

        /** Total bytes written so far. */
        long receivedBytes() { return receivedBytes; }

        /** The concatenated write stream. */
        byte[] stream() {
            synchronized (recordLock) {
                int total = chunks.stream().mapToInt(c -> c.length).sum();
                var out = new byte[total];
                int pos = 0;
                for (var c : chunks) {
                    System.arraycopy(c, 0, out, pos, c.length);
                    pos += c.length;
                }
                return out;
            }
        }

        void closeNow() { open = false; }

        @Override
        public boolean isOpen() { return open; }

        @Override
        public SelectionKey getSelectionKey() { return null; }

        @Override
        public void close() { open = false; }
    }

    /** Deterministic partial writes: a single drain must keep head order. */
    @Test
    void testPartialWriteKeepsFifoOrder() {
        var channel = new PartialWriteChannel(3);
        var transport = new PipelineByteTransport(channel);

        byte[] a = {1, 2, 3, 4, 5, 6, 7, 8}; // 8 bytes > 3-byte writes
        byte[] b = {9, 10, 11, 12};
        transport.send(ByteBuffer.wrap(a));
        transport.send(ByteBuffer.wrap(b));

        // Drain as the selector would: fireWrite per writable event.
        for (int i = 0; i < 20 && transport.getOutboundQueueSize() > 0; i++) {
            transport.onWrite(channel);
        }
        assertThat(transport.getOutboundQueueSize()).isZero();

        assertThat(channel.stream()).isEqualTo(concat(a, b));
    }

    /** Concurrent drains must not interleave bytes out of order. */
    @Test
    void testConcurrentDrainsPreserveByteOrder() throws Exception {
        var channel = new PartialWriteChannel(2);
        var transport = new PipelineByteTransport(channel);

        // Packets of distinct tag bytes: packet i -> [i, 0xA0 ^ i, ...]
        int packets = 300;
        int packetSize = 17;
        byte[] expected = new byte[packets * packetSize];
        for (int i = 0; i < packets; i++) {
            var pkt = new byte[packetSize];
            for (int j = 0; j < packetSize; j++) {
                pkt[j] = (byte) ((i * 31 + j) & 0xFF);
            }
            System.arraycopy(pkt, 0, expected, i * packetSize, packetSize);
            transport.send(ByteBuffer.wrap(pkt));
        }

        var done = new CountDownLatch(2);
        var stop = new AtomicBoolean(false);
        var drainers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        for (int t = 0; t < 2; t++) {
            drainers.submit(() -> {
                while (!stop.get()) {
                    transport.onWrite(channel);
                }
                done.countDown();
            });
        }

        long deadline = System.currentTimeMillis() + 10_000;
        while (channel.receivedBytes() < expected.length && System.currentTimeMillis() < deadline) {
            Thread.sleep(1);
        }
        stop.set(true);
        // Finish draining whatever is left.
        for (int i = 0; i < 100 && transport.getOutboundQueueSize() > 0; i++) {
            transport.onWrite(channel);
        }
        assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
        drainers.close();

        assertThat(channel.receivedBytes()).isEqualTo(expected.length);
        assertThat(channel.stream()).isEqualTo(expected);
    }

    /** After close, queued bytes are discarded and writes no longer happen. */
    @Test
    void testCloseDiscardsQueued() {
        var channel = new PartialWriteChannel(1);
        var transport = new PipelineByteTransport(channel);
        transport.send(ByteBuffer.wrap(new byte[]{1, 2, 3}));
        transport.close();
        transport.onWrite(channel);
        assertThat(channel.receivedBytes()).isZero();
        assertThat(transport.isOpen()).isFalse();
    }

    private static byte[] concat(byte[]... arrays) {
        int total = 0;
        for (var a : arrays) total += a.length;
        var out = new byte[total];
        int pos = 0;
        for (var a : arrays) {
            System.arraycopy(a, 0, out, pos, a.length);
            pos += a.length;
        }
        return out;
    }
}
