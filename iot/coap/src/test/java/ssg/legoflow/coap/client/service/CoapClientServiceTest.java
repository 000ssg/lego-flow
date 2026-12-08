package ssg.legoflow.coap.client.service;

import org.junit.jupiter.api.Test;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.ServiceDescriptor;
import ssg.legoflow.service.user.SimpleServiceUser;
import ssg.legoflow.service.user.UserType;
import java.nio.ByteBuffer;
import java.util.Set;
import static org.assertj.core.api.Assertions.*;

/**
 * Unit suite for the service-branch CoAP client (enforce_dpdf Phase 14):
 * builder surface, RFC 7252 defaults, state before connect, handler
 * creation. The round-trip and bounded-failure behavior is covered by
 * {@code CoapServiceBranchE2ETest} (the manager rig).
 */
class CoapClientServiceTest {

    @Test void testBuilderBasic() {
        var svc = CoapClientService.builder("localhost", 5683)
            .name("my-coap").priority(50).dependencies("network").build();
        ServiceDescriptor desc = svc.getDescriptor();
        assertThat(desc.name()).isEqualTo("my-coap");
        assertThat(desc.priority()).isEqualTo(50);
        assertThat(desc.dependencies()).contains("network");
    }

    @Test void testInitialState() {
        var svc = CoapClientService.builder("localhost", 5683).build();
        assertThat(svc.isConnected()).isFalse();
    }

    @Test void testClientUnavailableBeforeConnect() {
        var svc = CoapClientService.builder("localhost", 5683).build();
        assertThat(svc.getUdpChannel()).isNull();
        assertThatThrownBy(svc::client)
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("connect()");
    }

    @Test void testStatisticsTracking() {
        var svc = CoapClientService.builder("localhost", 5683).build();
        assertThat(svc.getStatistics()).isNotNull();
    }

    @Test void testChannelHandlerUnavailableBeforeConnect() {
        var svc = CoapClientService.builder("localhost", 5683).build();
        // The handler is wired during connect (it needs the channel).
        assertThatThrownBy(svc::createChannelHandler)
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("connect()");
    }

    @Test void testServiceDependencies() {
        var svc = CoapClientService.builder("localhost", 5683)
            .dependencies("network", "coap-server").build();
        assertThat(svc.getDependencies()).containsExactlyInAnyOrder("network", "coap-server");
    }

    @Test void testPriorityDefault() {
        var svc = CoapClientService.builder("localhost", 5683).build();
        assertThat(svc.getPriority()).isEqualTo(100);
    }

    @Test void testRfc7252Defaults() {
        // The service's request path uses the CoapClientConfig defaults —
        // RFC 7252: 2000 ms ACK timeout, 4 retransmissions.
        var cfg = ssg.legoflow.coap.client.CoapClientConfig.defaults("localhost", 5683);
        assertThat(cfg.ackTimeout()).isEqualTo(2000);
        assertThat(cfg.maxRetransmit()).isEqualTo(4);
    }

    @Test void testDisconnectBeforeConnect() {
        var svc = CoapClientService.builder("localhost", 5683).build();
        var ctx = new DefaultServiceContext(
            new SimpleServiceUser("test", "Test User", UserType.EXACT, Set.of()));
        assertThatCode(() -> svc.disconnect(ctx)).doesNotThrowAnyException();
    }

    @Test void testStatisticsBeforeProcessing() {
        var svc = CoapClientService.builder("localhost", 5683).build();
        assertThat(svc.getStatistics().getInCount(ByteBuffer.class)).isEqualTo(0);
    }
}
