package ssg.legoflow.coap.server.service;

import ssg.legoflow.coap.codec.CoapCodec;
import ssg.legoflow.service.channel.DataChannel;
import ssg.legoflow.service.channel.DatagramHandler;
import ssg.legoflow.service.channel.DatagramPacketInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.net.SocketAddress;

/**
 * Channel handler for the CoAP server service (DP/DF/service branch).
 *
 * <p>One bound channel answers all requests: an incoming datagram is
 * decoded and fed to {@link CoapServer
 * #handleMessage(ssg.legoflow.coap.protocol.CoapMessage, SocketAddress)};
 * the returned response (if any) leaves through the core's sink — the
 * manager-driven {@code UdpDataChannel} in this branch — and any pending
 * separate responses are flushed (RFC 7252 §5.2.2). The socket branch runs
 * the identical sequence in its receive loop (WIP.md D-14).
 *
 * @since 0.3.0
 */
public final class CoapServerChannelHandler implements DatagramHandler {

    private static final Logger LOG = LoggerFactory.getLogger(CoapServerChannelHandler.class);

    private final CoapServerService service;
    private final CoapCodec codec = new CoapCodec();

    public CoapServerChannelHandler(CoapServerService service) {
        this.service = service;
    }

    public CoapServerService getService() {
        return service;
    }

    @Override
    public void onDatagram(DataChannel channel, DatagramPacketInfo packet) {
        try {
            var message = codec.decode(packet.data());
            var response = service.server().handleMessage(message, packet.sender());
            if (response != null) {
                service.server().sendResponse(response, packet.sender());
            }
            // Deliver any pending separate responses (RFC 7252 §5.2.2) —
            // the socket branch's receive loop does the same.
            service.server().flushSeparateResponses();
        } catch (Exception e) {
            LOG.error("Error handling CoAP request from {}", packet.sender(), e);
        }
    }

    @Override
    public void onSendComplete(DataChannel channel, SocketAddress target) {
        // Fire-and-forget — no per-datagram completion interest.
    }
}
