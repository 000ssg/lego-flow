package ssg.legoflow.email.imap.service;

import org.junit.jupiter.api.Test;
import ssg.legoflow.email.imap.server.InMemoryMailStore;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.ServiceDescriptor;
import ssg.legoflow.service.user.SimpleServiceUser;
import ssg.legoflow.service.user.UserType;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Set;
import static org.assertj.core.api.Assertions.*;

/**
 * Unit suite for the service-branch IMAP server (enforce_dpdf Phase 13):
 * builder surface (mail store REQUIRED at build — the stub's hidden
 * InMemoryMailStore is gone), the shared core exposed from build time,
 * state before connect, handler creation. The datapath behavior is
 * covered by {@code ImapServiceBranchE2ETest} (the manager rig).
 */
class ImapServerServiceTest {

    private static InMemoryMailStore store() {
        return new InMemoryMailStore().addUser("testuser", "testpass");
    }

    @Test void testBuilderBasic() {
        var svc = ImapServerService.builder("localhost", 143, store())
            .name("my-imap-server").priority(50).dependencies("network").build();
        ServiceDescriptor desc = svc.getDescriptor();
        assertThat(desc.name()).isEqualTo("my-imap-server");
        assertThat(desc.priority()).isEqualTo(50);
        assertThat(desc.dependencies()).contains("network");
    }

    @Test void testMailStoreRequiredAtBuild() {
        assertThatThrownBy(() -> ImapServerService.builder("localhost", 143, null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test void testInitialState() {
        var svc = ImapServerService.builder("localhost", 143, store()).build();
        assertThat(svc.isConnected()).isFalse();
    }

    @Test void testServerCoreAvailableFromBuildTime() {
        // The shared core is a state container created at build time —
        // the bind happens in connect, the acceptor is never started on
        // this branch (the manager's selector accepts).
        var svc = ImapServerService.builder("localhost", 0, store()).build();
        assertThat(svc.server()).isNotNull();
        assertThat(svc.server().isRunning()).isFalse();
    }

    @Test void testLocalPortBeforeConnectThrows() {
        var svc = ImapServerService.builder("localhost", 143, store()).build();
        assertThatThrownBy(svc::localPort).isInstanceOf(IllegalStateException.class);
    }

    @Test void testStatisticsTracking() {
        var svc = ImapServerService.builder("localhost", 143, store()).build();
        assertThat(svc.getStatistics()).isNotNull();
    }

    @Test void testChannelHandlerCreation() {
        var svc = ImapServerService.builder("localhost", 143, store()).build();
        var handler = (ImapServerChannelHandler) svc.createChannelHandler();
        assertThat(handler).isNotNull();
        assertThat(handler.getServer()).isSameAs(svc.server());
        assertThat(svc.createChannelHandler()).isSameAs(handler);
    }

    @Test void testServiceDependencies() {
        var svc = ImapServerService.builder("localhost", 143, store())
            .dependencies("network", "mail-store").build();
        assertThat(svc.getDependencies()).containsExactlyInAnyOrder("network", "mail-store");
    }

    @Test void testPriorityDefault() {
        var svc = ImapServerService.builder("localhost", 143, store()).build();
        assertThat(svc.getPriority()).isEqualTo(100);
    }

    @Test void testSessionReadWaitDefaultParity() {
        // The default session silence bound is the socket branch's
        // ImapServer.SESSION_SO_TIMEOUT_MS (600 s).
        assertThat(ImapServerService.DEFAULT_SESSION_READ_WAIT_MS).isEqualTo(600_000);
    }

    @Test void testDisconnectBeforeConnect() {
        var svc = ImapServerService.builder("localhost", 143, store()).build();
        var ctx = new DefaultServiceContext(
            new SimpleServiceUser("test", "Test User", UserType.EXACT, Set.of()));
        assertThatCode(() -> svc.disconnect(ctx)).doesNotThrowAnyException();
    }

    @Test void testStatisticsBeforeProcessing() {
        var svc = ImapServerService.builder("localhost", 143, store()).build();
        assertThat(svc.getStatistics().getInCount(ByteBuffer.class)).isEqualTo(0);
    }
}
