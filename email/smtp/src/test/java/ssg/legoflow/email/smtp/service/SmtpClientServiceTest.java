package ssg.legoflow.email.smtp.service;

import org.junit.jupiter.api.Test;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.user.ServiceUser;
import java.nio.ByteBuffer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Unit tests for the service-branch SMTP client (enforce_dpdf
 * Phase 12): builder, lifecycle state, and the transport surface without
 * a network round trip. The pre-Phase-12 stub API (fake
 * {@code Consumer<SmtpSendResult>} callback, the hardcoded-mail inbound
 * path) is replaced by the real channel datapath — the bounded connect
 * failure is covered by the L3 E2E rig, so the unit suite stays
 * rig-free (modbus/mysql/pg/redis precedent).
 */
class SmtpClientServiceTest {

    private static DefaultServiceContext ctx() {
        return new DefaultServiceContext(ServiceUser.anonymous());
    }

    @Test
    void testBuilderBasic() {
        var svc = SmtpClientService.builder("127.0.0.1", 25)
                .auth("user", "pass")
                .authMechanism("PLAIN")
                .localHostname("mailhost")
                .name("my-smtp-client").priority(75)
                .build();
        assertThat(svc.getDescriptor().name()).isEqualTo("my-smtp-client");
        assertThat(svc.getDescriptor().priority()).isEqualTo(75);
    }

    @Test
    void testBuilderDefaults() {
        var svc = SmtpClientService.builder("127.0.0.1", 25).build();
        assertThat(svc.getDescriptor().dependencies()).isEmpty();
        assertThat(SmtpClientService.DEFAULT_CONNECT_TIMEOUT_MS).isEqualTo(5000);
        // Parity with the socket branch's 60 s SO_TIMEOUT / adapter cap.
        assertThat(SmtpClientService.DEFAULT_READ_TIMEOUT_MS).isEqualTo(60_000);
    }

    @Test
    void testInitialState() {
        var svc = SmtpClientService.builder("127.0.0.1", 25).build();
        assertThat(svc.isConnected()).isFalse();
        assertThat(svc.client()).isNull();
        assertThat(svc.getTransport()).isNull();
    }

    @Test
    void testCreateChannelHandlerIdempotent() {
        var svc = SmtpClientService.builder("127.0.0.1", 25).build();
        ChannelHandler handler = svc.createChannelHandler();
        assertThat(handler).isInstanceOf(SmtpClientChannelHandler.class);
        assertThat(svc.createChannelHandler()).isSameAs(handler);
    }

    @Test
    void testDisconnectBeforeConnect() {
        var svc = SmtpClientService.builder("127.0.0.1", 25).build();
        assertThatCode(() -> svc.disconnect(ctx())).doesNotThrowAnyException();
    }

    @Test
    void testStatisticsBeforeProcessing() {
        var svc = SmtpClientService.builder("127.0.0.1", 25).build();
        assertThat(svc.getStatistics().getInCount(ByteBuffer.class)).isEqualTo(0);
    }

    @Test
    void testDescriptorDescription() {
        var svc = SmtpClientService.builder("127.0.0.1", 25).build();
        assertThat(svc.getDescriptor().description()).isEqualTo("SMTP Client Service");
    }
}
