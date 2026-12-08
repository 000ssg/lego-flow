package ssg.legoflow.email.smtp.transport;

import ssg.legoflow.service.channel.InMemoryByteTransport;

import java.nio.ByteBuffer;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * In-memory transport for testing the SMTP protocol without TCP sockets.
 *
 * @since 0.3.0
 */
public final class InMemorySmtpTransport extends InMemoryByteTransport implements SmtpTransport {

    public InMemorySmtpTransport(BlockingQueue<ByteBuffer> inbound, BlockingQueue<ByteBuffer> outbound) {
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
     * generic base's {@code createPair} carries the same fix — observed
     * live in the Phase 12 adapter suite, where a multi-line reply arrived
     * out of order).
     *
     * @return an array of two connected transports
     */
    public static InMemorySmtpTransport[] createPair() {
        BlockingQueue<ByteBuffer> aIn = new LinkedBlockingQueue<>();
        BlockingQueue<ByteBuffer> aOut = new LinkedBlockingQueue<>();
        BlockingQueue<ByteBuffer> bIn = new LinkedBlockingQueue<>();
        BlockingQueue<ByteBuffer> bOut = new LinkedBlockingQueue<>();
        InMemorySmtpTransport a = new InMemorySmtpTransport(aIn, aOut);
        InMemorySmtpTransport b = new InMemorySmtpTransport(bIn, bOut);
        a.peerRef = b;
        b.peerRef = a;
        return new InMemorySmtpTransport[]{a, b};
    }
}
