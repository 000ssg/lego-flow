package ssg.legoflow.messaging.stomp.transport;

import ssg.legoflow.service.channel.InMemoryByteTransport;
import ssg.legoflow.service.channel.ByteTransport;

/**
 * In-memory transport for testing the STOMP protocol without TCP sockets.
 */
public final class InMemoryTransport extends InMemoryByteTransport implements ByteTransport {

    public InMemoryTransport(java.util.concurrent.BlockingQueue<java.nio.ByteBuffer> inbound,
                             java.util.concurrent.BlockingQueue<java.nio.ByteBuffer> outbound) {
        super(inbound, outbound);
    }

    /**
     * Creates a connected pair of in-memory transports.
     * Data sent on {@code pair[0]} arrives on {@code pair[1]} and vice versa.
     */
    public static InMemoryTransport[] createPair() {
        // Four distinct queues — one per direction (WIP.md D-5): sharing the
        // outbound with the peer's inbound makes the async delivery thread
        // poll and re-offer the same queue, and the close() drain spins on
        // it (CI 131707457502). Deques: partial-read tails re-queue at head.
        var aIn = new java.util.concurrent.LinkedBlockingDeque<java.nio.ByteBuffer>();
        var aOut = new java.util.concurrent.LinkedBlockingDeque<java.nio.ByteBuffer>();
        var bIn = new java.util.concurrent.LinkedBlockingDeque<java.nio.ByteBuffer>();
        var bOut = new java.util.concurrent.LinkedBlockingDeque<java.nio.ByteBuffer>();
        var a = new InMemoryTransport(aIn, aOut);
        var b = new InMemoryTransport(bIn, bOut);
        a.peerRef = b;
        b.peerRef = a;
        return new InMemoryTransport[]{a, b};
    }
}
