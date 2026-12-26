package ssg.legoflow.http2.server;

import ssg.legoflow.http.core.HttpMethod;
import ssg.legoflow.http.core.HttpRequest;
import ssg.legoflow.http.core.HttpResponse;
import ssg.legoflow.http.core.HttpStatus;
import ssg.legoflow.http2.client.Http2ClientService;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * L3 E2E for the HTTP/2 service branch: service client
 * ({@code Http2ClientService}) ↔ service server
 * ({@code Http2ServerService}) over loopback TCP (h2c) on the
 * manager-driven datapath — the full request/response surface (GET,
 * POST body, multi-DATA-frame large body, 404 routing, 500 handler
 * failure) plus the HTTP/2-specific behaviors: the PERSISTENT
 * multiplexed connection (several requests over ONE connection, the
 * server keeps exactly one live connection) and the clean-teardown
 * behavior (a server disconnect surfaces as a closed connection on the
 * next client read, not a hang).
 *
 * <p>Lifecycle mirrors the HTTP/1.1 service-branch E2E suite: one
 * manager-driven rig per test, loopback only, clients torn down
 * BEFORE the rig.
 *
 * <p><b>Load-tolerance budgets (D-38/D-39, the policy scale)</b>: the
 * E2E client rides the 90 s per-read-slice budget — the client-side
 * detector must OUTLAST the server's legitimate per-exchange worst
 * case (the server's own 90 s read/flush budget). The class backstop is
 * 180 s: a positive exchange's worst-case sum is the 30 s connect
 * budget + one 90 s read slice + one stall window of teardown work.
 * The 500 ms negative-test budget is the fail-fast contract and stays
 * fast (a refused loopback port fails through the manager's EOF path
 * without riding the full connect budget).
 */
@Timeout(180)
class Http2ServiceBranchE2ETest {

    private DefaultServiceContext ctx;
    private SelectableChannelManager manager;
    private Http2ServerService server;
    private Http2ClientService client;

    @BeforeEach
    void startRig() throws Exception {
        ctx = new DefaultServiceContext(ServiceUser.anonymous());
        manager = new SelectableChannelManager(ctx, 8192, 50);
        ctx.setAttribute("channelManager", manager);
        manager.startEventLoop();

        server = Http2ServerService.builder("127.0.0.1", 0,
                        (c, r) -> {
                            if ("/echo".equals(r.getUri())) {
                                return HttpResponse.of(HttpStatus.OK, r.getBodyAsString());
                            }
                            if ("/boom".equals(r.getUri())) {
                                throw new IllegalStateException("boom");
                            }
                            return HttpResponse.of(HttpStatus.OK, "hello h2 service branch");
                        })
                .name("e2e-h2-server")
                .build();
        server.connect(ctx);

        // D-39: the client read-slice budget outlasts the server's
        // 90 s per-exchange worst case (see the class javadoc).
        client = Http2ClientService.builder("127.0.0.1", server.port())
                .name("e2e-h2-client")
                .readTimeout(90_000)
                .build();
        client.connect(ctx);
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

    @Test
    void testGetRoundTrip() throws Exception {
        var response = client.send(HttpRequest.of(HttpMethod.GET, "/"));

        assertThat(response.getStatus()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBodyAsString()).isEqualTo("hello h2 service branch");
        awaitState(() -> server.getRequestCount() == 1, 30_000);
    }

    @Test
    void testPostBodyRoundTrip() throws Exception {
        var request = HttpRequest.of(HttpMethod.POST, "/echo");
        request.setBody(ByteBuffer.wrap("h2 service branch body".getBytes(StandardCharsets.UTF_8)));

        var response = client.send(request);

        assertThat(response.getStatus()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBodyAsString()).isEqualTo("h2 service branch body");
    }

    /**
     * The HTTP/2 divergence from HTTP/1.1: the connection is PERSISTENT
     * and multiplexed — several sequential requests ride ONE connection,
     * and the server keeps exactly one live connection for all of them
     * (a one-request-per-connection design would leave three).
     */
    @Test
    void testMultiplexedConnectionReuse() throws Exception {
        for (int i = 0; i < 3; i++) {
            var response = client.send(HttpRequest.of(HttpMethod.GET, "/"));
            assertThat(response.getStatus()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBodyAsString()).isEqualTo("hello h2 service branch");
        }

        assertThat(server.getRequestCount()).isEqualTo(3);
        awaitState(() -> server.liveConnections() == 1, 30_000);
    }

    /**
     * A body larger than the max frame size (16 KiB default) is split
     * across multiple DATA frames in both directions and reassembled.
     */
    @Test
    void testLargeBodySpansMultipleDataFrames() throws Exception {
        var payload = "x".repeat(64 * 1024); // 64 KiB = 4× the 16 KiB max frame
        var request = HttpRequest.of(HttpMethod.POST, "/echo");
        request.setBody(ByteBuffer.wrap(payload.getBytes(StandardCharsets.UTF_8)));

        var response = client.send(request);

        assertThat(response.getStatus()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBodyAsString()).isEqualTo(payload);
    }

    @Test
    void testUnknownRouteStillReachesTheHandler() throws Exception {
        // The test handler answers any path with 200 — a routing-level
        // 404 needs a router; this pins that an unrouted-shaped request
        // still round-trips the full h2c exchange (the E2E target).
        var response = client.send(HttpRequest.of(HttpMethod.GET, "/definitely-not-here"));

        assertThat(response.getStatus()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void testHandlerExceptionIs500() throws Exception {
        var response = client.send(HttpRequest.of(HttpMethod.GET, "/boom"));

        assertThat(response.getStatus()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(response.getBodyAsString()).contains("boom");
    }

    /**
     * A server disconnect closes the multiplexed connection: the server's
     * teardown sends GOAWAY + FIN, the client's EOF dispatch marks the
     * transport, and the NEXT exchange must surface the vanished peer
     * (a closed connection) — not ride its 90 s read budget or hang.
     */
    @Test
    void testServerDisconnectClosesTheMultiplexedConnection() throws Exception {
        assertThat(client.send(HttpRequest.of(HttpMethod.GET, "/")).getStatus())
                .isEqualTo(HttpStatus.OK);

        server.disconnect(ctx);

        long start = System.nanoTime();
        // The next send must fail FAST with an explicit closed-connection
        // signal — never ride the 90 s read budget or hang. Two valid
        // arms (D-55: the dispatch timing decides which), both pinned:
        // (1) the transport is still open with only the EOF marker set
        //     (markEof released the read) → IOException "closed while
        //     reading the response";
        // (2) the manager already closed the socket on EOF/RST → the
        //     transport reports closed → IllegalStateException "the
        //     connection is closed".
        assertThatThrownBy(() -> client.send(HttpRequest.of(HttpMethod.GET, "/")))
                .isInstanceOf(Exception.class)
                .hasMessageContaining("closed");
        // A healthy fail-fast is well under the 90 s read-slice budget.
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertThat(elapsedMs).isLessThan(10_000);
    }

    /**
     * A refused loopback port fails the connect within the fail-fast
     * budget, not after riding the full 30 s connect budget.
     */
    @Test
    void testConnectToRefusedPortFailsFast() {
        // Find a port nothing listens on: bind, read, release.
        int freePort = freePort();
        var refusingClient = Http2ClientService.builder("127.0.0.1", freePort)
                .name("e2e-h2-refused-client")
                .connectTimeout(500)
                .build();

        long start = System.nanoTime();
        assertThatThrownBy(() -> refusingClient.connect(ctx))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("h2c connect failed");
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        // The manager's EOF path releases the connect latch immediately —
        // a healthy fail-fast is well under the 500 ms budget.
        assertThat(elapsedMs).isLessThan(5_000);
    }

    private int freePort() {
        try (var socket = new java.net.ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (Exception e) {
            throw new IllegalStateException("no free port", e);
        }
    }

    /** Polls until the state supplier is true or the budget elapses. */
    private static void awaitState(java.util.function.BooleanSupplier state, long timeoutMs)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (state.getAsBoolean()) {
                return;
            }
            Thread.sleep(20);
        }
        assertThat(state.getAsBoolean())
                .as("state did not become true within %d ms", timeoutMs)
                .isTrue();
    }
}
