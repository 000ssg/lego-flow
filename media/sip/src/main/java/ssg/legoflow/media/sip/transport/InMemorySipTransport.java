package ssg.legoflow.media.sip.transport;

import ssg.legoflow.service.channel.InMemoryByteTransport;

import java.nio.ByteBuffer;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingDeque;

/**
 * In-memory byte transport for SIP testing.
 *
 * <p>Provides a byte-level transport SPI for testing SIP protocol logic
 * without network. This implements {@link ssg.legoflow.service.channel.ByteTransport}
 * rather than the protocol-specific {@link SipTransport}.
 *
 * @since 0.3.0
 */
public final class InMemorySipTransport extends InMemoryByteTransport {

    public InMemorySipTransport(BlockingQueue<ByteBuffer> inbound, BlockingQueue<ByteBuffer> outbound) {
        super(inbound, outbound);
    }

    public static InMemorySipTransport[] createPair() {
        // Four distinct queues — one per direction (WIP.md D-5): sharing the
        // outbound with the peer's inbound makes the async delivery thread
        // poll and re-offer the same queue, and the close() drain spins on
        // it (CI 131707457502). Deques: partial-read tails re-queue at head.
        var aIn = new LinkedBlockingDeque<ByteBuffer>();
        var aOut = new LinkedBlockingDeque<ByteBuffer>();
        var bIn = new LinkedBlockingDeque<ByteBuffer>();
        var bOut = new LinkedBlockingDeque<ByteBuffer>();
        var a = new InMemorySipTransport(aIn, aOut);
        var b = new InMemorySipTransport(bIn, bOut);
        a.peerRef = b;
        b.peerRef = a;
        return new InMemorySipTransport[]{a, b};
    }
}