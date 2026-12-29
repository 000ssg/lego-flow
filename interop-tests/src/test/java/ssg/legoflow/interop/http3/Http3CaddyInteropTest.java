package ssg.legoflow.interop.http3;

import org.junit.jupiter.api.*;
import ssg.legoflow.http.core.HttpMethod;
import ssg.legoflow.http.core.HttpRequest;
import ssg.legoflow.http.core.HttpResponse;
import ssg.legoflow.http.core.HttpStatus;
import ssg.legoflow.http3.client.service.Http3ClientService;
import ssg.legoflow.http3.quic.QuicTls13Trust;
import ssg.legoflow.http3.server.service.Http3ServerService;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Interoperability test: the Lego Flow HTTP/3 <b>service branch</b>
 * ({@code Http3ServerService}) in the SERVER role against the reference
 * HTTP/3 client <b>caddy</b> (caddy 2.11.x reverse proxy whose upstream
 * transport is HTTP/3 — a real third-party QUIC client stack).
 *
 * <p>Topology: the lego test starts an {@code Http3ServerService} on the
 * host (wildcard {@code 0.0.0.0:<origin port>}) — the ORIGIN — and a
 * {@code Http3ClientService} that dials the caddy container's h3 edge. The
 * request path is therefore
 * <pre>
 *   lego client —h3→ caddy edge —h3 (caddy client leg)→ lego origin
 * </pre>
 * so ONE request exercises the lego server receiving from a real h3 client
 * AND the lego client talking to caddy's h3 edge.
 *
 * <p>Pinned behaviors (each exercised against the REAL socket):
 * <ul>
 * <li><b>Full h3 exchange in the server role</b> — the QUIC handshake, the
 *     RFC 9114 control stream + SETTINGS exchange both directions, the QPACK
 *     streams, and the demux by destination CID, driven by caddy's client
 *     stack (lego's server demuxes the first Initial by the client-chosen
 *     DCID — RFC 9000 §17.2).</li>
 * <li><b>QPACK new-name round trip through a real client</b> — a custom
 *     request header (not in the static table) encoded by lego's client,
 *     decoded + re-encoded by caddy, decoded by lego's server, echoed back
 *     as {@code X-Echo-Probe}, and decoded again on the way out.</li>
 * <li><b>Body round trip through the proxy chain</b> — a POST body travels
 *     lego client → caddy → lego origin → caddy → lego client.</li>
 * </ul>
 *
 * <p><b>Trust</b>: both TLS legs use the localhost fixture certificate —
 * caddy's edge serves it (static, no ACME) and the lego client pins it
 * ({@code QuicTls13Trust.pinned}); caddy's client leg skips verification of
 * the origin (self-signed). The lego client dials by NAME — the fixture
 * SAN is DNS-only.
 *
 * <p><b>Load-tolerance budgets</b>: the positive-path waits ride the 30 s
 * E2E scale (D-38). The origin readiness poll retries the first request —
 * caddy's upstream leg warms lazily, and a quiet 502 before the origin is
 * reachable is normal.
 *
 * @since 0.1.0
 */
@Tag("interop-http3")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class Http3CaddyInteropTest {

    private static final String CADDY_H3_HOST =
            System.getProperty("interop.caddy-h3.host", "localhost");
    private static final int CADDY_H3_PORT =
            Integer.getInteger("interop.caddy-h3.port", 8445);
    private static final int ORIGIN_PORT =
            Integer.getInteger("interop.http3.origin.port", 18443);
    private static final long BUDGET_MS = 30_000;

    private static final String PROBE_VALUE = "lego-h3-caddy-interop";

    private DefaultServiceContext ctx;
    private SelectableChannelManager manager;
    private Http3ServerService server;
    private Http3ClientService client;

    private static X509Certificate cert() {
        try (var in = Http3CaddyInteropTest.class
                .getResourceAsStream("/ssg/legoflow/interop/http3/cert.der")) {
            return (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(in);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static PrivateKey key() {
        try (var in = Http3CaddyInteropTest.class
                .getResourceAsStream("/ssg/legoflow/interop/http3/key.pk8")) {
            return KeyFactory.getInstance("EC")
                    .generatePrivate(new PKCS8EncodedKeySpec(in.readAllBytes()));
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

        // The ORIGIN: lego server on the host, wildcard so the caddy
        // container reaches it via host.docker.internal.
        var chain = new X509Certificate[]{cert()};
        server = Http3ServerService.builder(ORIGIN_PORT)
                .cert(chain, key())
                .handler((requestCtx, request) -> {
                    var path = request.getUri();
                    if ("/probe".equals(path)) {
                        var echo = request.getHeaders().get("X-Interop-Probe");
                        var response = HttpResponse.of(HttpStatus.OK, "probe ok");
                        response.getHeaders().set("X-Echo-Probe",
                                echo == null ? "" : echo);
                        return response;
                    }
                    if ("/echo-body".equals(path)) {
                        var body = request.getBody();
                        var text = body == null || !body.hasRemaining()
                                ? "" : new String(bodyBytes(body), StandardCharsets.UTF_8);
                        return HttpResponse.of(HttpStatus.OK, text);
                    }
                    return HttpResponse.of(HttpStatus.OK, "lego-origin h3");
                })
                .name("http3-caddy-origin")
                .build();
        server.connect(ctx);
        assertThat(server.localPort()).isEqualTo(ORIGIN_PORT);

        // The client dials the caddy h3 EDGE, not the origin.
        client = Http3ClientService.builder(CADDY_H3_HOST, CADDY_H3_PORT,
                QuicTls13Trust.pinned(cert()))
                .name("http3-caddy-client")
                .build();
        client.connect(ctx);
        awaitState(() -> client.endpoint().handshakeComplete(), BUDGET_MS,
                "the QUIC handshake with the caddy edge did not complete");

        // caddy's upstream leg warms lazily — retry until the origin answers.
        awaitOriginReady();
    }

    @AfterAll
    void tearDown() {
        if (client != null) {
            try { client.disconnect(ctx); } catch (Exception ignored) {}
        }
        if (server != null) {
            try { server.disconnect(ctx); } catch (Exception ignored) {}
        }
        if (manager != null) {
            manager.stopEventLoop();
            manager.close();
        }
    }

    private void awaitOriginReady() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(BUDGET_MS);
        while (true) {
            try {
                var response = client.send(HttpRequest.of(HttpMethod.GET, "/"))
                        .get(BUDGET_MS, TimeUnit.MILLISECONDS);
                if (response.getStatus().code() == 200) {
                    return;
                }
            } catch (ExecutionException | java.util.concurrent.TimeoutException e) {
                // upstream not warm yet — retry
            }
            if (System.nanoTime() > deadline) {
                throw new AssertionError("the caddy→lego-origin leg never answered 200");
            }
            Thread.sleep(500);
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

    private static byte[] bodyBytes(java.nio.ByteBuffer body) {
        var b = body.duplicate();
        var out = new byte[b.remaining()];
        b.get(out);
        return out;
    }

    private static String bodyText(HttpResponse response) {
        var body = response.getBody();
        return body == null || !body.hasRemaining()
                ? "" : new String(bodyBytes(body), StandardCharsets.UTF_8);
    }

    @Test
    void testGetRoundTripThroughCaddy() throws Exception {
        var response = client.send(HttpRequest.of(HttpMethod.GET, "/"))
                .get(BUDGET_MS, TimeUnit.MILLISECONDS);
        assertThat(response.getStatus().code()).isEqualTo(200);
        // The body is produced by the LEGORIGIN — proof the request crossed
        // the caddy client leg (a real h3 client) and back.
        assertThat(bodyText(response)).isEqualTo("lego-origin h3");
    }

    @Test
    void testQpackNewNameRoundTripThroughCaddy() throws Exception {
        var request = HttpRequest.of(HttpMethod.GET, "/probe");
        request.getHeaders().set("X-Interop-Probe", PROBE_VALUE);
        var response = client.send(request).get(BUDGET_MS, TimeUnit.MILLISECONDS);
        assertThat(response.getStatus().code()).isEqualTo(200);
        assertThat(bodyText(response)).isEqualTo("probe ok");
        assertThat(response.getHeaders().get("X-Echo-Probe")).isEqualTo(PROBE_VALUE);
    }

    @Test
    void testPostBodyRoundTripThroughCaddy() throws Exception {
        var request = HttpRequest.of(HttpMethod.POST, "/echo-body");
        var payload = "verify-me-" + PROBE_VALUE;
        request.setBody(java.nio.ByteBuffer.wrap(payload.getBytes(StandardCharsets.UTF_8)));
        var response = client.send(request).get(BUDGET_MS, TimeUnit.MILLISECONDS);
        assertThat(response.getStatus().code()).isEqualTo(200);
        assertThat(bodyText(response)).isEqualTo(payload);
    }
}
