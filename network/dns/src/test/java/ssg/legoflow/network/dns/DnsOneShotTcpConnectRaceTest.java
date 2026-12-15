package ssg.legoflow.network.dns;

import ssg.legoflow.network.dns.client.DnsClientService;
import ssg.legoflow.network.dns.protocol.DnsMessage;
import ssg.legoflow.network.dns.protocol.DnsRecord;
import ssg.legoflow.network.dns.protocol.RecordType;
import ssg.legoflow.network.dns.protocol.ResponseCode;
import ssg.legoflow.network.dns.rdata.ARecord;
import ssg.legoflow.network.dns.server.AuthoritativeZone;
import ssg.legoflow.network.dns.server.DnsServerService;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.time.Duration;

import static org.assertj.core.api.Assertions.*;

/**
 * Regression for the D-16 first-read-before-onConnect race (enforce_dpdf
 * WIP D-16) as it hit the dns one-shot TC→TCP path (opt_2 WIP O2-11): the
 * accept path registers the accepted channel and wakes the selector
 * BEFORE {@code fireConnect} runs, so a fast client's query can be read
 * (and must be buffered) before {@code onConnect} has created the
 * per-connection transport. Pre-fix, {@code DnsServerServiceHandler.onRead}
 * dropped those bytes (map lookup returned null) and the exchange died on
 * its 30 s read budget with the client seeing a bare EOF — at a rate of
 * ~1 % per exchange. This loop of 3000 one-shot TCP exchanges failed
 * within the first ~100 pre-fix and must stay green.
 *
 * <p>The manager keeps the registration-before-{@code fireConnect} order
 * (a de-facto contract the dns handler's first {@code send()} depends on
 * — D-16), so the discipline lives in the handler: per-client state is
 * created through {@code computeIfAbsent} from BOTH {@code onConnect} and
 * the first {@code onRead}.
 */
@Timeout(900)
class DnsOneShotTcpConnectRaceTest {

    private static final int EXCHANGES = 3000;
    private static final int BULK_RECORDS = 60;
    private static final Duration QUERY_DEADLINE = Duration.ofSeconds(60);

    private static DnsMessage bulkQuery() {
        return DnsMessage.query("bulk.example.com.", RecordType.A);
    }

    private static AuthoritativeZone zone() {
        var zone = AuthoritativeZone.create("example.com", "ns1.example.com",
                "admin.example.com", 1L, 3600, 900, 604800, 86400);
        zone.addRecord(DnsRecord.of("example.com.", 3600, ARecord.of("93.184.216.34")));
        for (int i = 0; i < BULK_RECORDS; i++) {
            zone.addRecord(DnsRecord.of("bulk.example.com.", 300,
                    ARecord.of("10.0." + (i / 250) + "." + (i % 250))));
        }
        return zone;
    }

    @Test
    void oneShotTcpLoopStaysGreen() throws Exception {
        var serverCtx = new DefaultServiceContext(ServiceUser.anonymous());
        var serverMgr = new SelectableChannelManager(serverCtx, 8192, SelectableChannelManager.NO_TIMEOUT_SELECT);
        serverCtx.setAttribute("channelManager", serverMgr);
        serverMgr.startEventLoop();
        var serverService = DnsServerService.builder("localhost", 0)
                .name("race-dns-server")
                .zones(zone())
                .build();
        var clientCtx = new DefaultServiceContext(ServiceUser.anonymous());
        var clientMgr = new SelectableChannelManager(clientCtx, 8192, SelectableChannelManager.NO_TIMEOUT_SELECT);
        clientCtx.setAttribute("channelManager", clientMgr);
        clientMgr.startEventLoop();
        DnsClientService clientService = null;
        try {
            serverService.connect(serverCtx);
            int port = serverService.port();
            assertThat(port).isPositive();
            clientService = DnsClientService.builder("localhost", port)
                    .timeout(QUERY_DEADLINE)
                    .name("race-dns-client")
                    .build();
            clientService.connect(clientCtx);

            // Warmup — let JIT + channel state settle (eval shape).
            for (int i = 0; i < 50; i++) {
                check(clientService.query(bulkQuery()));
            }

            long t0 = System.nanoTime();
            for (int i = 0; i < EXCHANGES; i++) {
                check(clientService.query(bulkQuery()));
            }
            System.out.printf("DnsOneShotTcpConnectRace: %d one-shot TCP exchanges green in %.1f s%n",
                    EXCHANGES, (System.nanoTime() - t0) / 1e9);
        } finally {
            if (clientService != null && clientService.isConnected()) {
                try { clientService.disconnect(clientCtx); } catch (Exception ignored) {}
            }
            if (serverService.isConnected()) {
                try { serverService.disconnect(serverCtx); } catch (Exception ignored) {}
            }
            clientMgr.stopEventLoop();
            clientMgr.close();
            serverMgr.stopEventLoop();
            serverMgr.close();
        }
    }

    private static void check(DnsMessage response) {
        assertThat(response.header().tc()).isFalse();
        assertThat(response.header().rCode()).isEqualTo(ResponseCode.NOERROR);
        assertThat(response.answers()).hasSize(BULK_RECORDS);
    }
}
