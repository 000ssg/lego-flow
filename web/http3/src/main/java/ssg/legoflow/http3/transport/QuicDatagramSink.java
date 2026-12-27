package ssg.legoflow.http3.transport;

import java.io.IOException;
import java.net.SocketAddress;
import java.nio.ByteBuffer;

/**
 * QUIC datagram sink — the transport-branch seam (the
 * {@code CoapDatagramSink} shape, iot/coap WIP D-30).
 *
 * <p>QUIC is a datagram protocol: each QUIC packet is one UDP datagram
 * addressed to the peer. The live endpoint ({@code QuicUdpEndpoint})
 * therefore sends through a sink instead of owning a channel, and the
 * branch decides where the datagram bytes go:
 *
 * <ul>
 *   <li>a loopback/test branch passes a sink over its own
 *       {@code DatagramChannel};</li>
 *   <li>the service branch passes a sink over the channel-manager-driven
 *       {@code UdpDataChannel} ({@code UdpDataChannel::sendTo} — the
 *       sink contract matches verbatim).</li>
 * </ul>
 *
 * <p>Received datagrams flow the other way through the endpoint's
 * {@code onDatagram(ByteBuffer, SocketAddress)} entry point — the same
 * core runs either way; only where the datagrams come from and go differs
 * (no protocol-core fork per branch).
 *
 * @since 0.3.0
 */
@FunctionalInterface
public interface QuicDatagramSink {

    /**
     * Sends one protected QUIC packet as a UDP datagram to the given
     * target address.
     *
     * @param data the full protected packet (header ‖ ciphertext ‖ tag)
     *             — consumed up to its limit
     * @param to   the peer's socket address
     * @throws IOException if the datagram cannot be sent
     * @since 0.3.0
     */
    void send(ByteBuffer data, SocketAddress to) throws IOException;
}
