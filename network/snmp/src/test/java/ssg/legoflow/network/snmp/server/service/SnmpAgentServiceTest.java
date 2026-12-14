package ssg.legoflow.network.snmp.server.service;

import org.junit.jupiter.api.Test;
import ssg.legoflow.network.snmp.server.MibTree;
import ssg.legoflow.network.snmp.security.UsmEngine;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.ServiceDescriptor;
import ssg.legoflow.service.user.ServiceUser;
import java.nio.ByteBuffer;
import static org.assertj.core.api.Assertions.*;
/**
 * Unit tests for the service-branch SNMP agent
 * (enforce_dpdf Phase 6): builder, lifecycle state, and the
 * capability surface (MibTree/UsmEngine injection, port, statistics,
 * handler) without a network round trip.
 */
class SnmpAgentServiceTest {

    private static DefaultServiceContext ctx() {
        return new DefaultServiceContext(ServiceUser.anonymous());
    }

    @Test
    void testBuilderBasic() {
        var tree = new MibTree();
        var usm = new UsmEngine(new byte[]{1, 2, 3});
        var svc = SnmpAgentService.builder("127.0.0.1", 0)
                .name("my-snmp").priority(50)
                .mibTree(tree).usmEngine(usm)
                .build();
        ServiceDescriptor desc = svc.getDescriptor();
        assertThat(desc.name()).isEqualTo("my-snmp");
        assertThat(svc.mibTree()).isSameAs(tree);
        assertThat(svc.usmEngine()).isSameAs(usm);
    }

    @Test
    void testBuilderDefaults() {
        var svc = SnmpAgentService.builder("127.0.0.1", 161).build();
        assertThat(svc.mibTree()).isNotNull();
        assertThat(svc.mibTree().isEmpty()).isTrue();
        assertThat(svc.usmEngine().engineId()).isNotEmpty();
    }

    @Test
    void testInitialState() {
        var svc = SnmpAgentService.builder("127.0.0.1", 0).build();
        assertThat(svc.isConnected()).isFalse();
        assertThat(svc.port()).isEqualTo(-1);
        assertThat(svc.boundAddress()).isNull();
        assertThat(svc.queriesProcessed()).isEqualTo(0);
        assertThat(svc.responsesBuilt()).isEqualTo(0);
    }

    @Test
    void testGetProcessorBeforeConnectThrows() {
        var svc = SnmpAgentService.builder("127.0.0.1", 0).build();
        assertThatThrownBy(svc::getProcessor)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("connect()");
    }

    @Test
    void testCreateChannelHandlerBeforeConnectThrows() {
        var svc = SnmpAgentService.builder("127.0.0.1", 0).build();
        assertThatThrownBy(svc::createChannelHandler)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("connect()");
    }

    @Test
    void testSendTrapBeforeConnectThrows() {
        var svc = SnmpAgentService.builder("127.0.0.1", 0).build();
        assertThatThrownBy(() -> svc.sendTrapV2("127.0.0.1", 162, 0,
                ssg.legoflow.network.common.oid.ObjectIdentifier.parse("1.3.6.1")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("connect()");
    }

    @Test
    void testDisconnectBeforeConnect() {
        var svc = SnmpAgentService.builder("127.0.0.1", 0).build();
        assertThatCode(() -> svc.disconnect(ctx())).doesNotThrowAnyException();
    }

    @Test
    void testStatisticsBeforeProcessing() {
        var svc = SnmpAgentService.builder("127.0.0.1", 0).build();
        assertThat(svc.getStatistics().getInCount(ByteBuffer.class)).isEqualTo(0);
    }
}
