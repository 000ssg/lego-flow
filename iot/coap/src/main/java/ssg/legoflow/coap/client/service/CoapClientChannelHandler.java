package ssg.legoflow.coap.client.service;

import ssg.legoflow.service.channel.DataChannel;
import ssg.legoflow.service.channel.DatagramHandler;
import ssg.legoflow.service.channel.DatagramPacketInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.net.SocketAddress;

/**
 * Channel handler for the CoAP client service (DP/DF/service branch).
 *
 * <p>Feeds received datagrams into the shared {@code CoapClient} core's
 * {@code onDatagram} — response correlation, CON retransmission, and
 * observe dispatch are the same code the socket branch runs (WIP.md D-14).
 * Sends need no callback — datagrams are fire-and-forget from the
 * requesting thread through the core's sink.
 *
 * @since 0.3.0
 */
public final class CoapClientChannelHandler implements DatagramHandler {

    private static final Logger LOG = LoggerFactory.getLogger(CoapClientChannelHandler.class);

    private final CoapClientService coapClientService;

    public CoapClientChannelHandler(CoapClientService coapClientService) {
        this.coapClientService = coapClientService;
    }

    @Override
    public void onDatagram(DataChannel channel, DatagramPacketInfo packet) {
        try {
            coapClientService.onDatagram(packet.data());
        } catch (Exception e) {
            // A bad datagram must never take down the manager's dispatch.
            LOG.debug("CoAP client datagram dispatch failed: {}", e.getMessage());
        }
    }

    @Override
    public void onSendComplete(DataChannel channel, SocketAddress target) {
        // Fire-and-forget — the requesting thread owns the response wait.
    }

    public CoapClientService getCoapClientService() {
        return coapClientService;
    }
}
