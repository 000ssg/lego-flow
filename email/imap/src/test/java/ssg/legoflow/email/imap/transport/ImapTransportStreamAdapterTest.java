package ssg.legoflow.email.imap.transport;

import org.junit.jupiter.api.Test;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Regression tests for the stream adapter's read semantics (enforce_dpdf
 * Phase 13): zero-length sentinel reads must return immediately, a silent
 * peer is not EOF (bounded by a SocketTimeoutException), a closed peer is
 * EOF, a slow peer is waited for rather than torn down, a multi-line
 * IMAP response split across the wire as delivered parses line by line,
 * and the read-wait cap is re-armable at runtime (the IDLE accommodation,
 * RFC 2177: {@code 0} = unbounded, restore = bounded again). The
 * pre-phase adapter mapped ANY non-positive timeout result to -1, so a
 * merely silent peer looked like a closed connection.
 */
class ImapTransportStreamAdapterTest {

    private static final long CAP_MS = 5_000;

    @Test
    void zeroLengthReadReturnsZeroImmediately() throws IOException {
        var pair = InMemoryImapTransport.createPair();
        try {
            var adapter = new ImapTransportStreamAdapter(pair[0], CAP_MS);
            long start = System.nanoTime();
            // InputStream contract: len == 0 reads no bytes. readNBytes also
            // uses a zero-length read as its loop-termination sentinel.
            assertThat(adapter.getInputStream().read(new byte[16], 0, 0)).isZero();
            // Wall-clock sanity ceiling, not a latency contract: the
            // trivial constant-return read is load-sensitive under a full
            // -T 1C parallel local run (the smtp/mysql copies measured
            // 149/119 ms on 2026-12-16) — JVM load, not adapter behavior.
            // 1 s stays 5x below the 5 s transport attempt a genuine
            // blocking regression would exhibit (no peer data).
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start))
                    .describedAs("zero-length read must not block")
                    .isLessThan(1_000);
        } finally {
            pair[0].close();
            pair[1].close();
        }
    }

    @Test
    void multiLineResponseParsesLineByLine() throws IOException {
        var pair = InMemoryImapTransport.createPair();
        try {
            var adapter = new ImapTransportStreamAdapter(pair[0], CAP_MS);
            var reader = new BufferedReader(new InputStreamReader(
                    adapter.getInputStream(), StandardCharsets.UTF_8));
            // Mirror a SELECT response: untagged data lines + the tagged
            // completion split across sends, as the wire delivers them
            // (a partial line must not surface until its CRLF arrives).
            pair[1].send(ByteBuffer.wrap("* 1 EXISTS\r\n".getBytes(StandardCharsets.UTF_8)));
            pair[1].send(ByteBuffer.wrap("* OK [UIDVALIDITY 1] UIDs valid\r\n".getBytes(StandardCharsets.UTF_8)));
            pair[1].send(ByteBuffer.wrap("A00".getBytes(StandardCharsets.UTF_8)));
            pair[1].send(ByteBuffer.wrap("1 OK SELECT completed\r\n".getBytes(StandardCharsets.UTF_8)));
            assertThat(reader.readLine()).isEqualTo("* 1 EXISTS");
            assertThat(reader.readLine()).isEqualTo("* OK [UIDVALIDITY 1] UIDs valid");
            assertThat(reader.readLine()).isEqualTo("A001 OK SELECT completed");
        } finally {
            pair[0].close();
            pair[1].close();
        }
    }

    @Test
    void delayedDataIsWaitedForNotTreatedAsEof() throws Exception {
        var pair = InMemoryImapTransport.createPair();
        try {
            var adapter = new ImapTransportStreamAdapter(pair[0], CAP_MS);
            var sender = new Thread(() -> {
                try {
                    Thread.sleep(100);
                } catch (InterruptedException ignored) {
                    return;
                }
                pair[1].send(ByteBuffer.wrap(new byte[]{0x42}));
            });
            sender.start();
            int b = adapter.getInputStream().read();
            sender.join();
            assertThat(b).isEqualTo(0x42);
        } finally {
            pair[0].close();
            pair[1].close();
        }
    }

    @Test
    void silentPeerFailsBoundedWithTimeout() {
        var pair = InMemoryImapTransport.createPair();
        try {
            var adapter = new ImapTransportStreamAdapter(pair[0], 300);
            // A peer that stays silent must surface as a bounded
            // SocketTimeoutException, not EOF and not an eternal hang.
            assertThatThrownBy(() -> adapter.getInputStream().read(new byte[4], 0, 4))
                    .isInstanceOf(SocketTimeoutException.class);
        } finally {
            pair[0].close();
            pair[1].close();
        }
    }

    @Test
    void closedPeerIsEof() throws IOException {
        var pair = InMemoryImapTransport.createPair();
        try {
            var adapter = new ImapTransportStreamAdapter(pair[0], CAP_MS);
            pair[1].close();
            long start = System.nanoTime();
            assertThat(adapter.getInputStream().read(new byte[4], 0, 4)).isEqualTo(-1);
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start))
                    .describedAs("EOF must be immediate, not a timeout")
                    .isLessThan(1_000);
        } finally {
            pair[0].close();
            pair[1].close();
        }
    }

    @Test
    void readWaitCapIsRearmableForIdle() throws Exception {
        var pair = InMemoryImapTransport.createPair();
        try {
            var adapter = new ImapTransportStreamAdapter(pair[0], 300);
            // IDLE accommodation: raise the cap to unbounded — a silent
            // peer must NOT trip the (now removed) 300 ms bound, and the
            // read must still complete when data finally arrives.
            adapter.setReadWaitMs(0);
            assertThat(adapter.readWaitMs()).isZero();

            var received = new int[]{-1};
            var reader = new Thread(() -> {
                try {
                    received[0] = adapter.getInputStream().read();
                } catch (Exception ignored) {
                }
            });
            reader.start();
            // Longer than the pre-toggle cap: with the 300 ms bound the
            // read would have thrown SocketTimeoutException by now.
            Thread.sleep(800);
            pair[1].send(ByteBuffer.wrap(new byte[]{0x43}));
            reader.join(5_000);
            assertThat(received[0]).isEqualTo(0x43);

            // Restore the bound: a silent peer fails again, bounded.
            adapter.setReadWaitMs(300);
            assertThatThrownBy(() -> adapter.getInputStream().read(new byte[4], 0, 4))
                    .isInstanceOf(SocketTimeoutException.class);
        } finally {
            pair[0].close();
            pair[1].close();
        }
    }
}
