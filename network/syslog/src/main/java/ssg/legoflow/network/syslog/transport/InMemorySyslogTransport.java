package ssg.legoflow.network.syslog.transport;

import ssg.legoflow.service.channel.InMemoryByteTransport;

import java.nio.ByteBuffer;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * In-memory transport for Syslog testing.
 *
 * @since 0.3.0
 */
public final class InMemorySyslogTransport extends InMemoryByteTransport implements SyslogTransport {

    public InMemorySyslogTransport(BlockingQueue<ByteBuffer> inbound, BlockingQueue<ByteBuffer> outbound) {
        super(inbound, outbound);
    }

    public static InMemorySyslogTransport[] createPair() {
        // Four distinct queues — one per direction. Sharing a queue between
        // a transport's outbound and the peer's inbound (the old two-queue
        // wiring) makes the async delivery thread poll and re-offer the same
        // queue it is delivering to, rotating it under a concurrent reader
        // and reordering chunks (enforce_dpdf D-5; the generic base's
        // createPair carries the same fix).
        var aIn = new LinkedBlockingQueue<ByteBuffer>();
        var aOut = new LinkedBlockingQueue<ByteBuffer>();
        var bIn = new LinkedBlockingQueue<ByteBuffer>();
        var bOut = new LinkedBlockingQueue<ByteBuffer>();
        var a = new InMemorySyslogTransport(aIn, aOut);
        var b = new InMemorySyslogTransport(bIn, bOut);
        a.peerRef = b;
        b.peerRef = a;
        return new InMemorySyslogTransport[]{a, b};
    }
}