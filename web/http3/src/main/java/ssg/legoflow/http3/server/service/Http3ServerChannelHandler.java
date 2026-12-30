package ssg.legoflow.http3.server.service;

import ssg.legoflow.http.server.SimpleHttpContext;
import ssg.legoflow.http3.Http3UdpConnection;
import ssg.legoflow.http3.quic.QuicUdpEndpoint;
import ssg.legoflow.service.channel.DataChannel;
import ssg.legoflow.service.channel.DatagramHandler;
import ssg.legoflow.service.channel.DatagramPacketInfo;
import ssg.legoflow.service.channel.UdpDataChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Channel handler for the HTTP/3 server service (DP/DF/service branch, C5).
 *
 * <p>One bound channel serves all connections: an inbound datagram is
 * demultiplexed by its destination connection ID. A client's Initial packet
 * starts a new connection (keyed by the client-chosen DCID); every later
 * packet from that client carries the server's own source CID — long
 * headers are self-describing (RFC 9000 §17.2: the DCID length is byte 1)
 * and short headers carry the fixed 8-byte server CID — so both resolve
 * through the SCID map. Unknown CIDs are dropped (a stateless reset is out
 * of scope, C5). The datagram is then fed to the per-connection
 * {@link QuicUdpEndpoint#onDatagram}; replies leave through the
 * manager-driven channel's sink.
 *
 * @since 0.1.0
 */
public final class Http3ServerChannelHandler implements DatagramHandler {

    private static final Logger LOG = LoggerFactory.getLogger(Http3ServerChannelHandler.class);

    /** One live QUIC connection + its HTTP/3 session. */
    private record ServerConnection(QuicUdpEndpoint endpoint, Http3UdpConnection http3) {
    }

    private final Http3ServerService service;
    /** The client's Initial DCID → connection (first contact only). */
    private final Map<String, ServerConnection> byOdcid = new ConcurrentHashMap<>();
    /** The server's source CID → connection (handshake + 1-RTT packets). */
    private final Map<String, ServerConnection> byScid = new ConcurrentHashMap<>();

    public Http3ServerChannelHandler(Http3ServerService service) {
        this.service = service;
    }

    public Http3ServerService getService() {
        return service;
    }

    @Override
    public void onDatagram(DataChannel channel, DatagramPacketInfo packet) {
        var data = toBytes(packet.data());
        var dcid = demuxCid(data);
        if (dcid == null) {
            LOG.debug("Unparseable datagram ({} bytes) dropped", data.length);
            return;
        }
        var key = cidKey(dcid);
        var conn = byScid.get(key);
        if (conn == null && isInitial(data)) {
            // First contact: the client's chosen DCID starts the connection.
            conn = byOdcid.get(key);
            if (conn == null) {
                conn = createConnection(dcid, packet.sender(), (UdpDataChannel) channel);
            }
        }
        if (conn == null) {
            LOG.debug("No connection for the destination CID — datagram dropped");
            return;
        }
        try {
            conn.endpoint().onDatagram(ByteBuffer.wrap(data), packet.sender());
        } catch (RuntimeException e) {
            LOG.warn("Datagram processing failed ({}): {}", e.getClass().getSimpleName(), e.getMessage());
        }
    }

    @Override
    public void onSendComplete(DataChannel channel, SocketAddress target) {
        // Fire-and-forget — no per-datagram completion interest.
    }

    /** Creates the server endpoint + HTTP/3 session for a new connection. */
    private ServerConnection createConnection(byte[] odcid, SocketAddress peer, UdpDataChannel channel) {
        var endpoint = QuicUdpEndpoint.server(odcid, service.quicSettings(),
                channel::sendTo, service.chain(), service.key(), false);
        var http3 = new Http3UdpConnection(endpoint, false);
        endpoint.setStreamListener(sd -> http3.onStreamData(
                sd.streamId(), sd.offset(), sd.data(), sd.fin()));
        endpoint.setOnHandshakeComplete(ep -> http3.initialize());
        http3.setRequestCallback((streamId, request) ->
                service.requestHandler().handle(new SimpleHttpContext(request), request));
        endpoint.setOnClose(code -> {
            byOdcid.remove(cidKey(odcid));
            byScid.remove(cidKey(endpoint.localScid()));
        });
        var conn = new ServerConnection(endpoint, http3);
        byOdcid.put(cidKey(odcid), conn);
        byScid.put(cidKey(endpoint.localScid()), conn);
        endpoint.start();
        LOG.debug("New HTTP/3 connection from {} (odcid {})", peer,
                String.format("%02x", Arrays.hashCode(odcid)));
        return conn;
    }

    /** Closes every live connection (service teardown). */
    public void closeAllConnections() {
        byScid.values().forEach(c -> {
            try {
                c.endpoint().close();
            } catch (Exception ignored) {}
        });
        byOdcid.clear();
        byScid.clear();
    }

    /** The number of live connections. */
    public int connectionCount() {
        return byScid.size();
    }

    // ------------------------------------------------------------------
    // Demux (RFC 9000 §17.2)
    // ------------------------------------------------------------------

    /**
     * The destination CID of an inbound datagram. Long header layout
     * (RFC 9000 §17.2): byte 0, VERSION (4 bytes), DCID length, DCID —
     * so the DCID length is byte 5 and the DCID starts at byte 6
     * (self-describing). Short headers carry the server's own
     * fixed-length CID right after byte 0.
     */
    static byte[] demuxCid(byte[] data) {
        if (data.length < 2) {
            return null;
        }
        if ((data[0] & 0x80) != 0) {
            if (data.length < 6) {
                return null;
            }
            var len = data[5] & 0xFF;
            if (len > 20 || 6 + len > data.length) {
                return null;
            }
            return Arrays.copyOfRange(data, 6, 6 + len);
        }
        if (data.length < 1 + QuicUdpEndpoint.INITIAL_CID_LENGTH) {
            return null;
        }
        return Arrays.copyOfRange(data, 1, 1 + QuicUdpEndpoint.INITIAL_CID_LENGTH);
    }

    /** True for long-header Initial packets (type 0x0 in mask 0x30). */
    static boolean isInitial(byte[] data) {
        return data.length > 0
                && (data[0] & 0x80) != 0
                && ((data[0] >> 4) & 0x3) == 0;
    }

    private static String cidKey(byte[] cid) {
        return java.util.Base64.getEncoder().encodeToString(cid);
    }

    private static byte[] toBytes(ByteBuffer buf) {
        var b = buf.duplicate();
        var out = new byte[b.remaining()];
        b.get(out);
        return out;
    }
}
