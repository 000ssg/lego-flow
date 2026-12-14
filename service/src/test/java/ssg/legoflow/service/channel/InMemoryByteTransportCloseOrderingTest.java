package ssg.legoflow.service.channel;

import org.junit.jupiter.api.Test;
import java.nio.ByteBuffer;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;

/**
 * Pins the close() ordering contract: the peer must observe every queued byte
 * IN ORDER before the EOF marker, regardless of how far the async delivery
 * thread had progressed when close() ran. The old close() offered the poison
 * pill to the peer immediately and abandoned the remaining outbound chunks —
 * a peer could read EOF before (or instead of) the tail of the stream, which
 * turned a mid-session close into a premature, non-recoverable EOF for
 * line-based readers (the imap session LOGOUT OOM, D-41).
 */
class InMemoryByteTransportCloseOrderingTest {

    /**
     * Reads until EOF (-1) or the overall deadline; returns the bytes received.
     * The 128-byte read buffer is deliberately SMALLER than the 256-byte DEFAULT
     * chunk so the partial-read tail re-queue is exercised on every read.
     */
    private static byte[] drainToEof(InMemoryByteTransport t, long timeoutMs) throws InterruptedException {
        var out = new java.io.ByteArrayOutputStream();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        var buf = new byte[128];
        while (System.nanoTime() < deadline) {
            int n = t.receiveWithTimeout(ByteBuffer.wrap(buf), 500, TimeUnit.MILLISECONDS);
            if (n < 0) break;
            out.write(buf, 0, n);
        }
        assertThat(t.isOpen()).as("transport closed by the EOF marker").isFalse();
        return out.toByteArray();
    }

    @Test
    void closeDeliversAllQueuedDataBeforeEof() throws Exception {
        var pair = InMemoryByteTransport.createPair();
        // DEFAULT: 256-byte chunks, async delivery thread
        var data = new byte[1024];
        for (int i = 0; i < data.length; i++) data[i] = (byte) i;
        pair[0].send(ByteBuffer.wrap(data));
        // Close immediately — the delivery thread has (or has not) moved the
        // chunks; the peer must still see all 1024 bytes in order, then EOF.
        pair[0].close();

        byte[] received = drainToEof(pair[1], 5000);
        assertThat(received).as("all queued bytes, in order, before EOF").isEqualTo(data);
    }

    @Test
    void closeDeliversSingleChunkSentJustBefore() throws Exception {
        var pair = InMemoryByteTransport.createPair();
        byte[] data = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10};
        pair[0].send(ByteBuffer.wrap(data));
        pair[0].close();

        assertThat(drainToEof(pair[1], 5000)).isEqualTo(data);
    }

    @Test
    void emptySendEnqueuesNothing() throws Exception {
        var pair = InMemoryByteTransport.createPair();
        // An empty buffer on the wire is indistinguishable from the close
        // poison marker — send() must enqueue nothing for a zero-length send.
        pair[0].send(ByteBuffer.allocate(0));
        assertThat(pair[0].getOutboundQueueSize()).as("no chunk for an empty send").isZero();

        pair[0].send(ByteBuffer.wrap(new byte[]{7}));
        pair[0].close();
        assertThat(drainToEof(pair[1], 5000)).isEqualTo(new byte[]{7});
    }

    @Test
    void closeWithNoDataDeliversEofOnly() throws Exception {
        var pair = InMemoryByteTransport.createPair();
        pair[0].close();
        assertThat(drainToEof(pair[1], 5000)).isEmpty();
    }

    @Test
    void closeIsIdempotent() throws Exception {
        var pair = InMemoryByteTransport.createPair();
        pair[0].send(ByteBuffer.wrap(new byte[]{1, 2}));
        pair[0].close();
        pair[0].close();
        assertThat(drainToEof(pair[1], 5000)).isEqualTo(new byte[]{1, 2});
    }

    @Test
    void sendAfterCloseIsIgnored() throws Exception {
        var pair = InMemoryByteTransport.createPair();
        pair[0].send(ByteBuffer.wrap(new byte[]{1}));
        pair[0].close();
        pair[0].send(ByteBuffer.wrap(new byte[]{2, 3})); // must not reach the peer
        assertThat(drainToEof(pair[1], 5000)).isEqualTo(new byte[]{1});
    }

    @Test
    void noneSemanticsCloseDeliversDataBeforeEof() throws Exception {
        var pair = InMemoryByteTransport.createPair();
        pair[0].withTcpSemantics(InMemoryByteTransport.TcpSemantics.NONE);
        pair[1].withTcpSemantics(InMemoryByteTransport.TcpSemantics.NONE);
        byte[] data = {9, 8, 7};
        pair[0].send(ByteBuffer.wrap(data));
        pair[0].close();
        assertThat(drainToEof(pair[1], 5000)).isEqualTo(data);
    }
}
