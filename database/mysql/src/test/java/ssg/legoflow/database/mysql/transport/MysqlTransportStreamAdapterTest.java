package ssg.legoflow.database.mysql.transport;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Regression tests for the stream adapter's read semantics:
 * zero-length sentinel reads must return immediately, a silent peer is not
 * EOF (bounded by a SocketTimeoutException), a closed peer is EOF, and a
 * slow peer is waited for rather than torn down.
 */
class MysqlTransportStreamAdapterTest {

    private static final long CAP_MS = 5_000;

    @Test
    void zeroLengthReadReturnsZeroImmediately() throws IOException {
        var pair = InMemoryMysqlTransport.createPair();
        try {
            var adapter = new MysqlTransportStreamAdapter(pair[0], CAP_MS);
            long start = System.nanoTime();
            // InputStream contract: len == 0 reads no bytes. readNBytes also
            // uses a zero-length read as its loop-termination sentinel.
            assertThat(adapter.getInputStream().read(new byte[16], 0, 0)).isZero();
            // Wall-clock sanity ceiling, not a latency contract: under a
            // full -T 1C parallel local run the trivial constant-return read
            // measured 119 ms here (2026-12-16) — JVM load, not adapter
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
    void readNBytesHeaderThenPayload() throws IOException {
        var pair = InMemoryMysqlTransport.createPair();
        try {
            var adapter = new MysqlTransportStreamAdapter(pair[0], CAP_MS);
            // Mirror MysqlPacket.readFrom: 4-byte header (3-byte length LE +
            // sequence id) followed by the payload it declares.
            pair[1].send(ByteBuffer.wrap(new byte[]{0x03, 0x00, 0x00, 0x01}));
            pair[1].send(ByteBuffer.wrap(new byte[]{0x07, 0x00, 0x00}));
            var header = adapter.getInputStream().readNBytes(4);
            assertThat(header).containsExactly(0x03, 0x00, 0x00, 0x01);
            var payload = adapter.getInputStream().readNBytes(header[0]);
            assertThat(payload).containsExactly(0x07, 0x00, 0x00);
        } finally {
            pair[0].close();
            pair[1].close();
        }
    }

    @Test
    void delayedDataIsWaitedForNotTreatedAsEof() throws Exception {
        var pair = InMemoryMysqlTransport.createPair();
        try {
            var adapter = new MysqlTransportStreamAdapter(pair[0], CAP_MS);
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
        var pair = InMemoryMysqlTransport.createPair();
        try {
            var adapter = new MysqlTransportStreamAdapter(pair[0], 300);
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
        var pair = InMemoryMysqlTransport.createPair();
        try {
            var adapter = new MysqlTransportStreamAdapter(pair[0], CAP_MS);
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
