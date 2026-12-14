package ssg.legoflow.database.postgresql.transport;

import ssg.legoflow.service.channel.InMemoryByteTransport;

import java.nio.ByteBuffer;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * In-memory transport for testing the PostgreSQL protocol without TCP sockets.
 *
 * @since 0.3.0
 */
public final class InMemoryPgTransport extends InMemoryByteTransport implements PgTransport {

    public InMemoryPgTransport(BlockingQueue<ByteBuffer> inbound, BlockingQueue<ByteBuffer> outbound) {
        super(inbound, outbound);
    }

    /**
     * Creates a connected pair of in-memory transports.
     *
     * <p>Four distinct queues — one per direction. Sharing a queue between
     * a transport's outbound and the peer's inbound (the old two-queue
     * wiring) makes the async delivery thread poll and re-offer the same
     * queue it is delivering to, rotating it under a concurrent reader and
     * reordering chunks (enforce_dpdf D-5, the mysql Phase 9 fix; the
     * generic base's {@code createPair} carries the same fix).
     *
     * @return an array of two connected transports
     */
    public static InMemoryPgTransport[] createPair() {
        var aIn = new LinkedBlockingQueue<ByteBuffer>();
        var aOut = new LinkedBlockingQueue<ByteBuffer>();
        var bIn = new LinkedBlockingQueue<ByteBuffer>();
        var bOut = new LinkedBlockingQueue<ByteBuffer>();
        var a = new InMemoryPgTransport(aIn, aOut);
        var b = new InMemoryPgTransport(bIn, bOut);
        a.peerRef = b;
        b.peerRef = a;
        return new InMemoryPgTransport[]{a, b};
    }
}
