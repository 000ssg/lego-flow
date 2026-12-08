package ssg.legoflow.email.smtp.service;

import ssg.legoflow.email.smtp.server.InMemoryMessageStore;
import org.junit.jupiter.api.Test;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.user.ServiceUser;
import java.nio.ByteBuffer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for the service-branch SMTP server (enforce_dpdf
 * Phase 12): builder, lifecycle state, and the session surface without
 * a network round trip. The shared server core (handler, message store,
 * relay config) exists from build time — the bind happens in doConnect,
 * and the manager's selector accepts, so the service owns no acceptor
 * loop.
 */
class SmtpServerServiceTest {

    private static DefaultServiceContext ctx() {
        return new DefaultServiceContext(ServiceUser.anonymous());
    }

    @Test
    void testBuilderBasic() {
        var svc = SmtpServerService.builder("127.0.0.1", 0, new InMemoryMessageStore())
                .name("my-smtp-server").priority(75)
                .build();
        assertThat(svc.getDescriptor().name()).isEqualTo("my-smtp-server");
        assertThat(svc.getDescriptor().priority()).isEqualTo(75);
    }

    @Test
    void testBuilderDefaults() {
        var svc = SmtpServerService.builder("127.0.0.1", 0, new InMemoryMessageStore()).build();
        assertThat(svc.getDescriptor().dependencies()).isEmpty();
        // Parity with the socket branch's 600 s session SO_TIMEOUT.
        assertThat(SmtpServerService.DEFAULT_SESSION_READ_WAIT_MS).isEqualTo(600_000);
    }

    @Test
    void testBuildRequiresMessageStore() {
        // The core's serve seam refuses to run without a store — the
        // builder fails fast at build time instead of at the first
        // connection.
        assertThatThrownBy(() -> SmtpServerService.builder("127.0.0.1", 0, null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void testInitialState() {
        var svc = SmtpServerService.builder("127.0.0.1", 0, new InMemoryMessageStore()).build();
        assertThat(svc.isConnected()).isFalse();
        assertThat(svc.sessions()).isEmpty();
        assertThat(svc.clients()).isEmpty();
        // The shared server core exists from build time — it is a state
        // container, not a listener.
        assertThat(svc.server()).isNotNull();
    }

    @Test
    void testLocalPortBeforeConnectThrows() {
        var svc = SmtpServerService.builder("127.0.0.1", 0, new InMemoryMessageStore()).build();
        assertThatThrownBy(svc::localPort)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not connected");
    }

    @Test
    void testCreateChannelHandlerIdempotent() {
        var svc = SmtpServerService.builder("127.0.0.1", 0, new InMemoryMessageStore()).build();
        ChannelHandler handler = svc.createChannelHandler();
        assertThat(handler).isInstanceOf(SmtpServerChannelHandler.class);
        assertThat(svc.createChannelHandler()).isSameAs(handler);
    }

    @Test
    void testDisconnectBeforeConnect() {
        var svc = SmtpServerService.builder("127.0.0.1", 0, new InMemoryMessageStore()).build();
        assertThatCode(() -> svc.disconnect(ctx())).doesNotThrowAnyException();
    }

    @Test
    void testStatisticsBeforeProcessing() {
        var svc = SmtpServerService.builder("127.0.0.1", 0, new InMemoryMessageStore()).build();
        assertThat(svc.getStatistics().getInCount(ByteBuffer.class)).isEqualTo(0);
    }

    @Test
    void testDescriptorDescription() {
        var svc = SmtpServerService.builder("127.0.0.1", 0, new InMemoryMessageStore()).build();
        assertThat(svc.getDescriptor().description()).isEqualTo("SMTP Server Service");
    }
}
