package ssg.legoflow.network.dns.server;

import ssg.legoflow.network.dns.client.DnsClientService;
import ssg.legoflow.network.dns.protocol.DnsMessage;
import ssg.legoflow.network.dns.protocol.DnsRecord;
import ssg.legoflow.network.dns.protocol.RecordType;
import ssg.legoflow.network.dns.protocol.ResponseCode;
import ssg.legoflow.network.dns.rdata.ARecord;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Test;
import java.time.Duration;
import static org.assertj.core.api.Assertions.*;

/**
 * L4 service-branch interop tests: a service-branch {@link DnsClientService}
 * against a service-branch {@link DnsServerService} — both driven by their
 * own {@link SelectableChannelManager} selectors, sharing only the branch-
 * agnostic protocol cores. Covers the UDP happy path, the RFC 1035
 * truncation fallback through the manager-driven accept path, and the
 * zone-miss (REFUSED) answer.
 */
@Timeout(60)
class DnsServerServiceEndToEndTest {

    private static final int BULK_RECORDS = 60;

    private DnsServerService server;
    private SelectableChannelManager serverManager;
    private DefaultServiceContext serverCtx;
    private int port;

    @BeforeEach
    void startServer() {
        var zone = AuthoritativeZone.create("example.com", "ns1.example.com",
                "admin.example.com", 1L, 3600, 900, 604800, 86400);
        zone.addRecord(DnsRecord.of("example.com.", 3600, ARecord.of("93.184.216.34")));
        // Many A records: the answer section exceeds the 512-byte UDP limit,
        // so the server answers TC and the client must fall back to TCP.
        for (int i = 0; i < BULK_RECORDS; i++) {
            zone.addRecord(DnsRecord.of("bulk.example.com.", 300,
                    ARecord.of("10.0." + (i / 250) + "." + (i % 250))));
        }
        serverCtx = new DefaultServiceContext(ServiceUser.anonymous());
        var ctx = serverCtx;
        serverManager = new SelectableChannelManager(ctx, 8192, 50);
        ctx.setAttribute("channelManager", serverManager);
        serverManager.startEventLoop();
        server = DnsServerService.builder("localhost", 0)
                .name("eval-dns-server")
                .zones(zone)
                .build();
        server.connect(ctx);
        port = server.port();
        assertThat(port).isPositive();
    }

    @AfterEach
    void stopServer() throws Exception {
        if (server != null && serverCtx != null) {
            server.disconnect(serverCtx);
        }
        if (serverManager != null) {
            serverManager.stopEventLoop();
            serverManager.close();
        }
    }

    private record ClientRig(DefaultServiceContext ctx,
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

    private ClientRig clientRig() {
        var ctx = new DefaultServiceContext(ServiceUser.anonymous());
        var manager = new SelectableChannelManager(ctx, 8192, 50);
        ctx.setAttribute("channelManager", manager);
        manager.startEventLoop();
        var service = DnsClientService.builder("localhost", port)
                .timeout(Duration.ofSeconds(30))
                .name("eval-dns-client")
                .build();
        return new ClientRig(ctx, manager, service);
    }

    @Test
    void serviceServerAnswersUdpQueries() throws Exception {
        try (var rig = clientRig()) {
            rig.service().connect(rig.ctx());

            var response = rig.service().query(DnsMessage.query("example.com.", RecordType.A));

            assertThat(response.header().rCode()).isEqualTo(ResponseCode.NOERROR);
            assertThat(response.answers()).isNotEmpty();
            assertThat(response.answers().get(0).type()).isEqualTo(RecordType.A);
            assertThat(server.queriesReceived()).isGreaterThanOrEqualTo(1);
            assertThat(server.responsesSent()).isGreaterThanOrEqualTo(1);
        }
    }

    @Test
    void serviceServerHandlesTcpFallbackOnTruncation() throws Exception {
        try (var rig = clientRig()) {
            rig.service().connect(rig.ctx());

            var response = rig.service().query(DnsMessage.query("bulk.example.com.", RecordType.A));

            assertThat(response.header().tc()).isFalse();
            assertThat(response.header().rCode()).isEqualTo(ResponseCode.NOERROR);
            assertThat(response.answers()).hasSize(BULK_RECORDS);
        }
    }

    @Test
    void serviceServerRefusesUnknownZone() throws Exception {
        try (var rig = clientRig()) {
            rig.service().connect(rig.ctx());

            var response = rig.service().query(
                    DnsMessage.query("nowhere.example.org.", RecordType.A));

            assertThat(response.header().rCode()).isEqualTo(ResponseCode.REFUSED);
            assertThat(response.answers()).isEmpty();
        }
    }
}
