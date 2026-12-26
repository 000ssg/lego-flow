package ssg.legoflow.http.client;

import ssg.legoflow.http.core.HttpMethod;
import ssg.legoflow.http.core.HttpRequest;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.user.ServiceUser;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for the HTTP client service: builder wiring, descriptor
 * fields, and the bounded-failure contract (a connect without a channel
 * manager fails fast with a clear error; a send before connect fails
 * fast instead of null-referencing).
 *
 * @since 0.3.0
 */
class HttpClientServiceTest {

    @Test
    void testBuilderDefaults() {
        var client = HttpClientService.builder("127.0.0.1", 8080).build();

        assertThat(client.getDescriptor().name()).isEqualTo("http-client");
        assertThat(client.getPriority()).isEqualTo(100);
        assertThat(client.getDependencies()).isEmpty();
        assertThat(client.getHost()).isEqualTo("127.0.0.1");
        assertThat(client.getPort()).isEqualTo(8080);
        assertThat(client.getConnectTimeoutMs()).isEqualTo(
                HttpClientService.DEFAULT_CONNECT_TIMEOUT_MS);
        assertThat(client.getReadTimeoutMs()).isEqualTo(
                HttpClientService.DEFAULT_READ_TIMEOUT_MS);
    }

    @Test
    void testBuilderOverrides() {
        var client = HttpClientService.builder("example.com", 8443)
                .name("custom")
                .priority(3)
                .dependencies("dep-a")
                .connectTimeout(1000)
                .readTimeout(5000)
                .build();

        assertThat(client.getDescriptor().name()).isEqualTo("custom");
        assertThat(client.getPriority()).isEqualTo(3);
        assertThat(client.getDependencies()).containsExactly("dep-a");
        assertThat(client.getConnectTimeoutMs()).isEqualTo(1000);
        assertThat(client.getReadTimeoutMs()).isEqualTo(5000);
    }

    @Test
    void testConnectWithoutChannelManagerFailsBounded() {
        var ctx = new DefaultServiceContext(ServiceUser.anonymous());
        var client = HttpClientService.builder("127.0.0.1", 8080)
                .name("no-manager")
                .build();

        assertThatThrownBy(() -> client.connect(ctx))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ChannelManager not configured");
    }

    @Test
    void testSendBeforeConnectThrows() {
        var client = HttpClientService.builder("127.0.0.1", 8080).build();

        assertThatThrownBy(() -> client.send(HttpRequest.of(HttpMethod.GET, "/")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("connect() has not been called");
    }
}
