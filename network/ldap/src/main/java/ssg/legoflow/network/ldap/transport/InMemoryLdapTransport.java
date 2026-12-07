package ssg.legoflow.network.ldap.transport;

import ssg.legoflow.service.channel.InMemoryByteTransport;

import java.nio.ByteBuffer;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * In-memory transport for LDAP protocol testing.
 *
 * @since 0.3.0
 */
public final class InMemoryLdapTransport extends InMemoryByteTransport implements LdapTransport {

    public InMemoryLdapTransport(BlockingQueue<ByteBuffer> inbound, BlockingQueue<ByteBuffer> outbound) {
        super(inbound, outbound);
    }

    /**
     * Creates a connected pair of in-memory transports.
     */
    public static InMemoryLdapTransport[] createPair() {
        // Four distinct queues — one per direction (WIP.md D-5): sharing a
        // queue between a transport's outbound and the peer's inbound makes
        // the async delivery thread poll and re-offer the same queue,
        // reordering multi-chunk streams under a concurrent reader.
        var aIn = new LinkedBlockingQueue<ByteBuffer>();
        var aOut = new LinkedBlockingQueue<ByteBuffer>();
        var bIn = new LinkedBlockingQueue<ByteBuffer>();
        var bOut = new LinkedBlockingQueue<ByteBuffer>();
        var a = new InMemoryLdapTransport(aIn, aOut);
        var b = new InMemoryLdapTransport(bIn, bOut);
        a.peerRef = b;
        b.peerRef = a;
        return new InMemoryLdapTransport[]{a, b};
    }
}
