package ssg.legoflow.media.rtsp.transport;

import ssg.legoflow.service.channel.InMemoryByteTransport;

import java.nio.ByteBuffer;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingDeque;

/**
 * In-memory transport for RTSP testing.
 *
 * @since 0.3.0
 */
public final class InMemoryRtspTransport extends InMemoryByteTransport implements RtspTransport {

    public InMemoryRtspTransport(BlockingQueue<ByteBuffer> inbound, BlockingQueue<ByteBuffer> outbound) {
        super(inbound, outbound);
    }

    public static InMemoryRtspTransport[] createPair() {
        // Four distinct queues — one per direction (WIP.md D-5): sharing the
        // outbound with the peer's inbound makes the async delivery thread
        // poll and re-offer the same queue, and the close() drain spins on
        // it (CI 131707457502). Deques: partial-read tails re-queue at head.
        var aIn = new LinkedBlockingDeque<ByteBuffer>();
        var aOut = new LinkedBlockingDeque<ByteBuffer>();
        var bIn = new LinkedBlockingDeque<ByteBuffer>();
        var bOut = new LinkedBlockingDeque<ByteBuffer>();
        var a = new InMemoryRtspTransport(aIn, aOut);
        var b = new InMemoryRtspTransport(bIn, bOut);
        a.peerRef = b;
        b.peerRef = a;
        return new InMemoryRtspTransport[]{a, b};
    }
}