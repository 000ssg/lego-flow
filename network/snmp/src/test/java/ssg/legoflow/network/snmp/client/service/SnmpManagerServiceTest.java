package ssg.legoflow.network.snmp.client.service;

import org.junit.jupiter.api.Test;
import ssg.legoflow.network.common.oid.ObjectIdentifier;
import ssg.legoflow.network.snmp.protocol.SecurityLevel;
import ssg.legoflow.network.snmp.security.UsmEngine;
import ssg.legoflow.network.snmp.security.UsmUser;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.ServiceDescriptor;
import ssg.legoflow.service.user.ServiceUser;
import java.nio.ByteBuffer;
import static org.assertj.core.api.Assertions.*;
/**
 * Unit tests for the service-branch SNMP manager
 * (enforce_dpdf Phase 6): builder, lifecycle state, and the capability
 * surface (USM state, timeout/retries/trap-port configuration, handler)
 * without a network round trip.
 */
class SnmpManagerServiceTest {

    private static DefaultServiceContext ctx() {
        return new DefaultServiceContext(ServiceUser.anonymous());
    }

    @Test
    void testBuilderBasic() {
        var usm = new UsmEngine(new byte[]{9});
        var svc = SnmpManagerService.builder("127.0.0.1", 161)
                .name("my-manager").priority(75)
                .usmEngine(usm)
                .timeoutMs(1234)
                .retries(0)
                .trapPort(162)
                .build();
        ServiceDescriptor desc = svc.getDescriptor();
        assertThat(desc.name()).isEqualTo("my-manager");
        assertThat(svc.usmEngine()).isSameAs(usm);
        assertThat(svc.trapPort()).isEqualTo(162);
    }

    @Test
    void testBuilderDefaults() {
        var svc = SnmpManagerService.builder("127.0.0.1", 161).build();
        assertThat(svc.usmEngine()).isNotNull();
        assertThat(svc.trapPort()).isEqualTo(-1);
    }

    @Test
    void testInitialState() {
        var svc = SnmpManagerService.builder("127.0.0.1", 161).build();
        assertThat(svc.isConnected()).isFalse();
        assertThat(svc.getUdpChannel()).isNull();
        assertThat(svc.getTrapChannel()).isNull();
    }

    @Test
    void testOperationsBeforeConnectThrow() {
        var svc = SnmpManagerService.builder("127.0.0.1", 161).build();
        assertThatThrownBy(() -> svc.get(ObjectIdentifier.parse("1.3.6.1.2.1.1.1.0")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("connect()");
    }

    @Test
    void testCreateChannelHandlerBeforeConnectThrows() {
        var svc = SnmpManagerService.builder("127.0.0.1", 161).build();
        assertThatThrownBy(svc::createChannelHandler)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("connect()");
    }

    @Test
    void testDisconnectBeforeConnect() {
        var svc = SnmpManagerService.builder("127.0.0.1", 161).build();
        assertThatCode(() -> svc.disconnect(ctx())).doesNotThrowAnyException();
    }

    @Test
    void testUsmStateSetters() {
        var svc = SnmpManagerService.builder("127.0.0.1", 161).build();
        var user = new UsmUser("admin",
                ssg.legoflow.network.snmp.security.AuthProtocol.NONE, new byte[0],
                ssg.legoflow.network.snmp.security.PrivProtocol.NONE, new byte[0]);
        svc.setUser(user, SecurityLevel.NO_AUTH_NO_PRIV);
        svc.setRemoteEngine(new byte[]{0x01, 0x02}, 7, 1234);
        // No throw; state is read through the request path at connect time.
        assertThat(svc).isNotNull();
    }

    @Test
    void testStatisticsBeforeProcessing() {
        var svc = SnmpManagerService.builder("127.0.0.1", 161).build();
        assertThat(svc.getStatistics().getInCount(ByteBuffer.class)).isEqualTo(0);
    }
}
