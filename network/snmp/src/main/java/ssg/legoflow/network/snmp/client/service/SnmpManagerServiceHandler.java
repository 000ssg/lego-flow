package ssg.legoflow.network.snmp.client.service;

import ssg.legoflow.service.channel.DataChannel;
import ssg.legoflow.service.channel.DatagramHandler;
import ssg.legoflow.service.channel.DatagramPacketInfo;
import java.net.SocketAddress;
/**
 * Channel handler for the service-branch SNMP manager
 * (enforce_dpdf Phase 6).
 *
 * <p>Implements {@link DatagramHandler}: the channel manager fires each
 * received datagram as {@code fireDatagram} with the sender address
 * preserved (WIP.md D-9) — {@code onRead} is never the intake path for
 * datagram channels. The service owns two datagram channels on one
 * shared pipeline (the request channel on the primary slot, the optional
 * trap listener on the auxiliary slot), so datagrams are routed by
 * channel identity: request-channel datagrams complete the in-flight
 * pending request (message-ID matched by the service), trap-channel
 * datagrams go to the trap callback.
 *
 * @since 0.3.0
 */
public final class SnmpManagerServiceHandler implements DatagramHandler {

    private final SnmpManagerService service;

    public SnmpManagerServiceHandler(SnmpManagerService service) {
        this.service = service;
    }

    /** Returns the owning service. */
    public SnmpManagerService service() {
        return service;
    }

    @Override
    public void onDatagram(DataChannel channel, DatagramPacketInfo packet) {
        if (service.isTrapChannel(channel)) {
            service.onTrapDatagram(packet);
        } else {
            service.onDatagram(packet);
        }
    }

    @Override
    public void onSendComplete(DataChannel channel, SocketAddress target) {
        // Send completion needs no per-datagram action.
    }

    @Override
    public void onDisconnect(DataChannel channel) {
        // Channel lifecycle is owned by the service's disconnect path.
    }

    @Override
    public void onError(DataChannel channel, Throwable cause) {
        // The service's disconnect path tears the channels down.
    }
}
