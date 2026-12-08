package ssg.legoflow.coap.server.service;

import org.junit.jupiter.api.Test;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.ServiceDescriptor;
import ssg.legoflow.service.user.SimpleServiceUser;
import ssg.legoflow.service.user.UserType;
import java.nio.ByteBuffer;
import java.util.Set;
import static org.assertj.core.api.Assertions.*;

/**
 * Unit suite for the service-branch CoAP server (enforce_dpdf Phase 14):
 * builder surface, the unstarted shared core available from build time,
 * state before connect, handler creation. The round-trip behavior is
 * covered by {@code CoapServiceBranchE2ETest} (the manager rig).
 */
class CoapServerServiceTest {

    @Test void testBuilderBasic() {
        var svc = CoapServerService.builder(5683)
            .name("my-coap-server").priority(50).dependencies("network").build();
        ServiceDescriptor desc = svc.getDescriptor();
        assertThat(desc.name()).isEqualTo("my-coap-server");
        assertThat(desc.priority()).isEqualTo(50);
        assertThat(desc.dependencies()).contains("network");
    }

    @Test void testInitialState() {
        var svc = CoapServerService.builder(5683).build();
        assertThat(svc.isConnected()).isFalse();
    }

    @Test void testServerCoreAvailableFromBuildTime() {
        // The shared core is the unstarted CoapServer — resources can be
        // registered before connect().
        var svc = CoapServerService.builder(0).build();
        assertThat(svc.server()).isNotNull();
        assertThat(svc.server().isRunning()).isFalse();
    }

    @Test void testLocalPortBeforeConnect() {
        var svc = CoapServerService.builder(0).build();
        assertThat(svc.localPort()).isEqualTo(-1);
    }

    @Test void testStatisticsTracking() {
        var svc = CoapServerService.builder(5683).build();
        assertThat(svc.getStatistics()).isNotNull();
    }

    @Test void testChannelHandlerUnavailableBeforeConnect() {
        var svc = CoapServerService.builder(5683).build();
        // The handler is wired during connect (it needs the channel).
        assertThatThrownBy(svc::createChannelHandler)
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("connect()");
    }

    @Test void testServiceDependencies() {
        var svc = CoapServerService.builder(5683)
            .dependencies("network", "coap-core").build();
        assertThat(svc.getDependencies()).containsExactlyInAnyOrder("network", "coap-core");
    }

    @Test void testPriorityDefault() {
        var svc = CoapServerService.builder(5683).build();
        assertThat(svc.getPriority()).isEqualTo(100);
    }

    @Test void testConfigOverride() {
        var cfg = ssg.legoflow.coap.server.CoapServerConfig.withPort(6000);
        cfg.deduplicationWindow(); // the record carries the RFC 7252 defaults
        var svc = CoapServerService.builder(0).config(cfg).build();
        // The core is built from the override, not the builder port.
        assertThat(svc.server()).isNotNull();
    }

    @Test void testDisconnectBeforeConnect() {
        var svc = CoapServerService.builder(5683).build();
        var ctx = new DefaultServiceContext(
            new SimpleServiceUser("test", "Test User", UserType.EXACT, Set.of()));
        assertThatCode(() -> svc.disconnect(ctx)).doesNotThrowAnyException();
    }

    @Test void testStatisticsBeforeProcessing() {
        var svc = CoapServerService.builder(5683).build();
        assertThat(svc.getStatistics().getInCount(ByteBuffer.class)).isEqualTo(0);
    }
}
