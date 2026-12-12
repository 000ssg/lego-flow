package ssg.legoflow.service.channel;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;

/**
 * Regression tests for the short-read semantics of
 * {@link PipelineByteTransport#receiveWithTimeout}: the call must return
 * as soon as data is available, NOT wait until the requested buffer fills
 * (socket {@code read()} + {@code SO_TIMEOUT} semantics).
 *
 * <p>The production bug this pins (enforce_dpdf Phase 4, FTP service branch):
 * the fill-to-full loop held a complete 35-byte reply line (331 + CRLF) in
 * the ring and parked the reader for the full 30 s soTimeout, because
 * 35 &lt; the 8192 bytes the line reader requested. Every FTP command reply
 * cost a full timeout; login could never complete. One-shot protocols that
 * close the connection after the response (DNS-over-TCP) masked the defect
 * — the EOF shortcut returned early. Persistent request/response protocols
 * (FTP, SMTP, IMAP, …) over the service branch must get short reads.
 */
class PipelineByteTransportShortReadTest {

    private final StubChannel channel = new StubChannel();
    private final PipelineByteTransport transport = new PipelineByteTransport(channel);

    /** The exact FTP 331 reply the production trace showed: 35 bytes, line-complete. */
    private static final byte[] FTP_REPLY_331 =
            "331 User name okay, need password\r\n".getBytes(StandardCharsets.UTF_8);
    private static final byte[] FTP_REPLY_230 =
            "230 Login successful\r\n".getBytes(StandardCharsets.UTF_8);

    @AfterEach
    void tearDown() {
        transport.close();
    }

    private ByteTransportStreamAdapter adapter(long timeoutMs) {
        return new ByteTransportStreamAdapter(transport, timeoutMs);
    }

    @Test
    @DisplayName("A delivered line returns immediately — the buffer does not wait to fill")
    void testShortReadReturnsPromptlyWithoutFilling() {
        // The line reader (BufferedReader) asks for 8192; only 35 bytes arrive
        // and the connection stays open (no EOF). Pre-fix: parked 30 s.
        transport.onRead(channel, ByteBuffer.wrap(FTP_REPLY_331));

        var buf = ByteBuffer.allocate(8192);
        long start = System.nanoTime();
        int n = transport.receiveWithTimeout(buf, 30, TimeUnit.SECONDS);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        assertThat(n).isEqualTo(FTP_REPLY_331.length);
        assertThat(new String(buf.array(), 0, n, StandardCharsets.UTF_8))
                .isEqualTo("331 User name okay, need password\r\n");
        // Returned with the data in hand — nowhere near the 30 s deadline.
        assertThat(elapsedMs).isLessThan(2000);
    }

    @Test
    @DisplayName("A bulk read with plenty of data still returns a full buffer in one call")
    void testBulkReadStillFillsBuffer() {
        byte[] bulk = new byte[16384];
        java.util.Arrays.fill(bulk, (byte) 42);
        transport.onRead(channel, ByteBuffer.wrap(bulk));

        var buf = ByteBuffer.allocate(8192);
        int n = transport.receiveWithTimeout(buf, 5, TimeUnit.SECONDS);

        assertThat(n).isEqualTo(8192);
        assertThat(transport.peek()).isEqualTo(8192); // remainder stays in the ring
    }

    @Test
    @DisplayName("After a short read, the next read blocks until the next data arrives")
    void testSecondReadBlocksUntilNextDataArrives() throws Exception {
        var reader = Executors.newSingleThreadExecutor();
        try {
            var first = new CountDownLatch(1);
            var second = new CountDownLatch(1);
            var firstResult = new int[1];
            var secondResult = new int[1];
            long[] secondElapsedMs = new long[1];
            reader.submit(() -> {
                var b1 = ByteBuffer.allocate(8192);
                firstResult[0] = transport.receiveWithTimeout(b1, 10, TimeUnit.SECONDS);
                first.countDown();
                var b2 = ByteBuffer.allocate(8192);
                long t0 = System.nanoTime();
                secondResult[0] = transport.receiveWithTimeout(b2, 10, TimeUnit.SECONDS);
                secondElapsedMs[0] = (System.nanoTime() - t0) / 1_000_000;
                second.countDown();
            });
            // Seed the first line, let the reader take it and park on the second.
            transport.onRead(channel, ByteBuffer.wrap(FTP_REPLY_331));
            assertThat(first.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(firstResult[0]).isEqualTo(FTP_REPLY_331.length);

            Thread.sleep(100); // let the reader park in the wait
            transport.onRead(channel, ByteBuffer.wrap(FTP_REPLY_230));

            assertThat(second.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(secondResult[0]).isEqualTo(FTP_REPLY_230.length);
            // Woken by the delivered bytes, not the 10 s deadline.
            assertThat(secondElapsedMs[0]).isLessThan(2000);
        } finally {
            reader.shutdownNow();
        }
    }

    @Test
    @DisplayName("Full login exchange: readLine over a persistent connection returns each reply promptly")
    void testReadLineOverPersistentConnection() throws Exception {
        var in = adapter(30_000).getInputStream();
        var reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));

        // Server sends the 331 reply; the connection stays open for PASS.
        transport.onRead(channel, ByteBuffer.wrap(FTP_REPLY_331));
        long start = System.nanoTime();
        String line = reader.readLine();
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        assertThat(line).isEqualTo("331 User name okay, need password");
        assertThat(elapsedMs).isLessThan(2000);

        // Client "sends" PASS; server replies 230. Second readLine must
        // block on the (now empty) ring until the reply arrives — the feeder
        // races the park, either order is fine (data-in-ring or wake).
        var feeder = Executors.newSingleThreadExecutor();
        try {
            feeder.submit(() -> transport.onRead(channel, ByteBuffer.wrap(FTP_REPLY_230)));
            String login = reader.readLine();
            assertThat(login).isEqualTo("230 Login successful");
        } finally {
            feeder.shutdownNow();
        }
    }

    @Test
    @DisplayName("A read with no data still times out — -1 with the transport open (and SOTE through the adapter)")
    void testEmptyReadTimeoutUnchanged() throws Exception {
        var buf = ByteBuffer.allocate(8192);
        long start = System.nanoTime();
        int n = transport.receiveWithTimeout(buf, 300, TimeUnit.MILLISECONDS);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        // Nothing arrived: timeout, transport still open (not EOF).
        assertThat(n).isEqualTo(-1);
        assertThat(transport.isOpen()).isTrue();
        assertThat(elapsedMs).isGreaterThanOrEqualTo(250);

        // Through the stream adapter the same situation is a SocketTimeoutException.
        var in = adapter(300).getInputStream();
        assertThatThrownBy(() -> in.read(new byte[8], 0, 8))
                .isInstanceOf(SocketTimeoutException.class);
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
