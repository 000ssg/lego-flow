package ssg.legoflow.http.transport;

import ssg.legoflow.service.channel.InMemoryByteTransport;

import java.nio.ByteBuffer;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingDeque;

/**
 * In-memory transport for testing the HTTP protocol without TCP sockets.
 *
 * <p>Provides two connected transports where data sent on one arrives on the other.
 *
 * @since 0.3.0
 */
public final class InMemoryHttpTransport extends InMemoryByteTransport implements HttpTransport {

    public InMemoryHttpTransport(BlockingQueue<ByteBuffer> inbound, BlockingQueue<ByteBuffer> outbound) {
        super(inbound, outbound);
    }

    /**
     * Creates a connected pair of in-memory transports.
     *
     * @return an array of two connected transports [client, server]
     */
    public static InMemoryHttpTransport[] createPair() {
        // Four distinct queues — one per direction (WIP.md D-5): sharing the
        // outbound with the peer's inbound makes the async delivery thread
        // poll and re-offer the same queue, and the close() drain spins on
        // it (CI 131707457502). Deques: partial-read tails re-queue at head.
        var aIn = new LinkedBlockingDeque<ByteBuffer>();
        var aOut = new LinkedBlockingDeque<ByteBuffer>();
        var bIn = new LinkedBlockingDeque<ByteBuffer>();
        var bOut = new LinkedBlockingDeque<ByteBuffer>();
        InMemoryHttpTransport a = new InMemoryHttpTransport(aIn, aOut);
        InMemoryHttpTransport b = new InMemoryHttpTransport(bIn, bOut);
        a.peerRef = b;
        b.peerRef = a;
        return new InMemoryHttpTransport[]{a, b};
    }
}
