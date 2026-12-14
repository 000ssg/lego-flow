package ssg.legoflow.network.dns.client;

import ssg.legoflow.service.channel.DataChannel;
import ssg.legoflow.service.channel.DatagramHandler;
import ssg.legoflow.service.channel.DatagramPacketInfo;
import java.net.SocketAddress;

/**
 * Channel handler for the DNS client service (DP/DF/service branch).
 *
 * <p>Receives response datagrams on the manager-driven {@code UdpDataChannel}
 * and routes them to the service's transaction-ID matching
 * ({@link DnsClientService#onDatagram}). Sends need no callback — datagrams
 * are fire-and-forget from the querying thread.
 *
 * @since 0.1.0
 */
public final class DnsClientChannelHandler implements DatagramHandler {

    private final DnsClientService dnsClientService;

    public DnsClientChannelHandler(DnsClientService dnsClientService) {
        this.dnsClientService = dnsClientService;
    }

    @Override
    public void onDatagram(DataChannel channel, DatagramPacketInfo packet) {
        try {
            dnsClientService.onDatagram(packet);
        } catch (Exception e) {
            onError(channel, e);
        }
    }

    @Override
    public void onSendComplete(DataChannel channel, SocketAddress target) {
        // Fire-and-forget — the querying thread owns the response wait.
    }

    public DnsClientService getDnsClientService() { return dnsClientService; }
}
