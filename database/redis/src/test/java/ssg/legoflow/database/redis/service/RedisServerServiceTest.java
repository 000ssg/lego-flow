package ssg.legoflow.database.redis.service;

import org.junit.jupiter.api.Test;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.user.ServiceUser;
import java.nio.ByteBuffer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for the service-branch Redis server (enforce_dpdf
 * Phase 11): builder, lifecycle state, and the session surface without
 * a network round trip. The shared server core (databases, registry,
 * pub/sub) exists from build time — the bind happens in doConnect, and
 * the manager's selector accepts, so the service owns no acceptor loop.
 */
class RedisServerServiceTest {

    private static DefaultServiceContext ctx() {
        return new DefaultServiceContext(ServiceUser.anonymous());
    }

    @Test
    void testBuilderBasic() {
        var svc = RedisServerService.builder("127.0.0.1", 0)
                .name("my-redis-server").priority(75)
                .build();
        assertThat(svc.getDescriptor().name()).isEqualTo("my-redis-server");
        assertThat(svc.getDescriptor().priority()).isEqualTo(75);
    }

    @Test
    void testBuilderDefaults() {
        var svc = RedisServerService.builder("127.0.0.1", 0).build();
        assertThat(svc.getDescriptor().dependencies()).isEmpty();
        // Parity with the socket branch's 600 s session SO_TIMEOUT.
        assertThat(RedisServerService.DEFAULT_SESSION_READ_WAIT_MS).isEqualTo(600_000);
    }

    @Test
    void testInitialState() {
        var svc = RedisServerService.builder("127.0.0.1", 0).build();
        assertThat(svc.isConnected()).isFalse();
        assertThat(svc.sessions()).isEmpty();
        assertThat(svc.clients()).isEmpty();
        // The shared server core (databases/registry/pub-sub) exists from
        // build time — it is a state container, not a listener.
        assertThat(svc.server()).isNotNull();
    }

    @Test
    void testLocalPortBeforeConnectThrows() {
        var svc = RedisServerService.builder("127.0.0.1", 0).build();
        assertThatThrownBy(svc::localPort)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not connected");
    }

    @Test
    void testCreateChannelHandlerIdempotent() {
        var svc = RedisServerService.builder("127.0.0.1", 0).build();
        ChannelHandler handler = svc.createChannelHandler();
        assertThat(handler).isInstanceOf(RedisServerChannelHandler.class);
        assertThat(svc.createChannelHandler()).isSameAs(handler);
    }

    @Test
    void testDisconnectBeforeConnect() {
        var svc = RedisServerService.builder("127.0.0.1", 0).build();
        assertThatCode(() -> svc.disconnect(ctx())).doesNotThrowAnyException();
    }

    @Test
    void testStatisticsBeforeProcessing() {
        var svc = RedisServerService.builder("127.0.0.1", 0).build();
        assertThat(svc.getStatistics().getInCount(ByteBuffer.class)).isEqualTo(0);
    }

    @Test
    void testDescriptorDescription() {
        var svc = RedisServerService.builder("127.0.0.1", 0).build();
        assertThat(svc.getDescriptor().description()).isEqualTo("Redis Server Service");
    }
}
