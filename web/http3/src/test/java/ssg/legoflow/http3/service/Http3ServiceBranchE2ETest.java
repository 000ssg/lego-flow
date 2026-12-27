package ssg.legoflow.http3.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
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
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * L3 E2E for the HTTP/3 service branch (C5): service client ↔ service
 * server over REAL loopback UDP on the manager-driven datapath — the full
 * stack (QUIC handshake, RFC 9114 framing, QPACK) in both roles, with
 * verified payloads: GET/POST round trips, the 404 path, concurrent
 * requests on one connection, the bounded no-response behavior (a silent
 * peer must not complete the handshake), and the teardown cleanup.
 *
 * <p>Lifecycle mirrors the other service-branch E2E suites: one
 * manager-driven rig per test, loopback only, clients torn down
 * BEFORE the rig. The client dials by NAME ("localhost") — the fixture
 * certificate's SAN is DNS-only, so an IP literal would fail the RFC 6125
 * host verification.
 */
@Timeout(90)
class Http3ServiceBranchE2ETest {

    /** Positive-path wait budget: the 30 s E2E scale (D-38). */
    private static final long BUDGET_MS = 30_000;

    private DefaultServiceContext ctx;
    private SelectableChannelManager manager;
    private Http3ServerService server;
    private Http3ClientService client;

    private static X509Certificate cert() {
        try (var in = Http3ServiceBranchE2ETest.class
                .getResourceAsStream("/ssg/legoflow/http3/quic/cert.der")) {
            return (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(in);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static PrivateKey key() {
        try (var in = Http3ServiceBranchE2ETest.class
                .getResourceAsStream("/ssg/legoflow/http3/quic/key.pk8")) {
            return KeyFactory.getInstance("EC")
                    .generatePrivate(new PKCS8EncodedKeySpec(in.readAllBytes()));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @BeforeEach
    void startRig() throws Exception {
        ctx = new DefaultServiceContext(ServiceUser.anonymous());
        manager = new SelectableChannelManager(ctx, 8192, 50);
        ctx.setAttribute("channelManager", manager);
        manager.startEventLoop();

        var serverCore = Http3ServerService.builder(0)
                .cert(new X509Certificate[]{cert()}, key())
                .handler((requestCtx, request) -> {
                    var path = request.getUri();
                    if ("/echo".equals(path)) {
                        return HttpResponse.of(HttpStatus.OK, "pong");
                    }
                    if ("/echo-body".equals(path)) {
                        var body = request.getBody();
                        var text = body == null || !body.hasRemaining()
                                ? "" : new String(bodyBytes(body), StandardCharsets.UTF_8);
                        return HttpResponse.of(HttpStatus.OK, text);
                    }
                    return HttpResponse.of(HttpStatus.NOT_FOUND, "no such resource");
                })
                .name("e2e-http3-server")
                .build();
        server = serverCore;
        server.connect(ctx);

        client = Http3ClientService.builder("localhost", server.localPort(),
                QuicTls13Trust.pinned(cert()))
                .name("e2e-http3-client")
                .build();
        client.connect(ctx);
        awaitHandshake();
    }

    @AfterEach
    void stopRig() {
        // Clients before the rig: their disconnects unregister channels
        // on the still-running manager.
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

    /**
     * Bounded wait for the QUIC handshake to complete (the 30 s E2E scale)
     * and for the response futures. Positive-path detectors ride the scale.
     */
    private void awaitHandshake() throws InterruptedException {
        awaitState(() -> client.endpoint().handshakeComplete(), BUDGET_MS,
                "client handshake did not complete");
    }

    /** Bounded wait for a state condition (the manager's dispatch is async). */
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
    void testGetRoundTrip() throws Exception {
        var response = client.send(HttpRequest.of(HttpMethod.GET, "/echo"))
                .get(BUDGET_MS, TimeUnit.MILLISECONDS);
        assertThat(response.getStatus().code()).isEqualTo(200);
        assertThat(bodyText(response)).isEqualTo("pong");
    }

    @Test
    void testPostBodyRoundTrip() throws Exception {
        var request = HttpRequest.of(HttpMethod.POST, "/echo-body");
        request.setBody(java.nio.ByteBuffer.wrap("verify-me".getBytes(StandardCharsets.UTF_8)));
        var response = client.send(request).get(BUDGET_MS, TimeUnit.MILLISECONDS);
        assertThat(response.getStatus().code()).isEqualTo(200);
        assertThat(bodyText(response)).isEqualTo("verify-me");
    }

    @Test
    void testNotFoundPath() throws Exception {
        var response = client.send(HttpRequest.of(HttpMethod.GET, "/missing"))
                .get(BUDGET_MS, TimeUnit.MILLISECONDS);
        assertThat(response.getStatus().code()).isEqualTo(404);
    }

    @Test
    void testConcurrentRequestsOnOneConnection() throws Exception {
        var f1 = client.send(HttpRequest.of(HttpMethod.GET, "/echo"));
        var f2 = client.send(HttpRequest.of(HttpMethod.GET, "/echo"));
        var f3 = client.send(HttpRequest.of(HttpMethod.GET, "/echo"));
        var done = f1.thenCombine(f2, (a, b) -> a)
                .thenCombine(f3, (a, b) -> a).get(BUDGET_MS, TimeUnit.MILLISECONDS);
        assertThat(done.getStatus().code()).isEqualTo(200);
        assertThat(f2.get(BUDGET_MS, TimeUnit.MILLISECONDS).getStatus().code()).isEqualTo(200);
        assertThat(f3.get(BUDGET_MS, TimeUnit.MILLISECONDS).getStatus().code()).isEqualTo(200);
    }

    @Test
    void testRemoteSettingsExchanged() throws Exception {
        // Both roles sent SETTINGS on the control stream (RFC 9114 §6.2.2).
        awaitState(() -> client.connection().remoteSettings() != null, BUDGET_MS,
                "the server's SETTINGS never arrived");
        awaitState(() -> server.activeConnections() >= 1, BUDGET_MS,
                "no live connection on the server");
        assertThat(client.connection().remoteSettings()).isNotNull();
    }

    @Test
    void testTeardownCleansUpServerConnections() throws Exception {
        client.send(HttpRequest.of(HttpMethod.GET, "/echo"))
                .get(BUDGET_MS, TimeUnit.MILLISECONDS);
        assertThat(server.activeConnections()).isEqualTo(1);
        client.disconnect(ctx);
        awaitState(() -> server.activeConnections() == 0, BUDGET_MS,
                "the server connection was not cleaned up");
        client = null; // stopRig skips it
    }

    @Test
    void testSilentPeerNeverCompletesHandshake() throws Exception {
        // A bound UDP socket that answers nothing: the handshake MUST NOT
        // complete (no false success) and the request path fails loudly.
        var silent = java.nio.channels.DatagramChannel.open();
        silent.bind(new java.net.InetSocketAddress(0));
        try {
            var port = ((java.net.InetSocketAddress) silent.getLocalAddress()).getPort();
            var silentClient = Http3ClientService.builder("localhost", port,
                    QuicTls13Trust.pinned(cert()))
                    .name("e2e-http3-silent-client")
                    .build();
            silentClient.connect(ctx);
            // Give the probes a bounded window — a NEGATIVE assertion.
            Thread.sleep(5_000);
            assertThat(silentClient.endpoint().handshakeComplete()).isFalse();
            assertThatThrownBy(() -> silentClient.send(HttpRequest.of(HttpMethod.GET, "/")))
                    .isInstanceOf(IllegalStateException.class);
            silentClient.disconnect(ctx);
        } finally {
            silent.close();
        }
    }
}
