package ssg.legoflow.database.mysql.transport;

import ssg.legoflow.service.channel.InMemoryByteTransport;

import java.nio.ByteBuffer;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * In-memory transport for testing the MySQL protocol without TCP sockets.
 *
 * <p>Provides two connected transports where data sent on one arrives on the other.
 *
 * @since 0.3.0
 */
public final class InMemoryMysqlTransport extends InMemoryByteTransport implements MysqlTransport {

    public InMemoryMysqlTransport(BlockingQueue<ByteBuffer> inbound, BlockingQueue<ByteBuffer> outbound) {
        super(inbound, outbound);
    }

    /**
     * Creates a connected pair of in-memory transports.
     *
     * <p>Four distinct queues — one per direction. Sharing a queue between
     * a transport's outbound and the peer's inbound (the old two-queue
     * wiring) makes the async delivery thread poll and re-offer the same
     * queue it is delivering to, rotating it under a concurrent reader and
     * reordering chunks (enforce_dpdf D-5; the generic base's
     * {@code createPair} carries the same fix).
     *
     * @return an array of two connected transports [client, server]
     */
    public static InMemoryMysqlTransport[] createPair() {
        BlockingQueue<ByteBuffer> aIn = new LinkedBlockingQueue<>();
        BlockingQueue<ByteBuffer> aOut = new LinkedBlockingQueue<>();
        BlockingQueue<ByteBuffer> bIn = new LinkedBlockingQueue<>();
        BlockingQueue<ByteBuffer> bOut = new LinkedBlockingQueue<>();
        InMemoryMysqlTransport a = new InMemoryMysqlTransport(aIn, aOut);
        InMemoryMysqlTransport b = new InMemoryMysqlTransport(bIn, bOut);
        a.peerRef = b;
        b.peerRef = a;
        return new InMemoryMysqlTransport[]{a, b};
    }
}
