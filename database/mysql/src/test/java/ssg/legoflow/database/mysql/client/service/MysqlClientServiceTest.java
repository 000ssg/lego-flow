package ssg.legoflow.database.mysql.client.service;

import org.junit.jupiter.api.Test;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.user.ServiceUser;
import java.nio.ByteBuffer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Unit tests for the service-branch MySQL client (enforce_dpdf Phase 9):
 * builder, lifecycle state, and the transport surface without a network
 * round trip. The bounded-failure behavior (a non-listening server must
 * fail the connect within the budget) is covered by the L3 E2E rig —
 * the unit suite stays rig-free (modbus precedent).
 */
class MysqlClientServiceTest {

    private static DefaultServiceContext ctx() {
        return new DefaultServiceContext(ServiceUser.anonymous());
    }

    @Test
    void testBuilderBasic() {
        var svc = MysqlClientService.builder("127.0.0.1", 3306)
                .username("test").password("pw").database("db")
                .name("my-mysql-client").priority(75)
                .build();
        assertThat(svc.getDescriptor().name()).isEqualTo("my-mysql-client");
        assertThat(svc.getDescriptor().priority()).isEqualTo(75);
    }

    @Test
    void testBuilderDefaults() {
        var svc = MysqlClientService.builder("127.0.0.1", 3306).build();
        assertThat(svc.getDescriptor().dependencies()).isEmpty();
        assertThat(MysqlClientService.DEFAULT_CONNECT_TIMEOUT_MS).isEqualTo(5000);
        // Parity with the socket branch's 60 s SO_TIMEOUT / adapter cap.
        assertThat(MysqlClientService.DEFAULT_READ_TIMEOUT_MS).isEqualTo(60_000);
    }

    @Test
    void testInitialState() {
        var svc = MysqlClientService.builder("127.0.0.1", 3306).build();
        assertThat(svc.isConnected()).isFalse();
        assertThat(svc.client()).isNull();
        assertThat(svc.getTransport()).isNull();
    }

    @Test
    void testCreateChannelHandlerIdempotent() {
        var svc = MysqlClientService.builder("127.0.0.1", 3306).build();
        ChannelHandler handler = svc.createChannelHandler();
        assertThat(handler).isInstanceOf(MysqlClientChannelHandler.class);
        assertThat(svc.createChannelHandler()).isSameAs(handler);
    }

    @Test
    void testDisconnectBeforeConnect() {
        var svc = MysqlClientService.builder("127.0.0.1", 3306).build();
        assertThatCode(() -> svc.disconnect(ctx())).doesNotThrowAnyException();
    }

    @Test
    void testStatisticsBeforeProcessing() {
        var svc = MysqlClientService.builder("127.0.0.1", 3306).build();
        assertThat(svc.getStatistics().getInCount(ByteBuffer.class)).isEqualTo(0);
    }

    @Test
    void testDescriptorDescription() {
        var svc = MysqlClientService.builder("127.0.0.1", 3306).build();
        assertThat(svc.getDescriptor().description()).isEqualTo("MySQL Client Service");
    }
}
