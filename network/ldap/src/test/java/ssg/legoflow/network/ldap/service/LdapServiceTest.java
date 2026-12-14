package ssg.legoflow.network.ldap.service;

import org.junit.jupiter.api.Test;
import ssg.legoflow.network.ldap.server.InMemoryDirectoryBackend;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.ServiceDescriptor;
import ssg.legoflow.service.user.SimpleServiceUser;
import ssg.legoflow.service.user.UserType;
import java.nio.ByteBuffer;
import java.util.Set;
import static org.assertj.core.api.Assertions.*;

/**
 * Unit tests for the service-branch {@link LdapService} (enforce_dpdf
 * Phase 5): builder/lifecycle surface. The connected behaviour is
 * covered by {@link LdapServiceBranchE2ETest}.
 */
class LdapServiceTest {

    @Test void testBuilderBasic() {
        var backend = new InMemoryDirectoryBackend();
        var svc = LdapService.builder("localhost", 389)
            .name("my-ldap").priority(50).dependencies("network").backend(backend).build();
        ServiceDescriptor desc = svc.getDescriptor();
        assertThat(desc.name()).isEqualTo("my-ldap");
        assertThat(desc.priority()).isEqualTo(50);
        assertThat(desc.dependencies()).contains("network");
        assertThat(svc.getBackend()).isSameAs(backend);
    }

    @Test void testInitialState() {
        var svc = LdapService.builder("localhost", 389).build();
        assertThat(svc.isConnected()).isFalse();
    }

    @Test void testLocalPortBeforeConnect() {
        var svc = LdapService.builder("localhost", 389).build();
        assertThatThrownBy(svc::localPort)
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("not connected");
    }

    @Test void testClientsBeforeConnect() {
        var svc = LdapService.builder("localhost", 389).build();
        assertThat(svc.clients()).isEmpty();
    }

    @Test void testDefaultBackendIsInMemory() {
        var svc = LdapService.builder("localhost", 389).build();
        assertThat(svc.getBackend()).isInstanceOf(InMemoryDirectoryBackend.class);
    }

    @Test void testStatisticsTracking() {
        var svc = LdapService.builder("localhost", 389).build();
        assertThat(svc.getStatistics()).isNotNull();
    }

    @Test void testChannelHandlerCreation() {
        var svc = LdapService.builder("localhost", 389).build();
        var handler = svc.createChannelHandler();
        assertThat(handler).isInstanceOf(LdapServerServiceHandler.class);
        // idempotent
        assertThat(svc.createChannelHandler()).isSameAs(handler);
    }

    @Test void testServiceDependencies() {
        var svc = LdapService.builder("localhost", 389)
            .dependencies("network", "directory-backend").build();
        assertThat(svc.getDependencies()).containsExactlyInAnyOrder("network", "directory-backend");
    }

    @Test void testPriorityDefault() {
        var svc = LdapService.builder("localhost", 389).build();
        assertThat(svc.getPriority()).isEqualTo(100);
    }

    @Test void testDisconnectBeforeConnect() {
        var svc = LdapService.builder("localhost", 389).build();
        var ctx = new DefaultServiceContext(
            new SimpleServiceUser("test", "Test User", UserType.EXACT, Set.of()));
        assertThatCode(() -> svc.disconnect(ctx)).doesNotThrowAnyException();
    }

    @Test void testStatisticsBeforeProcessing() {
        var svc = LdapService.builder("localhost", 389).build();
        assertThat(svc.getStatistics().getInCount(ByteBuffer.class)).isEqualTo(0);
    }
}
