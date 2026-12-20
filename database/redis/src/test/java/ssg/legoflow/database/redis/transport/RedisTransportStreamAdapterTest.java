package ssg.legoflow.database.redis.transport;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Regression tests for the stream adapter's read semantics (enforce_dpdf
 * Phase 11): zero-length sentinel reads must return immediately, a silent
 * peer is not EOF (bounded by a SocketTimeoutException), a closed peer is
 * EOF, and a slow peer is waited for rather than torn down. The pre-fix
 * adapter mapped ANY non-positive timeout result to -1, so a merely
 * silent peer looked like a closed connection.
 */
class RedisTransportStreamAdapterTest {

    private static final long CAP_MS = 5_000;

    @Test
    void zeroLengthReadReturnsZeroImmediately() throws IOException {
        var pair = InMemoryRedisTransport.createPair();
        try {
            var adapter = new RedisTransportStreamAdapter(pair[0], CAP_MS);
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
    void readNBytesHeaderThenPayload() throws IOException {
        var pair = InMemoryRedisTransport.createPair();
        try {
            var adapter = new RedisTransportStreamAdapter(pair[0], CAP_MS);
            // Mirror a RESP3 bulk string reply: "$3\r\n" (4-byte header
            // declaring the length) followed by the 5 payload bytes
            // it declares ("abc\r\n") — split across two sends, as the
            // wire delivers them.
            pair[1].send(ByteBuffer.wrap(new byte[]{'$', '3', '\r', '\n'}));
            pair[1].send(ByteBuffer.wrap(new byte[]{'a', 'b', 'c', '\r', '\n'}));
            var header = adapter.getInputStream().readNBytes(4);
            assertThat(header).containsExactly((byte) '$', (byte) '3', (byte) '\r', (byte) '\n');
            var payload = adapter.getInputStream().readNBytes(5);
            assertThat(payload).containsExactly((byte) 'a', (byte) 'b', (byte) 'c', (byte) '\r', (byte) '\n');
        } finally {
            pair[0].close();
            pair[1].close();
        }
    }

    @Test
    void delayedDataIsWaitedForNotTreatedAsEof() throws Exception {
        var pair = InMemoryRedisTransport.createPair();
        try {
            var adapter = new RedisTransportStreamAdapter(pair[0], CAP_MS);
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
        var pair = InMemoryRedisTransport.createPair();
        try {
            var adapter = new RedisTransportStreamAdapter(pair[0], 300);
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
        var pair = InMemoryRedisTransport.createPair();
        try {
            var adapter = new RedisTransportStreamAdapter(pair[0], CAP_MS);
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
