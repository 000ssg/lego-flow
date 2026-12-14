package ssg.legoflow.upnp.ssdp;

import java.io.IOException;
import java.net.SocketAddress;
import java.nio.ByteBuffer;

/**
 * SSDP datagram sink — the transport-branch seam (the {@code CoapDatagramSink}
 * / {@code DnsResponseSink} shape).
 *
 * <p>SSDP is a datagram protocol: M-SEARCH requests and NOTIFY
 * advertisements are single datagrams on the fixed 239.255.255.250:1900
 * group, and M-SEARCH responses go back to the request's source address.
 * The protocol core ({@link SsdpService}) therefore sends through a sink
 * instead of owning a channel, and the branch decides where the datagram
 * bytes go:
 *
 * <ul>
 *   <li>the direct-socket branch keeps the core's own
 *       {@code DatagramChannel} as its sink;</li>
 *   <li>the DP/DF/service branch passes a sink over the
 *       channel-manager-driven {@code MulticastDataChannel}
 *       ({@code UdpDataChannel::sendTo} — the sink contract matches
 *       verbatim).</li>
 * </ul>
 *
 * <p>The protocol logic (device cache, listeners, search collection,
 * M-SEARCH response) is the same code either way — only where the
 * datagrams go differs (WIP.md D-31/D-32: never re-introduce a
 * protocol-core fork per branch).
 *
 * @since 0.2.0
 */
@FunctionalInterface
public interface SsdpDatagramSink {

    /**
     * Sends one encoded SSDP datagram to the given target address
     * (the multicast group for M-SEARCH/NOTIFY, the request source for
     * M-SEARCH responses).
     *
     * @param data the encoded message (consumed up to its limit)
     * @param to   the destination socket address
     * @throws IOException if the datagram cannot be sent
     * @since 0.2.0
     */
    void send(ByteBuffer data, SocketAddress to) throws IOException;
}
