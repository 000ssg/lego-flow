package ssg.legoflow.service.channel;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;

/**
 * Regression tests for the end-of-data (EOF) semantics of
 * {@link PipelineByteTransport} and its stream view
 * ({@link ByteTransportStreamAdapter}).
 *
 * <p>Three production bugs are pinned here:
 * <ol>
 *   <li>A peer that closes the connection right after the final message
 *       (DNS-over-TCP: one request/response per connection, server closes
 *       after the response) used to make the blocked reader burn the full
 *       query timeout — the disconnect closed the transport and discarded
 *       the bytes already buffered in the ring. {@code markEof()} must let
 *       buffered bytes drain and then return -1 immediately.</li>
 *   <li>JDK 25's {@code InputStream.readNBytes} performs a trailing probe
 *       {@code read(b, off, 0)} after the final data read; the adapter must
 *       return 0 for a zero-length read per the {@code InputStream}
 *       contract — treating the 0 as "timed out while open" threw
 *       {@code SocketTimeoutException} after the data had been delivered.</li>
 *   <li>A writer whose {@code close()} lands in the reader's between-call
 *       gap (after its final {@code onRead}) flipped {@code open} while
 *       bytes were still buffered in the ring — the reader's next
 *       {@code receiveWithTimeout} entered after the close and its entry
 *       check returned -1 (clean EOF) without draining the tail (run
 *       136648972422: the 100k-iteration SPSC lockstep's final 1024-byte
 *       chunk). The same early return sat in the adapter's {@code read}.
 *       close() latches eof, so the buffered bytes are FINAL data — drain
 *       them, then -1.</li>
 * </ol>
 */
class PipelineByteTransportEofTest {

    private final StubChannel channel = new StubChannel();
    private final PipelineByteTransport transport = new PipelineByteTransport(channel);

    @AfterEach
    void tearDown() {
        transport.close();
    }

    private ByteTransportStreamAdapter adapter(long timeoutMs) {
        return new ByteTransportStreamAdapter(transport, timeoutMs);
    }

    @Test
    @DisplayName("Peer close after the final message: buffered data drains, then immediate EOF")
    void testEofAfterBufferedDataDeliversThenEnds() throws Exception {
        var in = adapter(5000).getInputStream();

        // The response arrives, then the server closes (DNS-over-TCP shape).
        transport.onRead(channel, ByteBuffer.wrap("the-response".getBytes()));
        transport.markEof();

        var buf = new byte[12];
        int n = in.read(buf, 0, 12);
        assertThat(n).isEqualTo(12);
        assertThat(new String(buf)).isEqualTo("the-response");

        // All data delivered — the next read is true EOF, not a timeout.
        assertThat(in.read(buf, 0, 1)).isEqualTo(-1);
    }

    @Test
    @DisplayName("Writer close after the final onRead: a reader that re-enters drains the tail, then EOF")
    void testCloseAfterBufferedDataDeliversThenEnds() throws Exception {
        // The writer's final onRead lands the last chunk, then close()
        // flips `open` — a reader whose next call ENTERS after the close
        // must still drain the buffered bytes before the -1 (the eof
        // contract: buffered bytes stay deliverable until drained — close
        // latches eof, so the tail is final data). The entry -1
        // short-circuit read that close as clean EOF and silently
        // discarded the tail: run 136648972422's 100k-iteration SPSC
        // lockstep lost its final 1024-byte chunk exactly there (the
        // producer's onRead + close ran in the consumer's between-call
        // gap under full-graph load). The markEof variant above never
        // reached this path — markEof leaves `open` set.
        transport.onRead(channel, ByteBuffer.wrap("the-final-tail".getBytes()));
        transport.close();

        var buf = ByteBuffer.allocate(14);
        int n = transport.receiveWithTimeout(buf, 5000, TimeUnit.MILLISECONDS);
        assertThat(n).as("tail drains before the close -1").isEqualTo(14);
        buf.flip();
        assertThat(new String(buf.array(), 0, 14)).isEqualTo("the-final-tail");

        assertThat(transport.receiveWithTimeout(buf.clear(), 5000, TimeUnit.MILLISECONDS))
                .as("then immediate -1").isEqualTo(-1);
    }

    @Test
    @DisplayName("Adapter read after writer close drains the tail, then EOF (socket semantics)")
    void testAdapterCloseAfterBufferedDataDeliversThenEnds() throws Exception {
        // The same close-after-data race through the stream view: read()
        // must deliver the buffered tail before -1 (the adapter's
        // documented socket contract: -1 only once all buffered bytes are
        // delivered), not short-circuit on isOpen() before the receive.
        var in = adapter(5000).getInputStream();
        transport.onRead(channel, ByteBuffer.wrap("tail-bytes".getBytes()));
        transport.close();

        var buf = new byte[10];
        assertThat(in.read(buf, 0, 10)).as("tail drains before the close -1").isEqualTo(10);
        assertThat(new String(buf)).isEqualTo("tail-bytes");
        assertThat(in.read(buf, 0, 1)).as("then immediate -1").isEqualTo(-1);
    }

    @Test
    @DisplayName("JDK readNBytes gets the full framed message, then the stream ends cleanly")
    void testReadNBytesOverEofStream() throws Exception {
        var in = adapter(5000).getInputStream();
        byte[] message = "dns-over-tcp-message".getBytes();
        // 2-byte length prefix, like DnsTcpFraming.
        var framed = new byte[2 + message.length];
        framed[0] = (byte) (message.length >> 8);
        framed[1] = (byte) message.length;
        System.arraycopy(message, 0, framed, 2, message.length);
        transport.onRead(channel, ByteBuffer.wrap(framed));
        transport.markEof();

        // The exact production shape: prefix read, then JDK readNBytes —
        // which performs a trailing zero-length probe read internally.
        int len = (in.read() << 8) | in.read();
        assertThat(len).isEqualTo(message.length);
        byte[] got = in.readNBytes(len);
        assertThat(got).isEqualTo(message);

        // Stream ended cleanly — EOF, not a timeout.
        assertThat(in.read()).isEqualTo(-1);
    }

    @Test
    @DisplayName("Zero-length read returns 0, never throws")
    void testZeroLengthReadReturnsZero() throws Exception {
        var in = adapter(200).getInputStream();
        var probe = new byte[0];

        // Before and after data/EOF — a probe read is a no-op either way.
        assertThat(in.read(probe, 0, 0)).isEqualTo(0);
        transport.onRead(channel, ByteBuffer.wrap("ab".getBytes()));
        transport.markEof();
        assertThat(in.read(probe, 0, 0)).isEqualTo(0);
    }

    @Test
    @DisplayName("A reader blocked on an empty stream is woken by markEof, not left to the timeout")
    void testBlockedReaderWokenByMarkEof() throws Exception {
        var in = adapter(5000).getInputStream();
        var reader = Executors.newSingleThreadExecutor();
        try {
            var result = new int[]{0};
            var done = new CountDownLatch(1);
            var started = new CountDownLatch(1);
            long startNanos = System.nanoTime();
            long[] elapsedMs = new long[1];
            reader.submit(() -> {
                started.countDown();
                try {
                    result[0] = in.read(new byte[1], 0, 1);
                } catch (IOException e) {
                    result[0] = Integer.MIN_VALUE; // unexpected exception
                }
                elapsedMs[0] = (System.nanoTime() - startNanos) / 1_000_000;
                done.countDown();
            });
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

            // Let the reader park in the wait, then latch EOF.
            Thread.sleep(100);
            long before = System.nanoTime();
            transport.markEof();
            long wakeDelayMs = (System.nanoTime() - before) / 1_000_000;

            assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(result[0]).isEqualTo(-1); // true EOF, not an exception
            // Woken by the EOF latch, not by the 5 s deadline.
            assertThat(wakeDelayMs).isLessThan(2000);
        } finally {
            reader.shutdownNow();
        }
    }

    /** In-memory stand-in for a manager-driven channel; writes go nowhere. */
    private static class StubChannel implements DataChannel {
        private volatile boolean open = true;

        @Override
        public int read(ByteBuffer dst) { return 0; }

        @Override
        public int write(ByteBuffer src) { return src.remaining(); }

        @Override
        public boolean isOpen() { return open; }

        @Override
        public void close() { open = false; }

        @Override
        public SelectionKey getSelectionKey() { return null; }
    }
}
