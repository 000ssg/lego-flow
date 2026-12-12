package ssg.legoflow.coap.demo;

import ssg.legoflow.coap.client.CoapClient;
import ssg.legoflow.coap.client.CoapClientConfig;
import ssg.legoflow.coap.client.CoapResponse;
import ssg.legoflow.coap.protocol.CoapCode;
import ssg.legoflow.coap.protocol.ContentFormat;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import static org.assertj.core.api.Assertions.assertThat;
/**
 * Tests for {@link SimpleServerDemo}.
 *
 * @since 0.1.0
 */
class SimpleServerDemoTest {

    /** Use ephemeral port (0) to avoid port conflicts under parallel test execution. */
    private static final int PORT = 0;
    private SimpleServerDemo demo;
    private CoapClient client;

    @BeforeEach
    void setUp() throws IOException {
        demo = new SimpleServerDemo(PORT);
        demo.start();
        // Loopback-tuned retransmission profile: the RFC 7252 public-network
        // defaults (2s ack timeout, ~62s total budget) hang the whole request
        // when the UDP receive thread is starved under full-suite load.
        // 500ms x 3 retransmits keeps a 7.5s budget while staying far above
        // the loopback RTT (see demos/CLAUDE.md "Flaky tests").
        client = new CoapClient(
                new CoapClientConfig("localhost", demo.server().getPort(), 500, 3, 512));
    }

    /** A CoAP request that may fail with {@link IOException}. */
    @FunctionalInterface
    private interface CoapRequest {
        CoapResponse execute() throws IOException;
    }

    /**
     * Retries a CoAP request a few times. Under full-suite load the loopback
     * receive thread can be briefly starved (documented CoAP timing flake),
     * so a single transient failure should not fail the demo. Same retry
     * pattern as {@code AmqpServiceIntegrationTest}.
     *
     * @param request the request to execute
     * @return the response
     * @throws IOException if all attempts fail
     */
    private CoapResponse withRetry(CoapRequest request) throws IOException {
        IOException last = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                return request.execute();
            } catch (IOException e) {
                last = e;
                if (attempt < 3) {
                    System.out.println("CoAP request failed (attempt " + attempt
                            + "): " + e.getMessage() + ", retrying...");
                    try {
                        Thread.sleep(1000);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
        throw last;
    }

    @AfterEach
    void tearDown() {
        if (client != null) client.close();
        if (demo != null) demo.stop();
    }

    @Test
    void testGetTemperature() throws IOException {
        var response = withRetry(() -> client.get("/sensors/temperature"));

        assertThat(response.isSuccess()).isTrue();
        assertThat(response.getPayloadString()).isEqualTo("22.5");
    }

    @Test
    void testGetHumidity() throws IOException {
        var response = withRetry(() -> client.get("/sensors/humidity"));

        assertThat(response.isSuccess()).isTrue();
        assertThat(response.getPayloadString()).isEqualTo("65");
    }

    @Test
    void testPutTemperature() throws IOException {
        var response = withRetry(() -> client.put("/sensors/temperature",
                "25.0".getBytes(StandardCharsets.UTF_8),
                ContentFormat.TEXT_PLAIN.value()));

        assertThat(response.code()).isEqualTo(CoapCode.CHANGED);

        // Verify updated
        var getResponse = withRetry(() -> client.get("/sensors/temperature"));
        assertThat(getResponse.getPayloadString()).isEqualTo("25.0");
    }

    @Test
    void testPutHumidity() throws IOException {
        var response = withRetry(() -> client.put("/sensors/humidity",
                "70".getBytes(StandardCharsets.UTF_8),
                ContentFormat.TEXT_PLAIN.value()));

        assertThat(response.code()).isEqualTo(CoapCode.CHANGED);
    }

    @Test
    void testServerHasResources() {
        assertThat(demo.server().getResource("/sensors/temperature")).isNotNull();
        assertThat(demo.server().getResource("/sensors/humidity")).isNotNull();
    }
}
