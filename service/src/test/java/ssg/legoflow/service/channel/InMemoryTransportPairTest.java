package ssg.legoflow.service.channel;

import org.junit.jupiter.api.Test;
import java.nio.ByteBuffer;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;

/**
 * Contract tests for the generic service in-memory pair
 * ({@link InMemoryTransport#createPair()}) — the factory used by tests of
 * any ByteTransport-based protocol.
 *
 * <p>The pair is a <b>full-close</b> stream, like {@code Socket.close()}:
 * once a side observes the peer's EOF marker its own transport is closed
 * (its sends are dropped), so two-direction exchanges must send before
 * either close. These tests use {@link InMemoryByteTransport.TcpSemantics#NONE}
 * (synchronous delivery, no background thread) so the queue order is fully
 * deterministic; the async data-then-EOF ordering (D-41) is pinned separately
 * in {@code closeDeliversQueuedDataThenEof} and in
 * {@code InMemoryByteTransportCloseOrderingTest}.
 */
class InMemoryTransportPairTest {

    @Test
    void roundTripBothDirections() throws Exception {
        var pair = InMemoryTransport.createPair();
        pair[0].withTcpSemantics(InMemoryByteTransport.TcpSemantics.NONE);
        pair[1].withTcpSemantics(InMemoryByteTransport.TcpSemantics.NONE);

        byte[] toB = {1, 2, 3};
        byte[] toA = {4, 5};
        pair[0].send(ByteBuffer.wrap(toB));
        pair[1].send(ByteBuffer.wrap(toA));
        pair[0].close();
        pair[1].close();
        assertThat(drain(pair[1])).isEqualTo(toB);
        assertThat(drain(pair[0])).isEqualTo(toA);
    }

    @Test
    void closeDeliversQueuedDataThenEof() throws Exception {
        // Async delivery (DEFAULT): close() must stop the delivery thread,
        // drain the remaining outbound into the peer's inbound, and only
        // then offer the EOF marker (WIP.md D-41).
        var pair = InMemoryTransport.createPair();
        pair[0].send(ByteBuffer.wrap(new byte[]{7, 8, 9}));
        pair[0].close();
        assertThat(drain(pair[1])).isEqualTo(new byte[]{7, 8, 9});
    }

    @Test
    void directionsAreIndependent() throws Exception {
        var pair = InMemoryTransport.createPair();
        pair[0].withTcpSemantics(InMemoryByteTransport.TcpSemantics.NONE);
        pair[1].withTcpSemantics(InMemoryByteTransport.TcpSemantics.NONE);
        // A long send in one direction does not perturb the other one.
        byte[] big = new byte[4096];
        for (int i = 0; i < big.length; i++) big[i] = (byte) i;
        pair[0].send(ByteBuffer.wrap(big));
        pair[1].send(ByteBuffer.wrap(new byte[]{1}));
        pair[0].close();
        pair[1].close();
        assertThat(drain(pair[0])).isEqualTo(new byte[]{1});
        assertThat(drain(pair[1])).isEqualTo(big);
    }

    private static byte[] drain(InMemoryByteTransport t) throws InterruptedException {
        var out = new java.io.ByteArrayOutputStream();
        var buf = new byte[256];
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            int n = t.receiveWithTimeout(ByteBuffer.wrap(buf), 500, TimeUnit.MILLISECONDS);
            if (n < 0) break;
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }
}
