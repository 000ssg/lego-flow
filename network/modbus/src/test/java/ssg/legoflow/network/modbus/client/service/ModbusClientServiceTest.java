package ssg.legoflow.network.modbus.client.service;

import org.junit.jupiter.api.Test;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.ServiceDescriptor;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.user.ServiceUser;
import java.nio.ByteBuffer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
/**
 * Unit tests for the service-branch Modbus client (enforce_dpdf Phase 7):
 * builder, lifecycle state, and the capability surface (unit ID, connect/
 * read budgets) without a network round trip.
 */
class ModbusClientServiceTest {

    private static DefaultServiceContext ctx() {
        return new DefaultServiceContext(ServiceUser.anonymous());
    }

    @Test
    void testBuilderBasic() {
        var svc = ModbusClientService.builder("127.0.0.1", 502)
                .name("my-manager").priority(75)
                .unitId(7).connectTimeout(1234).readTimeout(4321)
                .build();
        ServiceDescriptor desc = svc.getDescriptor();
        assertThat(desc.name()).isEqualTo("my-manager");
        assertThat(desc.priority()).isEqualTo(75);
    }

    @Test
    void testBuilderDefaults() {
        var svc = ModbusClientService.builder("127.0.0.1", 502).build();
        assertThat(svc.getDescriptor().dependencies()).isEmpty();
        assertThat(ModbusClientService.DEFAULT_CONNECT_TIMEOUT_MS).isEqualTo(5000);
        assertThat(ModbusClientService.DEFAULT_READ_TIMEOUT_MS).isEqualTo(30_000);
    }

    @Test
    void testInitialState() {
        var svc = ModbusClientService.builder("127.0.0.1", 502).build();
        assertThat(svc.isConnected()).isFalse();
        assertThat(svc.getClient()).isNull();
        assertThat(svc.getTransport()).isNull();
    }

    @Test
    void testCreateChannelHandlerBeforeConnect() {
        var svc = ModbusClientService.builder("127.0.0.1", 502).build();
        ChannelHandler handler = svc.createChannelHandler();
        assertThat(handler).isInstanceOf(ModbusClientChannelHandler.class);
        // Idempotent — the same instance backs the pipeline.
        assertThat(svc.createChannelHandler()).isSameAs(handler);
    }

    @Test
    void testDisconnectBeforeConnect() {
        var svc = ModbusClientService.builder("127.0.0.1", 502).build();
        assertThatCode(() -> svc.disconnect(ctx())).doesNotThrowAnyException();
    }

    @Test
    void testStatisticsBeforeProcessing() {
        var svc = ModbusClientService.builder("127.0.0.1", 502).build();
        assertThat(svc.getStatistics().getInCount(ByteBuffer.class)).isEqualTo(0);
    }

    @Test
    void testDescriptorDescription() {
        var svc = ModbusClientService.builder("127.0.0.1", 502).build();
        assertThat(svc.getDescriptor().description()).isEqualTo("Modbus Client Service");
    }

    // Bounded connect failure is covered by ModbusServiceBranchE2ETest
    // (it needs a channel-manager rig; this suite stays rig-free).
}
