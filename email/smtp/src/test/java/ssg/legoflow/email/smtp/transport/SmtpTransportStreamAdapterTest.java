package ssg.legoflow.email.smtp.transport;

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
 * Phase 12): zero-length sentinel reads must return immediately, a silent
 * peer is not EOF (bounded by a SocketTimeoutException), a closed peer is
 * EOF, a slow peer is waited for rather than torn down, and a multi-line
 * SMTP reply split across the wire as delivered parses line by line. The
 * pre-fix adapter mapped ANY non-positive timeout result to -1, so a
 * merely silent peer looked like a closed connection.
 */
class SmtpTransportStreamAdapterTest {

    private static final long CAP_MS = 5_000;

    @Test
    void zeroLengthReadReturnsZeroImmediately() throws IOException {
        var pair = InMemorySmtpTransport.createPair();
        try {
            var adapter = new SmtpTransportStreamAdapter(pair[0], CAP_MS);
            long start = System.nanoTime();
            // InputStream contract: len == 0 reads no bytes. readNBytes also
            // uses a zero-length read as its loop-termination sentinel.
            assertThat(adapter.getInputStream().read(new byte[16], 0, 0)).isZero();
            // Wall-clock sanity ceiling, not a latency contract: under a
            // full -T 1C parallel local run the trivial constant-return read
            // measured 149 ms here (2026-12-16) — JVM load, not adapter
            // behavior. 1 s stays 5x below the 5 s transport attempt a
            // genuine blocking regression would exhibit (no peer data).
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start))
                    .describedAs("zero-length read must not block")
                    .isLessThan(1_000);
        } finally {
            pair[0].close();
            pair[1].close();
        }
    }

    @Test
    void multiLineReplyParsesLineByLine() throws IOException {
        var pair = InMemorySmtpTransport.createPair();
        try {
            var adapter = new SmtpTransportStreamAdapter(pair[0], CAP_MS);
            var reader = new BufferedReader(new InputStreamReader(
                    adapter.getInputStream(), StandardCharsets.UTF_8));
            // Mirror a multi-line EHLO reply: the dash-continuation lines
            // split across sends, as the wire delivers them (D-18: a
            // partial line must not surface until its CRLF arrives).
            pair[1].send(ByteBuffer.wrap("250-Hello".getBytes(StandardCharsets.UTF_8)));
            pair[1].send(ByteBuffer.wrap("\r\n".getBytes(StandardCharsets.UTF_8)));
            pair[1].send(ByteBuffer.wrap("250-SIZE 10000000\r\n".getBytes(StandardCharsets.UTF_8)));
            pair[1].send(ByteBuffer.wrap("250 CHUNKING\r\n".getBytes(StandardCharsets.UTF_8)));
            assertThat(reader.readLine()).isEqualTo("250-Hello");
            assertThat(reader.readLine()).isEqualTo("250-SIZE 10000000");
            assertThat(reader.readLine()).isEqualTo("250 CHUNKING");
        } finally {
            pair[0].close();
            pair[1].close();
        }
    }

    @Test
    void delayedDataIsWaitedForNotTreatedAsEof() throws Exception {
        var pair = InMemorySmtpTransport.createPair();
        try {
            var adapter = new SmtpTransportStreamAdapter(pair[0], CAP_MS);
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
        var pair = InMemorySmtpTransport.createPair();
        try {
            var adapter = new SmtpTransportStreamAdapter(pair[0], 300);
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
        var pair = InMemorySmtpTransport.createPair();
        try {
            var adapter = new SmtpTransportStreamAdapter(pair[0], CAP_MS);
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
}
