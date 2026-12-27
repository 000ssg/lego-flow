package ssg.legoflow.http3.client.service;

import ssg.legoflow.service.channel.DataChannel;
import ssg.legoflow.service.channel.DatagramHandler;
import ssg.legoflow.service.channel.DatagramPacketInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.net.SocketAddress;
import java.nio.ByteBuffer;

/**
 * Channel handler for the HTTP/3 client service (DP/DF/service branch,
 * C5). One connection per service: every inbound datagram is fed to the
 * connection's {@link ssg.legoflow.http3.quic.QuicUdpEndpoint#onDatagram};
 * replies leave through the manager-driven channel's sink.
 *
 * @since 0.1.0
 */
public final class Http3ClientChannelHandler implements DatagramHandler {

    private static final Logger LOG = LoggerFactory.getLogger(Http3ClientChannelHandler.class);

    private final Http3ClientService service;

    public Http3ClientChannelHandler(Http3ClientService service) {
        this.service = service;
    }

    public Http3ClientService getService() {
        return service;
    }

    @Override
    public void onDatagram(DataChannel channel, DatagramPacketInfo packet) {
        try {
            service.endpoint().onDatagram(packet.data(), packet.sender());
        } catch (RuntimeException e) {
            LOG.warn("Datagram processing failed: {}", e.getMessage());
        }
    }

    @Override
    public void onSendComplete(DataChannel channel, SocketAddress target) {
        // Fire-and-forget — no per-datagram completion interest.
    }
}
