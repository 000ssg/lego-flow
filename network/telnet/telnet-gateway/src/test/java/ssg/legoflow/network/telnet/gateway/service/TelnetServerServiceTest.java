package ssg.legoflow.network.telnet.gateway.service;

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
 * Unit tests for the service-branch telnet server (enforce_dpdf Phase 8):
 * builder, lifecycle state, and the session surface without a network
 * round trip.
 */
class TelnetServerServiceTest {

    private static DefaultServiceContext ctx() {
        return new DefaultServiceContext(ServiceUser.anonymous());
    }

    @Test
    void testBuilderBasic() {
        var svc = TelnetServerService.builder("127.0.0.1", 0)
                .name("my-telnet-server").priority(75)
                .terminalType("xterm")
                .build();
        ServiceDescriptor desc = svc.getDescriptor();
        assertThat(desc.name()).isEqualTo("my-telnet-server");
        assertThat(desc.priority()).isEqualTo(75);
    }

    @Test
    void testBuilderDefaults() {
        var svc = TelnetServerService.builder("127.0.0.1", 0).build();
        assertThat(svc.getDescriptor().dependencies()).isEmpty();
        assertThat(TelnetServerService.DEFAULT_PORT).isEqualTo(23);
        assertThat(TelnetServerService.DEFAULT_TERMINAL_TYPE).isEqualTo("vt100");
    }

    @Test
    void testInitialState() {
        var svc = TelnetServerService.builder("127.0.0.1", 0).build();
        assertThat(svc.isConnected()).isFalse();
        assertThat(svc.sessions()).isEmpty();
        assertThat(svc.clients()).isEmpty();
    }

    @Test
    void testLocalPortBeforeConnectThrows() {
        var svc = TelnetServerService.builder("127.0.0.1", 0).build();
        assertThatThrownBy(svc::localPort)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not connected");
    }

    @Test
    void testCreateChannelHandlerIdempotent() {
        var svc = TelnetServerService.builder("127.0.0.1", 0).build();
        ChannelHandler handler = svc.createChannelHandler();
        assertThat(handler).isInstanceOf(TelnetServerChannelHandler.class);
        assertThat(svc.createChannelHandler()).isSameAs(handler);
    }

    @Test
    void testDisconnectBeforeConnect() {
        var svc = TelnetServerService.builder("127.0.0.1", 0).build();
        assertThatCode(() -> svc.disconnect(ctx())).doesNotThrowAnyException();
    }

    @Test
    void testStatisticsBeforeProcessing() {
        var svc = TelnetServerService.builder("127.0.0.1", 0).build();
        assertThat(svc.getStatistics().getInCount(ByteBuffer.class)).isEqualTo(0);
    }

    @Test
    void testDescriptorDescription() {
        var svc = TelnetServerService.builder("127.0.0.1", 0).build();
        assertThat(svc.getDescriptor().description()).isEqualTo("Telnet Server Service");
    }
}
