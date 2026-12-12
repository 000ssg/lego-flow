package ssg.legoflow.database.redis.service;

import org.junit.jupiter.api.Test;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.user.ServiceUser;
import java.nio.ByteBuffer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Unit tests for the service-branch Redis client (enforce_dpdf
 * Phase 11): builder, lifecycle state, and the transport surface without
 * a network round trip. The pre-Phase-11 stub API (fake
 * {@code Consumer<Object>} command callback, the data-discarding
 * outbound path) is replaced by the real channel datapath — the bounded
 * connect failure is covered by the L3 E2E rig, so the unit suite stays
 * rig-free (modbus/pg precedent).
 */
class RedisClientServiceTest {

    private static DefaultServiceContext ctx() {
        return new DefaultServiceContext(ServiceUser.anonymous());
    }

    @Test
    void testBuilderBasic() {
        var svc = RedisClientService.builder("127.0.0.1", 6379)
                .password("pw")
                .name("my-redis-client").priority(75)
                .build();
        assertThat(svc.getDescriptor().name()).isEqualTo("my-redis-client");
        assertThat(svc.getDescriptor().priority()).isEqualTo(75);
    }

    @Test
    void testBuilderDefaults() {
        var svc = RedisClientService.builder("127.0.0.1", 6379).build();
        assertThat(svc.getDescriptor().dependencies()).isEmpty();
        assertThat(RedisClientService.DEFAULT_CONNECT_TIMEOUT_MS).isEqualTo(5000);
        // Parity with the socket branch's 60 s SO_TIMEOUT / adapter cap.
        assertThat(RedisClientService.DEFAULT_READ_TIMEOUT_MS).isEqualTo(60_000);
    }

    @Test
    void testInitialState() {
        var svc = RedisClientService.builder("127.0.0.1", 6379).build();
        assertThat(svc.isConnected()).isFalse();
        assertThat(svc.client()).isNull();
        assertThat(svc.getTransport()).isNull();
    }

    @Test
    void testCreateChannelHandlerIdempotent() {
        var svc = RedisClientService.builder("127.0.0.1", 6379).build();
        ChannelHandler handler = svc.createChannelHandler();
        assertThat(handler).isInstanceOf(RedisClientChannelHandler.class);
        assertThat(svc.createChannelHandler()).isSameAs(handler);
    }

    @Test
    void testDisconnectBeforeConnect() {
        var svc = RedisClientService.builder("127.0.0.1", 6379).build();
        assertThatCode(() -> svc.disconnect(ctx())).doesNotThrowAnyException();
    }

    @Test
    void testStatisticsBeforeProcessing() {
        var svc = RedisClientService.builder("127.0.0.1", 6379).build();
        assertThat(svc.getStatistics().getInCount(ByteBuffer.class)).isEqualTo(0);
    }

    @Test
    void testDescriptorDescription() {
        var svc = RedisClientService.builder("127.0.0.1", 6379).build();
        assertThat(svc.getDescriptor().description()).isEqualTo("Redis Client Service");
    }
}
