package ssg.legoflow.network.snmp.server.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ssg.legoflow.network.snmp.protocol.SnmpCodec;
import ssg.legoflow.network.snmp.protocol.SnmpMessage;
import ssg.legoflow.service.channel.DataChannel;
import ssg.legoflow.service.channel.DatagramHandler;
import ssg.legoflow.service.channel.DatagramPacketInfo;
import ssg.legoflow.service.channel.UdpDataChannel;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
/**
 * Channel handler for the service-branch SNMP agent
 * (enforce_dpdf Phase 6).
 *
 * <p>Implements {@link DatagramHandler}: the channel manager drains all
 * queued datagrams and fires each as {@code fireDatagram} with the sender
 * address preserved (WIP.md D-9) — {@code onRead} is never the intake
 * path for datagram channels. Each request datagram is decoded, handed to
 * the shared {@link ssg.legoflow.network.snmp.server.SnmpRequestProcessor}
 * core, and answered to the datagram's sender over the same channel —
 * the same request→response mapping the direct-socket branch runs.
 *
 * <p>Per-datagram failures are logged, not thrown: an undecodable or
 * unprocessable packet from an untrusted network peer must not tear down
 * the agent (parity with the socket branch's per-request isolation).
 *
 * @since 0.3.0
 */
public final class SnmpAgentChannelHandler implements DatagramHandler {

    private static final Logger LOG = LoggerFactory.getLogger(SnmpAgentChannelHandler.class);

    private final SnmpAgentService service;

    public SnmpAgentChannelHandler(SnmpAgentService service) {
        this.service = service;
    }

    /** Returns the owning service. */
    public SnmpAgentService service() {
        return service;
    }

    @Override
    public void onDatagram(DataChannel channel, DatagramPacketInfo packet) {
        var udp = channel instanceof UdpDataChannel u ? u : null;
        if (udp == null || !udp.isOpen()) {
            return;
        }
        try {
            var request = SnmpCodec.decodeMessage(packet.toByteArray());
            var processor = service.getProcessor();
            var responsePdu = processor.processRequest(request.scopedPdu().pdu());
            var response = processor.buildResponse(request, responsePdu);
            udp.sendTo(ByteBuffer.wrap(SnmpCodec.encodeMessage(response)), packet.sender());
        } catch (IllegalStateException e) {
            // connect() not run yet or already torn down — nothing to do.
            LOG.debug("SNMP datagram dropped (no processor): {}", e.getMessage());
        } catch (Exception e) {
            LOG.error("Error handling SNMP request from {}", packet.sender(), e);
        }
    }

    @Override
    public void onSendComplete(DataChannel channel, SocketAddress target) {
        // Send completion needs no per-datagram action; statistics are
        // counted in the processor.
    }

    @Override
    public void onDisconnect(DataChannel channel) {
        LOG.debug("SNMP agent channel disconnected");
    }

    @Override
    public void onError(DataChannel channel, Throwable cause) {
        LOG.warn("SNMP agent channel error", cause);
    }
}
