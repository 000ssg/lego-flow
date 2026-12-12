package ssg.legoflow.network.dns.server;

import java.io.IOException;
import java.net.SocketAddress;

/**
 * Response sink for UDP DNS responses — the transport-branch seam.
 *
 * <p>The socket branch passes a sink over its own {@code DatagramChannel};
 * the DP/DF/service branch passes one over the channel-manager-driven
 * {@code UdpDataChannel}. The protocol core
 * ({@link DnsServer#handleUdpQuery(byte[], SocketAddress, DnsResponseSink)})
 * is identical either way — only where the response bytes go differs.
 *
 * @since 0.3.0
 */
@FunctionalInterface
public interface DnsResponseSink {

    /**
     * Sends an encoded DNS response datagram to the query's sender.
     *
     * @param data the encoded response message
     * @param to   the query's sender address
     * @throws IOException if the response cannot be sent
     * @since 0.3.0
     */
    void send(byte[] data, SocketAddress to) throws IOException;
}
