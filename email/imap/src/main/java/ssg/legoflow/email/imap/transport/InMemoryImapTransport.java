package ssg.legoflow.email.imap.transport;

import ssg.legoflow.service.channel.InMemoryByteTransport;

import java.nio.ByteBuffer;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingDeque;

/**
 * In-memory transport for testing the IMAP protocol without TCP sockets.
 *
 * @since 0.3.0
 */
public final class InMemoryImapTransport extends InMemoryByteTransport implements ImapTransport {

    public InMemoryImapTransport(BlockingQueue<ByteBuffer> inbound, BlockingQueue<ByteBuffer> outbound) {
        super(inbound, outbound);
    }

    /**
     * Creates a connected pair of in-memory transports.
     *
     * <p>Four distinct queues — one per direction. Sharing a queue between
     * a transport's outbound and the peer's inbound (the old two-queue
     * wiring) makes the async delivery thread poll and re-offer the same
     * queue it is delivering to, rotating it under a concurrent reader and
     * reordering chunks (enforce_dpdf D-5 — the mysql Phase 9 fix; the
     * same fix landed in the smtp/pg/redis in-memory transports in Phase 12).
     *
     * @return an array of two connected transports
     */
    public static InMemoryImapTransport[] createPair() {
        var aIn = new LinkedBlockingDeque<ByteBuffer>(); // deque: partial-read tails re-queue at the head
        var aOut = new LinkedBlockingDeque<ByteBuffer>();
        var bIn = new LinkedBlockingDeque<ByteBuffer>();
        var bOut = new LinkedBlockingDeque<ByteBuffer>();
        var a = new InMemoryImapTransport(aIn, aOut);
        var b = new InMemoryImapTransport(bIn, bOut);
        a.peerRef = b;
        b.peerRef = a;
        return new InMemoryImapTransport[]{a, b};

    }
}