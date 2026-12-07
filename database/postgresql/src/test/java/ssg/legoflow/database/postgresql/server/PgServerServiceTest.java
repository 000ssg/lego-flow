package ssg.legoflow.database.postgresql.server;

import org.junit.jupiter.api.Test;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.user.ServiceUser;
import java.nio.ByteBuffer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for the service-branch PostgreSQL server (enforce_dpdf
 * Phase 10): builder, lifecycle state, and the session surface without
 * a network round trip. The pre-Phase-10 stub API (fake {@code PgResult}
 * callback, port-only builder) is replaced by the real channel datapath —
 * the shared server core now exists from build time.
 */
class PgServerServiceTest {

    private static DefaultServiceContext ctx() {
        return new DefaultServiceContext(ServiceUser.anonymous());
    }

    @Test
    void testBuilderBasic() {
        var svc = PgServerService.builder("127.0.0.1", 0)
                .name("my-pg-server").priority(75)
                .build();
        assertThat(svc.getDescriptor().name()).isEqualTo("my-pg-server");
        assertThat(svc.getDescriptor().priority()).isEqualTo(75);
    }

    @Test
    void testBuilderDefaults() {
        var svc = PgServerService.builder("127.0.0.1", 0).build();
        assertThat(svc.getDescriptor().dependencies()).isEmpty();
        assertThat(PgServerService.DEFAULT_PORT).isEqualTo(5432);
        assertThat(PgServerService.DEFAULT_SESSION_READ_WAIT_MS).isEqualTo(600_000);
    }

    @Test
    void testInitialState() {
        var svc = PgServerService.builder("127.0.0.1", 0).build();
        assertThat(svc.isConnected()).isFalse();
        assertThat(svc.sessions()).isEmpty();
        assertThat(svc.clients()).isEmpty();
        // The shared server core (database/notifications/executor) exists
        // from build time — it is a state container, not a listener.
        assertThat(svc.server()).isNotNull();
    }

    @Test
    void testLocalPortBeforeConnectThrows() {
        var svc = PgServerService.builder("127.0.0.1", 0).build();
        assertThatThrownBy(svc::localPort)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not connected");
    }

    @Test
    void testCreateChannelHandlerIdempotent() {
        var svc = PgServerService.builder("127.0.0.1", 0).build();
        ChannelHandler handler = svc.createChannelHandler();
        assertThat(handler).isInstanceOf(PgServerChannelHandler.class);
        assertThat(svc.createChannelHandler()).isSameAs(handler);
    }

    @Test
    void testDisconnectBeforeConnect() {
        var svc = PgServerService.builder("127.0.0.1", 0).build();
        assertThatCode(() -> svc.disconnect(ctx())).doesNotThrowAnyException();
    }

    @Test
    void testStatisticsBeforeProcessing() {
        var svc = PgServerService.builder("127.0.0.1", 0).build();
        assertThat(svc.getStatistics().getInCount(ByteBuffer.class)).isEqualTo(0);
    }

    @Test
    void testDescriptorDescription() {
        var svc = PgServerService.builder("127.0.0.1", 0).build();
        assertThat(svc.getDescriptor().description()).isEqualTo("PostgreSQL Server Service");
    }
}
