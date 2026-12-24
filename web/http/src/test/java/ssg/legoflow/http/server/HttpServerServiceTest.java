package ssg.legoflow.http.server;

import ssg.legoflow.http.core.HttpRequestHandler;
import ssg.legoflow.http.core.HttpResponse;
import ssg.legoflow.http.core.HttpStatus;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.user.ServiceUser;
import org.junit.jupiter.api.Test;
import java.time.Duration;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for the HTTP server service: builder wiring, descriptor
 * fields, and the bounded-failure contract (a connect without a channel
 * manager fails fast with a clear error instead of hanging or
 * null-referencing deep in the rig).
 *
 * @since 0.3.0
 */
class HttpServerServiceTest {

    private static final HttpRequestHandler noop = (ctx, request) ->
            HttpResponse.of(HttpStatus.OK, "ok");

    @Test
    void testBuilderDefaults() {
        var server = HttpServerService.builder("127.0.0.1", 0, noop).build();

        assertThat(server.getDescriptor().name()).isEqualTo("http-server");
        assertThat(server.getPriority()).isEqualTo(100);
        assertThat(server.getDependencies()).isEmpty();
        assertThat(server.readTimeout()).isEqualTo(
                Duration.ofMillis(HttpServerService.DEFAULT_READ_TIMEOUT_MS));
        assertThat(server.port()).isEqualTo(-1);
        assertThat(server.boundAddress()).isNull();
        assertThat(server.getRequestCount()).isZero();
    }

    @Test
    void testBuilderOverrides() {
        var server = HttpServerService.builder("127.0.0.1", 8090, noop)
                .name("custom")
                .priority(7)
                .dependencies("dep-a")
                .timeout(Duration.ofSeconds(5))
                .build();

        assertThat(server.getDescriptor().name()).isEqualTo("custom");
        assertThat(server.getPriority()).isEqualTo(7);
        assertThat(server.getDependencies()).containsExactly("dep-a");
        assertThat(server.readTimeout()).isEqualTo(Duration.ofSeconds(5));
        assertThat(server.getRequestHandler()).isSameAs(noop);
    }

    @Test
    void testConnectWithoutChannelManagerFailsBounded() {
        var ctx = new DefaultServiceContext(ServiceUser.anonymous());
        var server = HttpServerService.builder("127.0.0.1", 0, noop)
                .name("no-manager")
                .build();

        assertThatThrownBy(() -> server.connect(ctx))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ChannelManager not configured");
    }

    @Test
    void testCreateChannelHandlerBeforeConnectThrows() {
        var server = HttpServerService.builder("127.0.0.1", 0, noop).build();

        assertThatThrownBy(server::createChannelHandler)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("connect() has not been called");
    }
}
