package ssg.legoflow.interop.http;

import org.junit.jupiter.api.*;
import ssg.legoflow.http.client.HttpClient;
import ssg.legoflow.http.config.ClientConfig;
import ssg.legoflow.http.config.StandardProfiles;
import ssg.legoflow.http.core.HttpHeaders;
import ssg.legoflow.http.core.HttpMethod;
import ssg.legoflow.http.core.HttpRequest;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;

/**
 * Interoperability test: the Lego Flow {@link HttpClient} — REAL socket
 * transport (the lego codec over TCP) — against the reference server
 * nginx.
 *
 * <p><b>Reference:</b> nginx 1.27 (origin, the group's service on 8080).
 * Every assertion is against what nginx puts on the wire: status,
 * headers, and exact bodies. Previously this test class exercised a
 * stub client that never touched a socket; it now proves the client
 * speaks HTTP/1.1 to a production server.</p>
 *
 * @since 0.2.0
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("interop-web")
class HttpInteropTest {

    private static final String NGINX_HOST = "127.0.0.1";
    private static final int NGINX_PORT = Integer.getInteger("interop.nginx.port", 8080);
    private static final java.time.Duration BUDGET = java.time.Duration.ofSeconds(30);

    private HttpClient client;

    @BeforeAll
    void connect() throws Exception {
        var config = new ClientConfig(StandardProfiles.clientMinimal());
        config.setConnectTimeout(java.time.Duration.ofSeconds(10));
        config.setReadTimeout(BUDGET);
        this.client = new HttpClient(config);

        // readiness: the nginx service of this compose group must answer
        long deadline = System.nanoTime() + BUDGET.toNanos();
        String last = "not reached";
        while (System.nanoTime() < deadline) {
            try {
                var proc = new ProcessBuilder(
                        "curl", "-s", "--max-time", "5",
                        "http://" + NGINX_HOST + ":" + NGINX_PORT + "/health")
                        .redirectErrorStream(true).start();
                String body = readAll(proc.getInputStream());
                if (proc.waitFor(10, TimeUnit.SECONDS) && body.contains("\"status\":\"ok\"")) {
                    return;
                }
                last = "unhealthy: " + body;
            } catch (IOException e) {
                last = "unreachable: " + e.getMessage();
            }
            Thread.sleep(500);
        }
        throw new AssertionError("nginx origin not ready on " + NGINX_HOST + ":"
                + NGINX_PORT + " within 30 s (" + last + "). Start it with: "
                + "docker compose -f interop-tests/docker-compose.web.yml up -d");
    }

    @AfterAll
    void disconnect() throws IOException {
        if (client != null) {
            client.close();
        }
    }

    @Test
    void testGetRequestReturns200WithBody() throws Exception {
        var response = client.send(NGINX_HOST, NGINX_PORT,
                HttpRequest.of(HttpMethod.GET, "/"));

        assertThat(response.getStatus().code()).isEqualTo(200);
        assertThat(response.getBodyAsString())
                .contains("Lego Flow Interop Test");
    }

    @Test
    void testJsonApiBodyAndContentTypePassThrough() throws Exception {
        var response = client.send(NGINX_HOST, NGINX_PORT,
                HttpRequest.of(HttpMethod.GET, "/api/data"));

        assertThat(response.getStatus().code()).isEqualTo(200);
        assertThat(response.getBodyAsString())
                .isEqualTo("{\"message\":\"Hello from nginx\",\"framework\":\"lego-flow-interop\"}");
        assertThat(response.getHeaders().get(HttpHeaders.CONTENT_TYPE))
                .isEqualTo("application/json");
    }

    @Test
    void testEchoEndpointSeesTheOriginFormTarget() throws Exception {
        // nginx /echo answers "$request_method $uri" — the client must
        // present the request in ORIGIN FORM with a correct Host header
        var response = client.send(NGINX_HOST, NGINX_PORT,
                HttpRequest.of(HttpMethod.GET, "/echo"));

        assertThat(response.getStatus().code()).isEqualTo(200);
        assertThat(response.getBodyAsString().trim()).isEqualTo("GET /echo");
    }

    @Test
    void testNotFoundIs404() throws Exception {
        var response = client.send(NGINX_HOST, NGINX_PORT,
                HttpRequest.of(HttpMethod.GET, "/definitely-not-here"));

        assertThat(response.getStatus().code()).isEqualTo(404);
    }

    @Test
    void testSendAsyncCompletesWithTheNginxResponse() throws Exception {
        var response = client.sendAsync(NGINX_HOST, NGINX_PORT,
                HttpRequest.of(HttpMethod.GET, "/health"))
                // the latch must outlast the client's own 30 s read budget
                // (the D-39 90 s-over-30 s shape)
                .get(90, TimeUnit.SECONDS);

        assertThat(response.getStatus().code()).isEqualTo(200);
        assertThat(response.getBodyAsString()).contains("\"status\":\"ok\"");
    }

    private static String readAll(InputStream in) throws IOException {
        var out = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
        return out.toString(java.nio.charset.StandardCharsets.UTF_8);
    }
}
