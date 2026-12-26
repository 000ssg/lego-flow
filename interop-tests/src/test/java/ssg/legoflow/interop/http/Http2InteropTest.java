package ssg.legoflow.interop.http;

import org.junit.jupiter.api.*;
import ssg.legoflow.http.core.HttpMethod;
import ssg.legoflow.http.core.HttpRequest;
import ssg.legoflow.http.core.HttpResponse;
import ssg.legoflow.http.core.HttpStatus;
import ssg.legoflow.http2.client.Http2ClientService;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Interoperability test: the Lego Flow HTTP/2 <b>service branch</b>
 * ({@code Http2ClientService} — the manager-driven channel datapath,
 * the persistent multiplexed connection, the shared {@code Http2Client}
 * frame construction and the streaming {@code Http2FrameCodec}) in the
 * CLIENT role against the reference server <b>caddy</b> (caddy:2, the
 * {@code ["h1","h2c"]} protocols — cleartext prior-knowledge HTTP/2,
 * RFC 9113 §8.3).
 *
 * <p>Pinned behaviors (each exercised against the REAL socket):
 * <ul>
 * <li><b>Full h2c exchange</b> — the 24-byte client preface + first
 *     SETTINGS, the server's SETTINGS (auto-ACKed), HPACK request
 *     headers, the 200 response headers + body, over loopback TCP.</li>
 * <li><b>HPACK new-name round trip, both directions</b> — a custom
 *     request header (not in the 61-entry static table) is encoded by
 *     lego, DECODED by Caddy (the Caddyfile {@code /probe} route echoes
 *     it back as the {@code X-Echo-Probe} response header), and that
 *     response header (also a new name) is DECODED by lego. This is the
 *     exact wire path of the GOAWAY-9 (compression error) class of
 *     defect: a malformed incremental new-name literal is a
 *     connection-level fatal in both decoders.</li>
 * <li><b>Multi-DATA-frame request body</b> — a 64 KiB POST body spans
 *     4× the 16 KiB max frame size and must be accepted by Caddy's
 *     flow control + framing.</li>
 * <li><b>Multi-DATA-frame response body</b> — the 60 KiB {@code /large}
 *     file body is reassembled across DATA frames exactly.</li>
 * <li><b>Persistent multiplexed connection</b> — several sequential
 *     requests ride ONE connection (the deliberate HTTP/2 divergence
 *     from the HTTP/1.1 service client's per-exchange connection).</li>
 * </ul>
 *
 * <p><b>Load-tolerance budgets</b>: the service client rides the 90 s
 * per-read-slice budget (the D-38/D-39 scale — caddy answers in
 * milliseconds; the lego machinery + this job's load is the risk, and a
 * quiet slice is normal on a live multiplexed connection). The
 * readiness poll is a plain 30 s curl budget (the Docker service of
 * this compose group must answer before the suite starts).
 *
 * @since 0.3.0
 */
@Tag("interop-web")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class Http2InteropTest {

    private static final String CADDY_HOST =
            System.getProperty("interop.caddy.host", "localhost");
    private static final int CADDY_PORT =
            Integer.getInteger("interop.caddy.port", 8443);

    private static final String PROBE_VALUE = "lego-h2c-interop";

    private DefaultServiceContext ctx;
    private SelectableChannelManager manager;
    private Http2ClientService client;

    @BeforeAll
    void setUp() throws Exception {
        // readiness: the caddy service of this compose group must answer
        boolean ready = false;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        String last = "not reached";
        while (System.nanoTime() < deadline) {
            try {
                var proc = new ProcessBuilder(
                        "curl", "-s", "--max-time", "5",
                        "http://" + CADDY_HOST + ":" + CADDY_PORT + "/hello")
                        .redirectErrorStream(true).start();
                String body = readAll(proc.getInputStream());
                if (proc.waitFor(10, TimeUnit.SECONDS) && body.contains("Hello, HTTP/2!")) {
                    ready = true;
                    break;
                }
                last = "unhealthy: " + body;
            } catch (IOException e) {
                last = "unreachable: " + e.getMessage();
            }
            Thread.sleep(500);
        }
        if (!ready) {
            throw new AssertionError("caddy h2c origin not ready on " + CADDY_HOST + ":"
                    + CADDY_PORT + " within 30 s (" + last + "). Start it with: "
                    + "docker compose -f interop-tests/docker-compose.web.yml up -d");
        }

        // The manager-driven rig: one selector loop drives the service
        // client of this test (the client is the only lego role here —
        // caddy plays the server).
        ctx = new DefaultServiceContext(ServiceUser.anonymous());
        manager = new SelectableChannelManager(ctx, 8192, 50);
        ctx.setAttribute("channelManager", manager);
        manager.startEventLoop();

        client = Http2ClientService.builder(CADDY_HOST, CADDY_PORT)
                .name("interop-http2-client")
                .build();
        client.connect(ctx);
    }

    @AfterAll
    void tearDown() {
        if (client != null) {
            try { client.disconnect(ctx); } catch (Exception ignored) {}
        }
        if (manager != null) {
            manager.stopEventLoop();
            manager.close();
        }
    }

    @Test
    void testGetHelloReturns200WithBody() throws Exception {
        var response = client.send(HttpRequest.of(HttpMethod.GET, "/hello"));

        assertThat(response.getStatus()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBodyAsString()).isEqualTo("Hello, HTTP/2!");
    }

    @Test
    void testCustomRequestHeaderRoundTripsBothDirections() throws Exception {
        // X-Interop-Probe is NOT in the HPACK static table: lego must
        // encode it as a new-name literal, Caddy must decode it, and
        // Caddy's echoed X-Echo-Probe response header (also a new name)
        // must decode in lego — the full HPACK encode/decode pair over
        // the real wire.
        var request = HttpRequest.of(HttpMethod.GET, "/probe");
        request.getHeaders().set("X-Interop-Probe", PROBE_VALUE);

        var response = client.send(request);

        assertThat(response.getStatus()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBodyAsString()).isEqualTo("probe ok");
        assertThat(response.getHeaders().get("X-Echo-Probe")).isEqualTo(PROBE_VALUE);
    }

    @Test
    void testPostBodySpansMultipleDataFrames() throws Exception {
        // 64 KiB body = 4× the 16 KiB default max frame size: the
        // request body must be split across DATA frames and ACCEPTED by
        // Caddy's framing + flow control (a rejected/lost frame would
        // RST the stream and the send would fail).
        var request = HttpRequest.of(HttpMethod.POST, "/hello");
        request.setBody(ByteBuffer.wrap("p".repeat(64 * 1024).getBytes(StandardCharsets.UTF_8)));

        var response = client.send(request);

        assertThat(response.getStatus()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBodyAsString()).isEqualTo("Hello, HTTP/2!");
    }

    @Test
    void testLargeResponseBodyReassemblesExactly() throws Exception {
        // The 60 KiB /large file body spans multiple DATA frames on the
        // response leg and must reassemble byte-exact.
        var response = client.send(HttpRequest.of(HttpMethod.GET, "/large"));

        assertThat(response.getStatus()).isEqualTo(HttpStatus.OK);
        String body = response.getBodyAsString();
        assertThat(body).hasSize(61440);
        assertThat(body).startsWith("LEGOFLOW-H2C-LARGE-BODY-LINE-00000|");
        // the fixture ends with the final line's 24 x's + a trailing \n
        assertThat(body).endsWith(
                "LEGOFLOW-H2C-LARGE-BODY-LINE-01023|" + "x".repeat(24) + "\n");
        var lines = body.split("\n");
        assertThat(lines).hasSize(1024);
        for (int i = 0; i < 1024; i++) {
            assertThat(lines[i]).isEqualTo(
                    "LEGOFLOW-H2C-LARGE-BODY-LINE-" + String.format("%05d", i) + "|" + "x".repeat(24));
        }
    }

    @Test
    void testSequentialRequestsReuseThePersistentConnection() throws Exception {
        // The HTTP/2 divergence from HTTP/1.1: one connection, several
        // sequential exchanges. A per-exchange connection design would
        // also pass this (from the client's view), so the in-module E2E
        // pins the one-connection invariant — here we pin that reuse
        // WORKS against a real server (no stale-connection re-handshake,
        // no per-request preface re-send that would trip Caddy).
        for (int i = 0; i < 3; i++) {
            var response = client.send(HttpRequest.of(HttpMethod.GET, "/hello"));
            assertThat(response.getStatus()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBodyAsString()).isEqualTo("Hello, HTTP/2!");
        }
    }

    private static String readAll(InputStream in) throws IOException {
        var out = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
        return out.toString(StandardCharsets.UTF_8);
    }
}
