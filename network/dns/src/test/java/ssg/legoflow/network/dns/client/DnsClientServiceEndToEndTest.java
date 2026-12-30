package ssg.legoflow.network.dns.client;

import ssg.legoflow.network.dns.protocol.DnsCodec;
import ssg.legoflow.network.dns.protocol.DnsMessage;
import ssg.legoflow.network.dns.protocol.DnsRecord;
import ssg.legoflow.network.dns.protocol.RecordType;
import ssg.legoflow.network.dns.protocol.ResponseCode;
import ssg.legoflow.network.dns.rdata.ARecord;
import ssg.legoflow.network.dns.rdata.TxtRecord;
import ssg.legoflow.network.dns.server.AuthoritativeZone;
import ssg.legoflow.network.dns.server.DnsServer;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.time.Duration;
import java.util.List;
import static org.assertj.core.api.Assertions.*;

/**
 * L3/L4 transport-adapter tests for the DNS client's DP/DF/service branch:
 * a service-branch {@link DnsClientService} (manager-driven
 * {@code UdpDataChannel}, production selector) against a self-started
 * socket-branch {@link DnsServer} over loopback — the branches interoperate
 * because they share the protocol core.
 *
 * <p>Covers the UDP happy path and the RFC 1035 truncation fallback: a
 * response over 512 bytes comes back TC over UDP and is retried over the
 * per-fallback pipeline TCP connection.
 */
@Timeout(60)
class DnsClientServiceEndToEndTest {

    private static final int BULK_RECORDS = 60;

    private DnsServer server;
    private int port;

    @BeforeEach
    void startServer() throws IOException {
        var zone = AuthoritativeZone.create("example.com", "ns1.example.com",
                "admin.example.com", 1L, 3600, 900, 604800, 86400);
        zone.addRecord(DnsRecord.of("example.com.", 3600, ARecord.of("93.184.216.34")));
        // Many A records: the answer section exceeds the 512-byte UDP limit,
        // so the server answers TC and the client must fall back to TCP.
        for (int i = 0; i < BULK_RECORDS; i++) {
            zone.addRecord(DnsRecord.of("bulk.example.com.", 300,
                    ARecord.of("10.0." + (i / 250) + "." + (i % 250))));
        }
        server = new DnsServer(new InetSocketAddress("localhost", 0));
        server.addZone(zone);
        server.start();
        port = server.boundAddress().getPort();
    }

    @AfterEach
    void stopServer() throws Exception {
        if (server != null) {
            server.close();
        }
    }

    private record Rig(ssg.legoflow.service.ServiceContext ctx,
                       SelectableChannelManager manager, DnsClientService service)
            implements AutoCloseable {
        @Override
        public void close() throws Exception {
            if (service.isConnected()) {
                try { service.disconnect(ctx); } catch (Exception ignored) {}
            }
            manager.stopEventLoop();
            manager.close();
        }
    }

    private Rig clientRig() {
        return clientRig(port);
    }

    private Rig clientRig(int targetPort) {
        var ctx = new DefaultServiceContext(ServiceUser.anonymous());
        var manager = new SelectableChannelManager(ctx, 8192, 50);
        ctx.setAttribute("channelManager", manager);
        manager.startEventLoop();
        var service = DnsClientService.builder("localhost", targetPort)
                .timeout(Duration.ofSeconds(30))
                .name("eval-dns-client")
                .build();
        return new Rig(ctx, manager, service);
    }

    @Test
    void serviceClientQueriesOverUdp() throws Exception {
        try (var rig = clientRig()) {
            rig.service().connect(rig.ctx());

            var response = rig.service().query(DnsMessage.query("example.com.", RecordType.A));

            assertThat(response.header().rCode()).isEqualTo(ResponseCode.NOERROR);
            assertThat(response.answers()).isNotEmpty();
            assertThat(response.answers().get(0).type()).isEqualTo(RecordType.A);
        }
    }

    @Test
    void serviceClientFallsBackToTcpOnTruncation() throws Exception {
        try (var rig = clientRig()) {
            rig.service().connect(rig.ctx());

            var response = rig.service().query(DnsMessage.query("bulk.example.com.", RecordType.A));

            assertThat(response.header().tc()).isFalse();
            assertThat(response.header().rCode()).isEqualTo(ResponseCode.NOERROR);
            assertThat(response.answers()).hasSize(BULK_RECORDS);
        }
    }

    @Test
    void serviceClientFallsBackToTcpOnWireTruncatedResponse() throws Exception {
        // The bind9 shape (RFC 1035 §4.2.2): a UDP response truncated at
        // 512 bytes MID-RECORD — undecodable as a whole, TC in the intact
        // 12-byte header — followed by the TCP retry on the same port with
        // the full response. Pins the service-branch recovery
        // (`DnsClientService.onDatagram`), the sibling of
        // DnsClientTruncatedResponseFallbackTest's socket-branch pin —
        // the lego-server shape above is decodable and could never
        // exercise it.
        var chunk = "a".repeat(255);
        var udp = DatagramChannel.open();
        udp.bind(new InetSocketAddress("127.0.0.1", 0));
        udp.configureBlocking(true);
        udp.socket().setSoTimeout(20_000);
        var serverAddr = (InetSocketAddress) udp.getLocalAddress();
        var tcp = new ServerSocket();
        tcp.bind(new InetSocketAddress("127.0.0.1", serverAddr.getPort()));
        tcp.setSoTimeout(20_000);

        var responder = new Thread(() -> {
            try {
                var in = ByteBuffer.allocate(65536);
                var from = udp.receive(in);
                in.flip();
                var queryBytes = new byte[in.remaining()];
                in.get(queryBytes);
                var wire = DnsCodec.encode(DnsMessage.responseFor(
                        DnsCodec.decode(queryBytes), ResponseCode.NOERROR)
                        .addAnswer(DnsRecord.of("bigtxt.example.", 60,
                                new TxtRecord(List.of(chunk, chunk, chunk, chunk))))
                        .build());
                var truncated = new byte[512];
                System.arraycopy(wire, 0, truncated, 0, 512);
                truncated[2] |= 0x02; // TC: 0x0200 of the flags word = 0x02 of byte 2
                udp.send(ByteBuffer.wrap(truncated), from);

                try (var socket = tcp.accept()) {
                    socket.setSoTimeout(20_000);
                    var inStream = socket.getInputStream();
                    var len = inStream.read();
                    len = (len << 8) | inStream.read();
                    var tcpQuery = inStream.readNBytes(len);
                    var tcpResponse = DnsCodec.encode(DnsMessage.responseFor(
                            DnsCodec.decode(tcpQuery), ResponseCode.NOERROR)
                            .addAnswer(DnsRecord.of("bigtxt.example.", 60,
                                    new TxtRecord(List.of(chunk, chunk, chunk, chunk))))
                            .build());
                    var out = socket.getOutputStream();
                    out.write(tcpResponse.length >> 8);
                    out.write(tcpResponse.length & 0xFF);
                    out.write(tcpResponse);
                    out.flush();
                }
            } catch (Exception e) {
                // the client-side assertion below fails on any responder fault
            }
        }, "dns-wire-truncated-responder");
        responder.start();

        try (var rig = clientRig(serverAddr.getPort())) {
            rig.service().connect(rig.ctx());
            var response = rig.service().query(
                    DnsMessage.query("bigtxt.example.", RecordType.TXT));

            assertThat(response.header().tc())
                    .as("the TCP retry answered in full").isFalse();
            assertThat(response.header().rCode()).isEqualTo(ResponseCode.NOERROR);
            assertThat(response.answers()).hasSize(1);
            TxtRecord txt = (TxtRecord) response.answers().get(0).rdata();
            assertThat(txt.strings()).containsExactly(chunk, chunk, chunk, chunk);
        }

        responder.join(20_000);
        udp.close();
        tcp.close();
    }

    @Test
    void serviceClientQueryBeforeConnectFailsFast() throws Exception {
        try (var rig = clientRig()) {
            assertThatThrownBy(() ->
                    rig.service().query(DnsMessage.query("example.com.", RecordType.A)))
                    .isInstanceOf(IllegalStateException.class);
        }
    }
}
