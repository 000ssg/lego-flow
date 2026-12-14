package ssg.legoflow.service.channel;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;

/**
 * Regression tests for the outbound drain contract of
 * {@link PipelineByteTransport}: {@code send()} is enqueue-only — the
 * selector thread performs the write asynchronously in {@code onWrite} —
 * so a one-shot connection that closes right after its final message
 * (DNS-over-TCP: the server answers, then closes) must
 * {@link PipelineByteTransport#flush(long, TimeUnit)} before close.
 * Without it, {@code close()} cleared the queue and the peer's last
 * message was silently discarded (the DNS TCP-fallback client received a
 * bare EOF instead of the untruncated answer — WIP.md D-12).
 */
class PipelineByteTransportFlushTest {

    @Test
    @DisplayName("flush waits until the selector-side onWrite drains the queue")
    void testFlushWaitsForDrain() throws Exception {
        var channel = new StubChannel();
        var transport = new PipelineByteTransport(channel);
        try {
            transport.send(ByteBuffer.wrap("0123456789".getBytes(StandardCharsets.UTF_8)));
            assertThat(transport.getOutboundQueueSize()).isEqualTo(1);

            var result = new boolean[]{false};
            var flusher = new Thread(() -> {
                result[0] = transport.flush(5000, TimeUnit.MILLISECONDS);
            });
            flusher.start();
            Thread.sleep(100); // let flush park on the non-empty queue

            transport.onWrite(channel); // the selector thread's dispatch
            flusher.join(5000);

            assertThat(flusher.isAlive()).isFalse();
            assertThat(result[0]).isTrue();
            assertThat(transport.getOutboundQueueSize()).isEqualTo(0);
        } finally {
            transport.close();
        }
    }

    @Test
    @DisplayName("flush on an empty queue returns immediately")
    void testFlushEmptyQueueReturnsImmediately() {
        var channel = new StubChannel();
        var transport = new PipelineByteTransport(channel);
        try {
            long startNanos = System.nanoTime();
            assertThat(transport.flush(1000, TimeUnit.MILLISECONDS)).isTrue();
            assertThat((System.nanoTime() - startNanos) / 1_000_000).isLessThan(500);
        } finally {
            transport.close();
        }
    }

    @Test
    @DisplayName("flush times out when the write is never dispatched")
    void testFlushTimesOutWhenSelectorNeverDrains() {
        var channel = new StubChannel();
        var transport = new PipelineByteTransport(channel);
        try {
            transport.send(ByteBuffer.wrap("abc".getBytes(StandardCharsets.UTF_8)));

            long startNanos = System.nanoTime();
            assertThat(transport.flush(300, TimeUnit.MILLISECONDS)).isFalse();
            assertThat((System.nanoTime() - startNanos) / 1_000_000).isGreaterThanOrEqualTo(250);
            assertThat(transport.getOutboundQueueSize()).isEqualTo(1); // still queued
        } finally {
            transport.close();
        }
    }

    @Test
    @DisplayName("Partial drains requeue at the head; flush waits for the whole message")
    void testFlushSurvivesPartialDrain() throws Exception {
        var channel = new StubChannel();
        var transport = new PipelineByteTransport(channel);
        try {
            transport.send(ByteBuffer.wrap(new byte[10]));

            // First drain accepts only part of the buffer (socket backpressure).
            channel.allow(4);
            transport.onWrite(channel);
            assertThat(transport.getOutboundQueueSize()).isEqualTo(1);

            var result = new boolean[]{false};
            var flusher = new Thread(() -> {
                result[0] = transport.flush(5000, TimeUnit.MILLISECONDS);
            });
            flusher.start();
            Thread.sleep(100); // let flush park

            // Next writable event drains the rest.
            channel.allow(Integer.MAX_VALUE);
            transport.onWrite(channel);

            flusher.join(5000);

            assertThat(flusher.isAlive()).isFalse();
            assertThat(result[0]).isTrue();
            assertThat(transport.getOutboundQueueSize()).isEqualTo(0);
        } finally {
            transport.close();
        }
    }

    @Test
    @DisplayName("A peer close after the drain (one-shot teardown) is still a successful flush")
    void testFlushSucceedsWhenPeerClosedAfterDrain() {
        var channel = new StubChannel();
        var transport = new PipelineByteTransport(channel);
        try {
            transport.send(ByteBuffer.wrap("answer".getBytes(StandardCharsets.UTF_8)));
            transport.onWrite(channel); // full drain — every byte on the wire

            // The benign DNS-over-TCP teardown: the client read the full
            // response and closed before the server's flush ran — the close
            // (via the onDisconnect path) must not turn the flush into a
            // failure (observed: spurious "not fully flushed" warnings).
            transport.close();
            assertThat(transport.flush(100, TimeUnit.MILLISECONDS)).isTrue();
        } finally {
            transport.close();
        }
    }

    @Test
    @DisplayName("A close with bytes still queued discarded them — flush reports failure")
    void testFlushFailsWhenClosedWithPendingBytes() {
        var channel = new StubChannel();
        var transport = new PipelineByteTransport(channel);
        try {
            transport.send(ByteBuffer.wrap("lost".getBytes(StandardCharsets.UTF_8)));
            transport.close(); // clears the queue — the bytes never reached the wire

            assertThat(transport.flush(100, TimeUnit.MILLISECONDS)).isFalse();
        } finally {
            transport.close();
        }
    }

    /** Channel whose {@code write} is throttled to a caller-chosen byte count. */
    private static class StubChannel implements DataChannel {
        private volatile boolean open = true;
        private volatile int maxBytesPerWrite = Integer.MAX_VALUE;

        void allow(int n) { maxBytesPerWrite = n; }

        @Override
        public int read(ByteBuffer dst) { return 0; }

        @Override
        public int write(ByteBuffer src) {
            int n = Math.min(src.remaining(), maxBytesPerWrite);
            src.position(src.position() + n);
            return n;
        }

        @Override
        public boolean isOpen() { return open; }

        @Override
        public void close() { open = false; }

        @Override
        public SelectionKey getSelectionKey() { return null; }
    }
}
