package ssg.legoflow.service.channel;

import org.junit.jupiter.api.Test;
import java.nio.ByteBuffer;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;

/**
 * Pins the close() guard for the legacy two-queue wiring (outbound ==
 * peer.inbound, the D-5 violation). On that wiring the close() drain loop
 * polls and re-offers the SAME queue forever: CI 131707457502 hung two jobs
 * (the mqtt demo and mqtt bridge tests) with both close() callers spinning
 * in the drain, plus the async delivery threads ping-ponging the shared
 * queues. The guard skips the drain (the queued bytes are already in the
 * peer's inbound, ahead of the pill that follows) so close() terminates.
 * All createPair() factories now use four distinct queues (D-5); this test
 * keeps the guard honest against any manual two-queue wiring.
 */
class InMemoryByteTransportSharedQueueGuardTest {

    /** The legacy two-queue wiring: a.outbound == q2 == b.inbound. */
    private static InMemoryByteTransport[] sharedPair() {
        var q1 = new LinkedBlockingDeque<ByteBuffer>();
        var q2 = new LinkedBlockingDeque<ByteBuffer>();
        var a = new InMemoryByteTransport(q1, q2);
        var b = new InMemoryByteTransport(q2, q1);
        a.peerRef = b;
        b.peerRef = a;
        return new InMemoryByteTransport[]{a, b};
    }

    @Test
    void closeTerminatesWithQueuedDataOnSharedWiring() throws Exception {
        var pair = sharedPair();
        pair[0].withTcpSemantics(InMemoryByteTransport.TcpSemantics.NONE);
        byte[] data = {1, 2, 3, 4};
        pair[0].send(ByteBuffer.wrap(data)); // lands in the shared queue

        // Without the guard this spins forever: the drain polls the shared
        // queue and re-offers it to itself.
        var closer = Thread.ofVirtual().start(() -> pair[0].close());
        closer.join(TimeUnit.SECONDS.toMillis(10));
        assertThat(closer.isAlive()).as("close() must terminate on the shared wiring").isFalse();

        // The queued data is already ahead of the pill in the shared queue:
        // the peer reads it in order, then the EOF marker.
        var buf = new byte[16];
        var out = new java.io.ByteArrayOutputStream();
        int n;
        while ((n = pair[1].receiveWithTimeout(ByteBuffer.wrap(buf), 2000, TimeUnit.MILLISECONDS)) > 0) {
            out.write(buf, 0, n);
        }
        assertThat(out.toByteArray()).as("queued data in order, then EOF").isEqualTo(data);
        assertThat(pair[1].isOpen()).as("EOF marker observed").isFalse();
    }

    @Test
    void closeTerminatesOnSharedWiringWithoutData() throws Exception {
        var pair = sharedPair();
        var closer = Thread.ofVirtual().start(() -> pair[0].close());
        closer.join(TimeUnit.SECONDS.toMillis(10));
        assertThat(closer.isAlive()).as("close() must terminate on the shared wiring").isFalse();

        int n = pair[1].receiveWithTimeout(ByteBuffer.wrap(new byte[16]), 2000, TimeUnit.MILLISECONDS);
        assertThat(n).as("EOF, no data").isEqualTo(-1);
        assertThat(pair[1].isOpen()).isFalse();
    }
}
