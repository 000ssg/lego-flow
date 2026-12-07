package ssg.legoflow.network.modbus.server;

import org.junit.jupiter.api.Test;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.ServiceDescriptor;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.user.ServiceUser;
import java.nio.ByteBuffer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
/**
 * Unit tests for the service-branch Modbus server (enforce_dpdf Phase 7):
 * builder, lifecycle state, and the handler surface without a network
 * round trip.
 */
class ModbusServerServiceTest {

    private static DefaultServiceContext ctx() {
        return new DefaultServiceContext(ServiceUser.anonymous());
    }

    @Test
    void testBuilderBasic() {
        var memory = new DeviceMemory();
        var svc = ModbusServerService.builder("127.0.0.1", 502)
                .name("my-modbus").priority(50)
                .deviceMemory(memory)
                .build();
        ServiceDescriptor desc = svc.getDescriptor();
        assertThat(desc.name()).isEqualTo("my-modbus");
        assertThat(desc.priority()).isEqualTo(50);
        assertThat(svc.getDeviceMemory()).isSameAs(memory);
    }

    @Test
    void testBuilderDefaults() {
        var svc = ModbusServerService.builder("127.0.0.1", 502).build();
        assertThat(svc.getDeviceMemory()).isNotNull();
        assertThat(svc.getDescriptor().dependencies()).isEmpty();
        assertThat(ModbusServerService.DEFAULT_PORT).isEqualTo(502);
    }

    @Test
    void testInitialState() {
        var svc = ModbusServerService.builder("127.0.0.1", 502).build();
        assertThat(svc.isConnected()).isFalse();
        assertThat(svc.clients()).isEmpty();
    }

    @Test
    void testLocalPortBeforeConnectThrows() {
        var svc = ModbusServerService.builder("127.0.0.1", 502).build();
        assertThatThrownBy(svc::localPort)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not connected");
    }

    @Test
    void testCreateChannelHandler() {
        var svc = ModbusServerService.builder("127.0.0.1", 502).build();
        ChannelHandler handler = svc.createChannelHandler();
        assertThat(handler).isInstanceOf(ModbusServerChannelHandler.class);
        // Idempotent — the same instance backs the pipeline.
        assertThat(svc.createChannelHandler()).isSameAs(handler);
    }

    @Test
    void testDisconnectBeforeConnect() {
        var svc = ModbusServerService.builder("127.0.0.1", 502).build();
        assertThatCode(() -> svc.disconnect(ctx())).doesNotThrowAnyException();
    }

    @Test
    void testStatisticsBeforeProcessing() {
        var svc = ModbusServerService.builder("127.0.0.1", 502).build();
        assertThat(svc.getStatistics().getInCount(ByteBuffer.class)).isEqualTo(0);
    }

    @Test
    void testDescriptorDescription() {
        var svc = ModbusServerService.builder("127.0.0.1", 502).build();
        assertThat(svc.getDescriptor().description()).isEqualTo("Modbus Server Service");
    }
}
