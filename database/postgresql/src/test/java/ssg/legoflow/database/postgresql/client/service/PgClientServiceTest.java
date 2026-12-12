package ssg.legoflow.database.postgresql.client.service;

import org.junit.jupiter.api.Test;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.user.ServiceUser;
import java.nio.ByteBuffer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Unit tests for the service-branch PostgreSQL client (enforce_dpdf
 * Phase 10): builder, lifecycle state, and the transport surface without
 * a network round trip. The bounded-failure behavior (a non-listening
 * server must fail the connect within the budget) is covered by the L3
 * E2E rig — the unit suite stays rig-free (modbus precedent).
 */
class PgClientServiceTest {

    private static DefaultServiceContext ctx() {
        return new DefaultServiceContext(ServiceUser.anonymous());
    }

    @Test
    void testBuilderBasic() {
        var svc = PgClientService.builder("127.0.0.1", 5432)
                .username("test").password("pw").database("db")
                .name("my-pg-client").priority(75)
                .build();
        assertThat(svc.getDescriptor().name()).isEqualTo("my-pg-client");
        assertThat(svc.getDescriptor().priority()).isEqualTo(75);
    }

    @Test
    void testBuilderDefaults() {
        var svc = PgClientService.builder("127.0.0.1", 5432).build();
        assertThat(svc.getDescriptor().dependencies()).isEmpty();
        assertThat(PgClientService.DEFAULT_CONNECT_TIMEOUT_MS).isEqualTo(5000);
        // Parity with the socket branch's 60 s SO_TIMEOUT / adapter cap.
        assertThat(PgClientService.DEFAULT_READ_TIMEOUT_MS).isEqualTo(60_000);
    }

    @Test
    void testInitialState() {
        var svc = PgClientService.builder("127.0.0.1", 5432).build();
        assertThat(svc.isConnected()).isFalse();
        assertThat(svc.client()).isNull();
        assertThat(svc.getTransport()).isNull();
    }

    @Test
    void testCreateChannelHandlerIdempotent() {
        var svc = PgClientService.builder("127.0.0.1", 5432).build();
        ChannelHandler handler = svc.createChannelHandler();
        assertThat(handler).isInstanceOf(PgClientChannelHandler.class);
        assertThat(svc.createChannelHandler()).isSameAs(handler);
    }

    @Test
    void testDisconnectBeforeConnect() {
        var svc = PgClientService.builder("127.0.0.1", 5432).build();
        assertThatCode(() -> svc.disconnect(ctx())).doesNotThrowAnyException();
    }

    @Test
    void testStatisticsBeforeProcessing() {
        var svc = PgClientService.builder("127.0.0.1", 5432).build();
        assertThat(svc.getStatistics().getInCount(ByteBuffer.class)).isEqualTo(0);
    }

    @Test
    void testDescriptorDescription() {
        var svc = PgClientService.builder("127.0.0.1", 5432).build();
        assertThat(svc.getDescriptor().description()).isEqualTo("PostgreSQL Client Service");
    }
}
