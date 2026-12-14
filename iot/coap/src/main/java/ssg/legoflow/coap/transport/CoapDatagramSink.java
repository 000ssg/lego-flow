package ssg.legoflow.coap.transport;

import java.io.IOException;
import java.net.SocketAddress;
import java.nio.ByteBuffer;

/**
 * Datagram sink — the transport-branch seam (the {@code DnsResponseSink}
 * shape).
 *
 * <p>CoAP is a datagram protocol: each request is one datagram and every
 * reply is addressed to the request's (or the observer's) source address.
 * The protocol cores ({@code CoapClient}, {@code CoapServer}) therefore
 * send through a sink instead of owning a channel, and the branch decides
 * where the datagram bytes go:
 *
 * <ul>
 *   <li>the direct-socket branch passes a sink over its own
 *       {@code DatagramChannel};</li>
 *   <li>the DP/DF/service branch passes a sink over the
 *       channel-manager-driven {@code UdpDataChannel}
 *       ({@code UdpDataChannel::sendTo} — the sink contract matches
 *       verbatim).</li>
 * </ul>
 *
 * <p>The protocol logic is the same code either way — only where the
 * datagrams go differs (PLAN §2: never re-introduce a protocol-core fork
 * per branch).
 *
 * @since 0.3.0
 */
@FunctionalInterface
public interface CoapDatagramSink {

    /**
     * Sends one encoded CoAP datagram to the given target address.
     *
     * @param data the encoded message (consumed up to its limit)
     * @param to   the destination socket address
     * @throws IOException if the datagram cannot be sent
     * @since 0.3.0
     */
    void send(ByteBuffer data, SocketAddress to) throws IOException;
}
