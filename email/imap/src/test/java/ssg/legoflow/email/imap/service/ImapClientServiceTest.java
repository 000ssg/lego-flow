package ssg.legoflow.email.imap.service;

import org.junit.jupiter.api.Test;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.ServiceDescriptor;
import ssg.legoflow.service.user.SimpleServiceUser;
import ssg.legoflow.service.user.UserType;
import java.nio.ByteBuffer;
import java.util.Set;
import static org.assertj.core.api.Assertions.*;

/**
 * Unit suite for the service-branch IMAP client (enforce_dpdf Phase 13):
 * builder surface, defaults, state before connect, handler creation. The
 * bounded-failure and handshake behavior is covered by
 * {@code ImapServiceBranchE2ETest} (the manager rig).
 */
class ImapClientServiceTest {

    @Test void testBuilderBasic() {
        var svc = ImapClientService.builder("localhost", 143)
            .name("my-imap").priority(50).dependencies("network").build();
        ServiceDescriptor desc = svc.getDescriptor();
        assertThat(desc.name()).isEqualTo("my-imap");
        assertThat(desc.priority()).isEqualTo(50);
        assertThat(desc.dependencies()).contains("network");
    }

    @Test void testInitialState() {
        var svc = ImapClientService.builder("localhost", 143).build();
        assertThat(svc.isConnected()).isFalse();
    }

    @Test void testClientNullBeforeConnect() {
        var svc = ImapClientService.builder("localhost", 143).build();
        assertThat(svc.client()).isNull();
        assertThat(svc.getTransport()).isNull();
    }

    @Test void testStatisticsTracking() {
        var svc = ImapClientService.builder("localhost", 143).build();
        assertThat(svc.getStatistics()).isNotNull();
    }

    @Test void testChannelHandlerCreation() {
        var svc = ImapClientService.builder("localhost", 143).build();
        var handler = (ImapClientChannelHandler) svc.createChannelHandler();
        assertThat(handler).isNotNull();
        assertThat(handler.getImapClientService()).isEqualTo(svc);
        // Idempotent: the same handler instance is returned.
        assertThat(svc.createChannelHandler()).isSameAs(handler);
    }

    @Test void testServiceDependencies() {
        var svc = ImapClientService.builder("localhost", 143)
            .dependencies("network", "mail-store").build();
        assertThat(svc.getDependencies()).containsExactlyInAnyOrder("network", "mail-store");
    }

    @Test void testPriorityDefault() {
        var svc = ImapClientService.builder("localhost", 143).build();
        assertThat(svc.getPriority()).isEqualTo(100);
    }

    @Test void testDefaults() {
        assertThat(ImapClientService.DEFAULT_CONNECT_TIMEOUT_MS).isEqualTo(5000);
        // Parity with the socket branch's 30 s client readTimeout.
        assertThat(ImapClientService.DEFAULT_READ_TIMEOUT_MS).isEqualTo(30_000);
    }

    @Test void testDisconnectBeforeConnect() {
        var svc = ImapClientService.builder("localhost", 143).build();
        var ctx = new DefaultServiceContext(
            new SimpleServiceUser("test", "Test User", UserType.EXACT, Set.of()));
        assertThatCode(() -> svc.disconnect(ctx)).doesNotThrowAnyException();
    }

    @Test void testStatisticsBeforeProcessing() {
        var svc = ImapClientService.builder("localhost", 143).build();
        assertThat(svc.getStatistics().getInCount(ByteBuffer.class)).isEqualTo(0);
    }
}
