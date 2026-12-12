package ssg.legoflow.network.snmp.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import ssg.legoflow.network.common.oid.ObjectIdentifier;
import ssg.legoflow.network.snmp.client.service.SnmpManagerService;
import ssg.legoflow.network.snmp.protocol.SnmpMessage;
import ssg.legoflow.network.snmp.protocol.SnmpPdu;
import ssg.legoflow.network.snmp.protocol.SnmpValue;
import ssg.legoflow.network.snmp.protocol.VarBind;
import ssg.legoflow.network.snmp.server.MibTree;
import ssg.legoflow.network.snmp.server.service.SnmpAgentService;
import ssg.legoflow.network.snmp.security.UsmEngine;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
/**
 * L3 E2E for the SNMP service branch (enforce_dpdf Phase 6): service
 * manager ↔ service agent over loopback UDP — the full operation surface
 * (GET/GETNEXT/GETBULK/SET), trap delivery to the manager's auxiliary
 * listener channel, and the bounded-failure behavior (a non-responding
 * agent must fail the request within the retry budget, not hang).
 *
 * <p>Lifecycle mirrors the other service-branch E2E suites: one
 * manager-driven rig per test, loopback only.
 */
@Timeout(90)
class SnmpServiceBranchE2ETest {

    private DefaultServiceContext ctx;
    private SelectableChannelManager manager;
    private SnmpAgentService agent;
    private SnmpManagerService mgr;
    private MibTree mib;

    @BeforeEach
    void startRig() throws IOException {
        ctx = new DefaultServiceContext(ServiceUser.anonymous());
        manager = new SelectableChannelManager(ctx, 8192, 50);
        ctx.setAttribute("channelManager", manager);
        manager.startEventLoop();

        mib = new MibTree();
        mib.put("1.3.6.1.2.1.1.1.0", SnmpValue.OctetString.of("Service Branch Agent"));
        mib.put("1.3.6.1.2.1.1.2.0", SnmpValue.Oid.of("1.3.6.1.4.1.99"));
        mib.put("1.3.6.1.2.1.1.3.0", new SnmpValue.TimeTicks(50000));
        mib.put("1.3.6.1.2.1.1.5.0", SnmpValue.OctetString.of("test-agent"));
        mib.put("1.3.6.1.2.1.1.6.0", SnmpValue.OctetString.of("Lab Room"));

        agent = SnmpAgentService.builder("127.0.0.1", 0)
                .name("e2e-snmp-agent")
                .mibTree(mib)
                .usmEngine(new UsmEngine(new byte[]{0x01, 0x02, 0x03, 0x04, 0x05}))
                .build();
        agent.connect(ctx);

        mgr = SnmpManagerService.builder("127.0.0.1", agent.port())
                .name("e2e-snmp-manager")
                .usmEngine(new UsmEngine(new byte[]{0x0A, 0x0B, 0x0C}))
                .timeoutMs(3000)
                .retries(1)
                .build();
        mgr.connect(ctx);
    }

    @AfterEach
    void stopRig() {
        // Clients before the rig: their disconnects unregister channels
        // on the still-running manager.
        if (mgr != null) {
            try { mgr.disconnect(ctx); } catch (Exception ignored) {}
        }
        if (agent != null) {
            try { agent.disconnect(ctx); } catch (Exception ignored) {}
        }
        if (manager != null) {
            manager.stopEventLoop();
            manager.close();
        }
    }

    @Test
    void testGetSingleOid() throws IOException {
        SnmpPdu.Response response = mgr.get(ObjectIdentifier.parse("1.3.6.1.2.1.1.1.0"));
        assertThat(response.errorStatus()).isEqualTo(0);
        assertThat(response.varBindList().size()).isEqualTo(1);
        assertThat(((SnmpValue.OctetString) response.varBindList().get(0).value()).asString())
                .isEqualTo("Service Branch Agent");
    }

    @Test
    void testGetMultipleOids() throws IOException {
        SnmpPdu.Response response = mgr.get(
                ObjectIdentifier.parse("1.3.6.1.2.1.1.1.0"),
                ObjectIdentifier.parse("1.3.6.1.2.1.1.5.0"));
        assertThat(response.errorStatus()).isEqualTo(0);
        assertThat(response.varBindList().size()).isEqualTo(2);
    }

    @Test
    void testGetNext() throws IOException {
        SnmpPdu.Response response = mgr.getNext(
                ObjectIdentifier.parse("1.3.6.1.2.1.1.1.0"));
        assertThat(response.errorStatus()).isEqualTo(0);
        assertThat(response.varBindList().get(0).oid().toDottedString())
                .isEqualTo("1.3.6.1.2.1.1.2.0");
    }

    @Test
    void testGetBulk() throws IOException {
        SnmpPdu.Response response = mgr.getBulk(0, 5,
                ObjectIdentifier.parse("1.3.6.1.2.1.1"));
        assertThat(response.errorStatus()).isEqualTo(0);
        assertThat(response.varBindList().size()).isGreaterThanOrEqualTo(4);
    }

    @Test
    void testSetAndVerify() throws IOException {
        VarBind vb = new VarBind(ObjectIdentifier.parse("1.3.6.1.2.1.1.5.0"),
                SnmpValue.OctetString.of("updated-host"));
        SnmpPdu.Response response = mgr.set(vb);
        assertThat(response.errorStatus()).isEqualTo(0);

        SnmpPdu.Response verify = mgr.get(ObjectIdentifier.parse("1.3.6.1.2.1.1.5.0"));
        assertThat(((SnmpValue.OctetString) verify.varBindList().get(0).value()).asString())
                .isEqualTo("updated-host");
    }

    @Test
    void testAgentStatisticsCountedThroughServiceBranch() throws IOException {
        mgr.get(ObjectIdentifier.parse("1.3.6.1.2.1.1.1.0"));
        mgr.get(ObjectIdentifier.parse("1.3.6.1.2.1.1.1.0"));
        assertThat(agent.queriesProcessed()).isGreaterThanOrEqualTo(2);
        assertThat(agent.responsesBuilt()).isGreaterThanOrEqualTo(2);
    }

    @Test
    void testTrapDeliveredToManagerListenerChannel() throws Exception {
        // A second manager with the auxiliary trap listener channel;
        // trapPort(0) binds a kernel-assigned ephemeral port, read back
        // from the channel's local address.
        var listenerSvc = SnmpManagerService.builder("127.0.0.1", agent.port())
                .name("e2e-snmp-trap-listener")
                .trapPort(0)
                .build();
        var received = new AtomicReference<SnmpMessage>();
        var latch = new CountDownLatch(1);
        listenerSvc.setTrapCallback(msg -> {
            received.set(msg);
            latch.countDown();
        });
        listenerSvc.connect(ctx);
        try {
            int trapPort = ((java.net.InetSocketAddress)
                    listenerSvc.getTrapChannel().getLocalAddress()).getPort();
            agent.sendTrapV2("127.0.0.1", trapPort,
                    4242, ObjectIdentifier.parse("1.3.6.1.6.3.1.1.5.1"));
            assertThat(latch.await(30, TimeUnit.SECONDS)).isTrue();
            assertThat(received.get()).isNotNull();
            assertThat(received.get().scopedPdu().pdu()).isInstanceOf(SnmpPdu.TrapV2.class);
            assertThat(agent.notificationsBuilt()).isEqualTo(1);
        } finally {
            listenerSvc.disconnect(ctx);
        }
    }

    @Test
    void testRequestToNonRespondingAgentFailsBounded() throws Exception {
        // A closed loopback UDP port receives nothing: the request must
        // fail after the retry budget, not hang (PLAN: no unbounded waits).
        var flaky = SnmpManagerService.builder("127.0.0.1", freePort())
                .name("e2e-snmp-flaky")
                .timeoutMs(300)
                .retries(1)
                .build();
        flaky.connect(ctx);
        try {
            long t0 = System.nanoTime();
            assertThatThrownBy(() -> flaky.get(
                    ObjectIdentifier.parse("1.3.6.1.2.1.1.1.0")))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("timed out");
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
            assertThat(elapsedMs).isLessThan(5000);
        } finally {
            flaky.disconnect(ctx);
        }
    }

    /** A free loopback port (no listener behind it). */
    private static int freePort() throws IOException {
        try (var server = java.nio.channels.ServerSocketChannel.open()) {
            server.bind(new java.net.InetSocketAddress("127.0.0.1", 0));
            return ((java.net.InetSocketAddress) server.getLocalAddress()).getPort();
        }
    }
}
