package ssg.legoflow.http3.transport;

import ssg.legoflow.service.channel.InMemoryByteTransport;

import java.nio.ByteBuffer;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingDeque;

/**
 * In-memory transport for testing the HTTP/3 protocol without QUIC/UDP.
 *
 * <p>Provides two connected transports where data sent on one arrives on the other.
 *
 * @since 0.3.0
 */
public final class InMemoryHttp3Transport extends InMemoryByteTransport implements Http3Transport {

    public InMemoryHttp3Transport(BlockingQueue<ByteBuffer> inbound, BlockingQueue<ByteBuffer> outbound) {
        super(inbound, outbound);
    }

    /**
     * Creates a connected pair of in-memory transports.
     *
     * @return an array of two connected transports [client, server]
     */
    public static InMemoryHttp3Transport[] createPair() {
        // Four distinct queues — one per direction (WIP.md D-5): sharing the
        // outbound with the peer's inbound makes the async delivery thread
        // poll and re-offer the same queue, and the close() drain spins on
        // it (CI 131707457502). Deques: partial-read tails re-queue at head.
        var aIn = new LinkedBlockingDeque<ByteBuffer>();
        var aOut = new LinkedBlockingDeque<ByteBuffer>();
        var bIn = new LinkedBlockingDeque<ByteBuffer>();
        var bOut = new LinkedBlockingDeque<ByteBuffer>();
        InMemoryHttp3Transport a = new InMemoryHttp3Transport(aIn, aOut);
        InMemoryHttp3Transport b = new InMemoryHttp3Transport(bIn, bOut);
        a.peerRef = b;
        b.peerRef = a;
        return new InMemoryHttp3Transport[]{a, b};
    }
}
