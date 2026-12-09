package ssg.legoflow.network.dns.client;

import ssg.legoflow.network.dns.protocol.DnsMessage;
import ssg.legoflow.network.dns.protocol.DnsRecord;
import ssg.legoflow.network.dns.protocol.RecordType;
import ssg.legoflow.network.dns.protocol.ResponseCode;
import ssg.legoflow.network.dns.rdata.ARecord;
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
import java.time.Duration;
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
        var ctx = new DefaultServiceContext(ServiceUser.anonymous());
        var manager = new SelectableChannelManager(ctx, 8192, 50);
        ctx.setAttribute("channelManager", manager);
        manager.startEventLoop();
        var service = DnsClientService.builder("localhost", port)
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
    void serviceClientQueryBeforeConnectFailsFast() throws Exception {
        try (var rig = clientRig()) {
            assertThatThrownBy(() ->
                    rig.service().query(DnsMessage.query("example.com.", RecordType.A)))
                    .isInstanceOf(IllegalStateException.class);
        }
    }
}
