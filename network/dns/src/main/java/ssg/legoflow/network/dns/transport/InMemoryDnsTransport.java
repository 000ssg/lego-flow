package ssg.legoflow.network.dns.transport;

import ssg.legoflow.service.channel.InMemoryByteTransport;

import java.nio.ByteBuffer;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * In-memory transport for DNS testing without network.
 *
 * @since 0.3.0
 */
public final class InMemoryDnsTransport extends InMemoryByteTransport implements DnsTransport {

    public InMemoryDnsTransport(BlockingQueue<ByteBuffer> inbound, BlockingQueue<ByteBuffer> outbound) {
        super(inbound, outbound);
    }

    public static InMemoryDnsTransport[] createPair() {
        // Four distinct queues — one per direction. Sharing a queue
        // between a transport's outbound and the peer's inbound (the old
        // two-queue wiring) made the async delivery thread poll and
        // re-offer the same queue it was delivering to, rotating it under
        // a concurrent reader and reordering the stream (service WIP D-5).
        var aIn = new LinkedBlockingQueue<ByteBuffer>();
        var aOut = new LinkedBlockingQueue<ByteBuffer>();
        var bIn = new LinkedBlockingQueue<ByteBuffer>();
        var bOut = new LinkedBlockingQueue<ByteBuffer>();
        var a = new InMemoryDnsTransport(aIn, aOut);
        var b = new InMemoryDnsTransport(bIn, bOut);
        a.peerRef = b;
        b.peerRef = a;
        return new InMemoryDnsTransport[]{a, b};
    }
}