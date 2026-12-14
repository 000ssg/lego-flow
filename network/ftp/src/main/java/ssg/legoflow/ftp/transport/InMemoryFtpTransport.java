package ssg.legoflow.ftp.transport;

import ssg.legoflow.service.channel.InMemoryByteTransport;

import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * In-memory transport for FTP protocol testing.
 *
 * @since 0.3.0
 */
public final class InMemoryFtpTransport extends InMemoryByteTransport implements FtpTransport {

    public InMemoryFtpTransport(BlockingQueue<ByteBuffer> inbound, BlockingQueue<ByteBuffer> outbound) {
        super(inbound, outbound);
    }

    /** In-memory pairs stand in for loopback. */
    @Override
    public InetAddress localAddress() {
        return InetAddress.getLoopbackAddress();
    }

    /** In-memory pairs stand in for loopback. */
    @Override
    public InetAddress remoteAddress() {
        return InetAddress.getLoopbackAddress();
    }

    /**
     * Creates a connected pair of in-memory transports.
     *
     * <p>Four distinct queues — one per direction. Sharing a queue between
     * a transport's outbound and the peer's inbound (the old two-queue
     * wiring) makes the async delivery thread poll and re-offer the same
     * queue it is delivering to, rotating it under a concurrent reader and
     * reordering chunks (enforce_dpdf D-5; the generic base's
     * {@code createPair} carries the same fix).
     *
     * @return an array of two connected transports [client, server]
     */
    public static InMemoryFtpTransport[] createPair() {
        BlockingQueue<ByteBuffer> aIn = new LinkedBlockingQueue<>();
        BlockingQueue<ByteBuffer> aOut = new LinkedBlockingQueue<>();
        BlockingQueue<ByteBuffer> bIn = new LinkedBlockingQueue<>();
        BlockingQueue<ByteBuffer> bOut = new LinkedBlockingQueue<>();
        InMemoryFtpTransport a = new InMemoryFtpTransport(aIn, aOut);
        InMemoryFtpTransport b = new InMemoryFtpTransport(bIn, bOut);
        a.peerRef = b;
        b.peerRef = a;
        return new InMemoryFtpTransport[]{a, b};
    }
}
