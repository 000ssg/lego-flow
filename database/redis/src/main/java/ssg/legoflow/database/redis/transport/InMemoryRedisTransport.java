package ssg.legoflow.database.redis.transport;

import ssg.legoflow.service.channel.InMemoryByteTransport;
import java.nio.ByteBuffer;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * In-memory transport for testing the Redis protocol without TCP sockets
 * (enforce_dpdf Phase 11: the typed pair the stream-adapter tests need —
 * the same shape as the pg/mysql modules' in-memory transports).
 *
 * @since 0.3.0
 */
public final class InMemoryRedisTransport extends InMemoryByteTransport implements RedisTransport {

    public InMemoryRedisTransport(BlockingQueue<ByteBuffer> inbound, BlockingQueue<ByteBuffer> outbound) {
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
    public static InMemoryRedisTransport[] createPair() {
        var aIn = new LinkedBlockingQueue<ByteBuffer>();
        var aOut = new LinkedBlockingQueue<ByteBuffer>();
        var bIn = new LinkedBlockingQueue<ByteBuffer>();
        var bOut = new LinkedBlockingQueue<ByteBuffer>();
        var a = new InMemoryRedisTransport(aIn, aOut);
        var b = new InMemoryRedisTransport(bIn, bOut);
        a.peerRef = b;
        b.peerRef = a;
        return new InMemoryRedisTransport[]{a, b};
    }
}
