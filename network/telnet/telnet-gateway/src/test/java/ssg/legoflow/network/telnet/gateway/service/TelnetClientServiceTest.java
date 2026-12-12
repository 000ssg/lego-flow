package ssg.legoflow.network.telnet.gateway.service;

import org.junit.jupiter.api.Test;
import ssg.legoflow.network.telnet.negotiation.GatewayNegotiator;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.ServiceDescriptor;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.user.ServiceUser;
import java.nio.ByteBuffer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for the service-branch telnet client (enforce_dpdf Phase 8):
 * builder, lifecycle state, and the capability surface (timeouts,
 * negotiator) without a network round trip.
 */
class TelnetClientServiceTest {

    private static DefaultServiceContext ctx() {
        return new DefaultServiceContext(ServiceUser.anonymous());
    }

    @Test
    void testBuilderBasic() {
        var negotiator = new GatewayNegotiator();
        var svc = TelnetClientService.builder("127.0.0.1", 2323)
                .name("my-telnet-client").priority(75)
                .connectTimeout(1234).readTimeout(4321)
                .negotiator(negotiator)
                .build();
        ServiceDescriptor desc = svc.getDescriptor();
        assertThat(desc.name()).isEqualTo("my-telnet-client");
        assertThat(desc.priority()).isEqualTo(75);
        assertThat(svc.negotiator()).isSameAs(negotiator);
    }

    @Test
    void testBuilderDefaults() {
        var svc = TelnetClientService.builder("127.0.0.1", 23).build();
        assertThat(svc.getDescriptor().dependencies()).isEmpty();
        assertThat(TelnetClientService.DEFAULT_CONNECT_TIMEOUT_MS).isEqualTo(5000);
        assertThat(TelnetClientService.DEFAULT_READ_TIMEOUT_MS).isEqualTo(30_000);
        assertThat(svc.negotiator()).isInstanceOf(GatewayNegotiator.class);
    }

    @Test
    void testInitialState() {
        var svc = TelnetClientService.builder("127.0.0.1", 23).build();
        assertThat(svc.isConnected()).isFalse();
        assertThat(svc.getConnection()).isNull();
        assertThat(svc.getTransport()).isNull();
    }

    @Test
    void testCreateChannelHandlerBeforeConnect() {
        var svc = TelnetClientService.builder("127.0.0.1", 23).build();
        ChannelHandler handler = svc.createChannelHandler();
        assertThat(handler).isInstanceOf(TelnetClientChannelHandler.class);
        // Idempotent — the same instance backs the pipeline.
        assertThat(svc.createChannelHandler()).isSameAs(handler);
    }

    @Test
    void testDisconnectBeforeConnect() {
        var svc = TelnetClientService.builder("127.0.0.1", 23).build();
        assertThatCode(() -> svc.disconnect(ctx())).doesNotThrowAnyException();
    }

    @Test
    void testStatisticsBeforeProcessing() {
        var svc = TelnetClientService.builder("127.0.0.1", 23).build();
        assertThat(svc.getStatistics().getInCount(ByteBuffer.class)).isEqualTo(0);
    }

    @Test
    void testDescriptorDescription() {
        var svc = TelnetClientService.builder("127.0.0.1", 23).build();
        assertThat(svc.getDescriptor().description()).isEqualTo("Telnet Client Service");
    }

    // The send surface fails fast before connect — no rig needed.

    @Test
    void testSendBeforeConnectFailsFast() {
        var svc = TelnetClientService.builder("127.0.0.1", 23).build();
        assertThatThrownBy(() -> svc.send("x"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not connected");
    }

    @Test
    void testSendBytesBeforeConnectFailsFast() {
        var svc = TelnetClientService.builder("127.0.0.1", 23).build();
        assertThatThrownBy(() -> svc.send(new byte[]{1}))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void testSendCommandBeforeConnectFailsFast() {
        var svc = TelnetClientService.builder("127.0.0.1", 23).build();
        assertThatThrownBy(() -> svc.sendCommand(ssg.legoflow.network.telnet.base.TelnetCommand.DM))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void testSendNegotiateBeforeConnectFailsFast() {
        var svc = TelnetClientService.builder("127.0.0.1", 23).build();
        assertThatThrownBy(() -> svc.sendNegotiate(ssg.legoflow.network.telnet.base.TelnetCommand.WILL, 0))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void testSendSubnegotiationBeforeConnectFailsFast() {
        var svc = TelnetClientService.builder("127.0.0.1", 23).build();
        assertThatThrownBy(() -> svc.sendSubnegotiation(24, new byte[]{0}))
                .isInstanceOf(IllegalStateException.class);
    }

    // Bounded connect failure is covered by TelnetServiceBranchE2ETest
    // (it needs a channel-manager rig; this suite stays rig-free).
}
