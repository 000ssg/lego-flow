package ssg.legoflow.interop.http3;

import org.junit.jupiter.api.*;
import ssg.legoflow.http.core.HttpMethod;
import ssg.legoflow.http.core.HttpRequest;
import ssg.legoflow.http.core.HttpResponse;
import ssg.legoflow.http.core.HttpStatus;
import ssg.legoflow.http3.client.service.Http3ClientService;
import ssg.legoflow.http3.quic.QuicTls13Trust;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Interoperability test: the Lego Flow HTTP/3 <b>service branch</b>
 * ({@code Http3ClientService} — the manager-driven UDP datapath, the
 * branch-agnostic RFC 9114 session {@code Http3UdpConnection}, and the live
 * QUIC endpoint) in the CLIENT role against the reference HTTP/3 server
 * <b>aioquic</b> (aiortc/aioquic 1.10.0 — Python's QUIC/HTTP/3 stack, the
 * same library family that powers the webtransport reference tooling).
 *
 * <p>Pinned behaviors (each exercised against the REAL socket):
 * <ul>
 * <li><b>Full h3 exchange</b> — the QUIC handshake (lego's self-contained
 *     RFC 8446 TLS 1.3 over CRYPTO, RFC 9001 packet/header protection), the
 *     RFC 9114 control stream + SETTINGS, the QPACK encoder/decoder streams,
 *     and a GET/200 round trip over loopback UDP.</li>
 * <li><b>QPACK new-name round trip, both directions</b> — a custom request
 *     header (not in the 99-entry static table) is encoded by lego, DECODED
 *     by aioquic, echoed back as the {@code X-Echo-Probe} response header,
 *     and DECODED by lego — the exact wire path of the QPACK compression-
 *     error class of defect.</li>
 * <li><b>Multi-frame request body</b> — a POST body round trip on a stream
 *     (lego sends HEADERS+DATA; aioquic returns the body verbatim).</li>
 * <li><b>Persistent connection</b> — several sequential requests ride ONE
 *     QUIC connection.</li>
 * </ul>
 *
 * <p><b>Trust</b>: the lego client dials by NAME ("localhost") and
 * {@code QuicTls13Trust.pinned} the fixture certificate — the container is
 * configured to serve that exact self-signed cert (SAN DNS:localhost), so
 * the RFC 6125 host verification passes and any certificate substitution by
 * a middlebox fails loudly.
 *
 * <p><b>Load-tolerance budgets</b>: the positive-path waits ride the 30 s
 * E2E scale (D-38) — aioquic answers in milliseconds; the lego machinery +
 * this job's load is the risk, and a quiet future is normal on a live
 * connection.
 *
 * @since 0.1.0
 */
@Tag("interop-http3")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class Http3AioquicInteropTest {

    private static final String AIOQUIC_HOST =
            System.getProperty("interop.aioquic.host", "localhost");
    private static final int AIOQUIC_PORT =
            Integer.getInteger("interop.aioquic.port", 8444);
    private static final long BUDGET_MS = 30_000;

    private static final String PROBE_VALUE = "lego-h3-aioquic-interop";

    private DefaultServiceContext ctx;
    private SelectableChannelManager manager;
    private Http3ClientService client;

    private static X509Certificate cert() {
        try (var in = Http3AioquicInteropTest.class
                .getResourceAsStream("/ssg/legoflow/interop/http3/cert.der")) {
            return (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(in);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @BeforeAll
    void setUp() throws Exception {
        ctx = new DefaultServiceContext(ServiceUser.anonymous());
        manager = new SelectableChannelManager(ctx, 8192, 50);
        ctx.setAttribute("channelManager", manager);
        manager.startEventLoop();

        client = Http3ClientService.builder(AIOQUIC_HOST, AIOQUIC_PORT,
                QuicTls13Trust.pinned(cert()))
                .name("http3-aioquic-client")
                .build();
        client.connect(ctx);
        awaitState(() -> client.endpoint().handshakeComplete(), BUDGET_MS,
                "the QUIC handshake with aioquic did not complete");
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

    private static void awaitState(java.util.function.Supplier<Boolean> condition,
            long timeoutMs, String message) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (!condition.get()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError(message + " within " + timeoutMs + " ms");
            }
            Thread.sleep(10);
        }
    }

    private static String bodyText(HttpResponse response) {
        var body = response.getBody();
        return body == null || !body.hasRemaining()
                ? "" : new String(bodyBytes(body), StandardCharsets.UTF_8);
    }

    private static byte[] bodyBytes(java.nio.ByteBuffer body) {
        var b = body.duplicate();
        var out = new byte[b.remaining()];
        b.get(out);
        return out;
    }

    @Test
    void testGetRoundTrip() throws Exception {
        var response = client.send(HttpRequest.of(HttpMethod.GET, "/"))
                .get(BUDGET_MS, TimeUnit.MILLISECONDS);
        assertThat(response.getStatus().code()).isEqualTo(200);
        assertThat(bodyText(response)).isEqualTo("aioquic h3 interop");
        // aioquic encodes text/plain as static index 53 — the assertion pins
        // that lego decodes the reference (a wrong static table would silently
        // yield a different field, the failure the 2026-12-28 audit found).
        assertThat(response.getHeaders().get("Content-Type")).isEqualTo("text/plain");
    }

    @Test
    void testQpackNewNameRoundTripBothDirections() throws Exception {
        // X-Interop-Probe is NOT in the QPACK static table: lego must encode
        // it as a new-name field, aioquic must decode it, echo it, and lego
        // must decode the response header.
        var request = HttpRequest.of(HttpMethod.GET, "/probe");
        request.getHeaders().set("X-Interop-Probe", PROBE_VALUE);
        // x-frame-options: deny IS a full static-table match at index 97 —
        // the high-index (>= 55) region of the RFC 9204 table. The round trip
        // pins the encoding AND decoding of that region against pylsqpack.
        request.getHeaders().set("X-Frame-Options", "deny");
        var response = client.send(request).get(BUDGET_MS, TimeUnit.MILLISECONDS);
        assertThat(response.getStatus().code()).isEqualTo(200);
        assertThat(bodyText(response)).isEqualTo("probe ok");
        assertThat(response.getHeaders().get("X-Echo-Probe")).isEqualTo(PROBE_VALUE);
        assertThat(response.getHeaders().get("X-Frame-Options")).isEqualTo("deny");
        assertThat(response.getHeaders().get("X-Echo-Frame-Options")).isEqualTo("deny");
    }

    @Test
    void testPostBodyRoundTrip() throws Exception {
        var request = HttpRequest.of(HttpMethod.POST, "/echo-body");
        var payload = "verify-me-" + PROBE_VALUE;
        request.setBody(java.nio.ByteBuffer.wrap(payload.getBytes(StandardCharsets.UTF_8)));
        var response = client.send(request).get(BUDGET_MS, TimeUnit.MILLISECONDS);
        assertThat(response.getStatus().code()).isEqualTo(200);
        assertThat(bodyText(response)).isEqualTo(payload);
    }

    @Test
    void testSequentialRequestsOnOneConnection() throws Exception {
        for (int i = 0; i < 3; i++) {
            var response = client.send(HttpRequest.of(HttpMethod.GET, "/"))
                    .get(BUDGET_MS, TimeUnit.MILLISECONDS);
            assertThat(response.getStatus().code()).isEqualTo(200);
            assertThat(bodyText(response)).isEqualTo("aioquic h3 interop");
        }
    }
}
