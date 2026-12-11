package ssg.legoflow.service.channel;

import java.nio.ByteBuffer;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingDeque;

/**
 * Generic in-memory transport for testing any {@link ByteTransport}-based protocol.
 *
 * <p>Provides two connected transports where data sent on one arrives on the other.
 * This eliminates the need for protocol-specific InMemory implementations.
 *
 * <p>Usage:
 * <pre>
 * {@code
 * InMemoryTransport<?> pair = InMemoryTransport.createPair();
 * ByteTransport client = pair[0];
 * ByteTransport server = pair[1];
 * }
 * </pre>
 *
 * @since 0.3.0
 */
public final class InMemoryTransport extends InMemoryByteTransport {

    /**
     * Creates a new in-memory transport.
     *
     * @param inbound queue for incoming data
     * @param outbound queue for outgoing data
     */
    public InMemoryTransport(BlockingQueue<ByteBuffer> inbound, BlockingQueue<ByteBuffer> outbound) {
        super(inbound, outbound);
    }

    /**
     * Creates a connected pair of in-memory transports.
     *
     * @return an array of two connected transports [client, server]
     */
    public static InMemoryTransport[] createPair() {
        // Four distinct queues — one per direction (WIP.md D-5): sharing the
        // outbound with the peer's inbound makes the async delivery thread
        // poll and re-offer the same queue, and the close() drain spins on
        // it (CI 131707457502). Deques: partial-read tails re-queue at head.
        var aIn = new LinkedBlockingDeque<ByteBuffer>();
        var aOut = new LinkedBlockingDeque<ByteBuffer>();
        var bIn = new LinkedBlockingDeque<ByteBuffer>();
        var bOut = new LinkedBlockingDeque<ByteBuffer>();
        InMemoryTransport a = new InMemoryTransport(aIn, aOut);
        InMemoryTransport b = new InMemoryTransport(bIn, bOut);
        a.peerRef = b;
        b.peerRef = a;
        return new InMemoryTransport[]{a, b};
    }
}
