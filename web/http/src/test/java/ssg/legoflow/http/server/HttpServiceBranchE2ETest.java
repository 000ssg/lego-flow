package ssg.legoflow.http.server;

import ssg.legoflow.http.client.HttpClientService;
import ssg.legoflow.http.core.HttpHeaders;
import ssg.legoflow.http.core.HttpMethod;
import ssg.legoflow.http.core.HttpRequest;
import ssg.legoflow.http.core.HttpResponse;
import ssg.legoflow.http.core.HttpStatus;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * L3 E2E for the HTTP service branch: service client
 * ({@code HttpClientService}) ↔ service server
 * ({@code HttpServerService}) over loopback TCP on the manager-driven
 * datapath — the full request/response surface (GET, POST body, 404
 * routing, 400 malformed request, 500 handler failure, the length-less
 * response EOF branch, concurrent exchanges) plus the bounded-failure
 * behavior (a non-listening server must fail the connect within the
 * budget, not hang) and the clean-teardown behavior (a server
 * disconnect unblocks a parked idle exchange).
 *
 * <p>Lifecycle mirrors the other service-branch E2E suites: one
 * manager-driven rig per test, loopback only, clients torn down
 * BEFORE the rig.
 *
 * <p><b>Load-tolerance budgets (D-38/D-39, the policy scale)</b>: the
 * E2E client runs the 90 s read budget — the client-side detector must
 * OUTLAST the server's legitimate per-exchange worst case (the
 * server's own 90 s read/flush budget, D-39, the DNS one-shot + db/mail
 * precedent): under full parallel-suite load the exchange's drain tasks
 * can be starved for the documented whole-JVM stall regime, and a 30 s
 * client budget would read a healthy-but-stalled server as failed. The
 * class backstop is 180 s: a positive exchange's worst-case sum is the
 * 30 s connect budget + the 90 s read budget + one stall window of
 * teardown work. The 500 ms negative-test budget is the fail-fast
 * contract and stays fast (a refused loopback port fails through the
 * manager's EOF path without riding the full connect budget).
 */
@Timeout(180)
class HttpServiceBranchE2ETest {

    private DefaultServiceContext ctx;
    private SelectableChannelManager manager;
    private HttpServerService server;
    private HttpClientService client;

    @BeforeEach
    void startRig() throws Exception {
        ctx = new DefaultServiceContext(ServiceUser.anonymous());
        manager = new SelectableChannelManager(ctx, 8192, 50);
        ctx.setAttribute("channelManager", manager);
        manager.startEventLoop();

        var router = new HttpRouter()
                .get("/", (c, r) -> HttpResponse.of(HttpStatus.OK, "hello service branch"))
                .post("/echo", (c, r) -> HttpResponse.of(HttpStatus.OK, r.getBodyAsString()))
                .get("/boom", (c, r) -> {
                    throw new IllegalStateException("boom");
                });
        server = HttpServerService.builder("127.0.0.1", 0, router::dispatch)
                .name("e2e-http-server")
                .build();
        server.connect(ctx);

        // D-39: the client read budget outlasts the server's 90 s
        // per-exchange worst case (see the class javadoc).
        client = HttpClientService.builder("127.0.0.1", server.port())
                .name("e2e-http-client")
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
        assertThat(response.getBodyAsString()).isEqualTo("hello service branch");
        // One request per connection: the response carries the close.
        assertThat(response.getHeaders().get(HttpHeaders.CONNECTION)).isEqualTo("close");
        // The count is taken on the exchange vthread — wait for it.
        awaitState(() -> server.getRequestCount() == 1, 30_000);
    }

    @Test
    void testPostBodyRoundTrip() throws Exception {
        var request = HttpRequest.of(HttpMethod.POST, "/echo");
        request.setBody(ByteBuffer.wrap("service branch body".getBytes(StandardCharsets.UTF_8)));

        var response = client.send(request);

        assertThat(response.getStatus()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBodyAsString()).isEqualTo("service branch body");
    }

    @Test
    void testUnknownRouteIs404() throws Exception {
        var response = client.send(HttpRequest.of(HttpMethod.GET, "/definitely-not-here"));

        assertThat(response.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBodyAsString()).isEqualTo("Not Found");
    }

    @Test
    void testHandlerExceptionIs500() throws Exception {
        var response = client.send(HttpRequest.of(HttpMethod.GET, "/boom"));

        assertThat(response.getStatus()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(response.getBodyAsString()).contains("boom");
    }

    @Test
    void testMalformedRequestIs400() throws Exception {
        // The raw client sends a non-HTTP request line: the server's
        // parser must reject it with 400 (the serveExchange 400 branch).
        try (var raw = new Socket()) {
            raw.connect(new InetSocketAddress("127.0.0.1", server.port()), 30_000);
            raw.setSoTimeout(30_000);
            var out = raw.getOutputStream();
            out.write("NOT-AN-HTTP-REQUEST\r\n\r\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
            var body = readUntilEof(raw.getInputStream());
            assertThat(body).contains("400");
            assertThat(body).contains("Bad Request");
        }
    }

    @Test
    void testLengthlessResponseIsReadToEof() throws Exception {
        // A raw server that answers WITHOUT a Content-Length and closes:
        // the response is only complete at EOF — the client must read to
        // the close (the HttpExchangeCore appendBodyUntilEof branch,
        // driven over the service branch's markEof latch).
        try (var listener = new java.net.ServerSocket()) {
            listener.setReuseAddress(true);
            listener.bind(new InetSocketAddress("127.0.0.1", 0));
            var port = listener.getLocalPort();
            var responder = Thread.startVirtualThread(() -> {
                try (var s = listener.accept()) {
                    var in = s.getInputStream();
                    // Drain the request until the header end (the client
                    // sends Connection: close; a GET has no body).
                    var header = new java.io.ByteArrayOutputStream();
                    int b;
                    while ((b = in.read()) != -1) {
                        header.write(b);
                        if (header.toString(StandardCharsets.UTF_8).contains("\r\n\r\n")) break;
                    }
                    var out = s.getOutputStream();
                    out.write("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\nno-length-body"
                            .getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    // Close without a Content-Length — EOF is the terminator.
                } catch (Exception ignored) {
                }
            });
            try {
                var oneShot = HttpClientService.builder("127.0.0.1", port)
                        .name("e2e-http-nolen")
                        .readTimeout(90_000)
                        .build();
                oneShot.connect(ctx);
                var response = oneShot.send(HttpRequest.of(HttpMethod.GET, "/"));
                assertThat(response.getStatus()).isEqualTo(HttpStatus.OK);
                assertThat(response.getBodyAsString()).isEqualTo("no-length-body");
                oneShot.disconnect(ctx);
            } finally {
                responder.join(30_000);
            }
        }
    }

    @Test
    void testConcurrentExchanges() throws Exception {
        int n = 10;
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        var latch = new CountDownLatch(n);
        var statuses = java.util.Collections.synchronizedList(new ArrayList<HttpStatus>());
        var errors = java.util.Collections.synchronizedList(new ArrayList<Exception>());
        for (int i = 0; i < n; i++) {
            executor.submit(() -> {
                try {
                    statuses.add(client.send(HttpRequest.of(HttpMethod.GET, "/")).getStatus());
                } catch (Exception e) {
                    errors.add(e);
                } finally {
                    latch.countDown();
                }
            });
        }
        assertThat(latch.await(90, TimeUnit.SECONDS)).isTrue();
        executor.shutdown();

        assertThat(errors).isEmpty();
        assertThat(statuses).containsOnly(HttpStatus.OK);
        // The count is taken on the exchange vthread and can trail the
        // client's read — wait for it (30 s scale, the dispatch regime).
        awaitState(() -> server.getRequestCount() == n, 30_000);
    }

    @Test
    void testConnectToNonListeningServerFailsBounded() throws Exception {
        // A closed loopback port refuses the connect: the service must
        // fail within the connect budget, not hang (no unbounded waits).
        int freePort = freePort();
        var flaky = HttpClientService.builder("127.0.0.1", freePort)
                .name("e2e-http-flaky")
                .connectTimeout(500)
                .build();
        flaky.connect(ctx);
        try {
            long t0 = System.nanoTime();
            assertThatThrownBy(() -> flaky.send(HttpRequest.of(HttpMethod.GET, "/")))
                    .isInstanceOf(java.io.IOException.class);
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
            assertThat(elapsedMs).isLessThan(5000);
        } finally {
            flaky.disconnect(ctx);
        }
    }

    @Test
    void testServerDisconnectUnblocksIdleExchange() throws Exception {
        // A raw client connects and sends nothing: the server's exchange
        // vthread parks in the request read. The server disconnect must
        // close the parked connection (stopAll) so the raw client sees
        // EOF within the budget — a parked exchange must not outlive the
        // service.
        try (var raw = new Socket()) {
            raw.connect(new InetSocketAddress("127.0.0.1", server.port()), 30_000);
            raw.setSoTimeout(30_000);
            // The accept dispatch is async on the selector thread — wait
            // for the server to actually take the connection (the exchange
            // vthread exists and is parked in the request read) BEFORE
            // disconnecting: a disconnect that lands before the accept
            // closes the listener with the connection still in the backlog
            // and the client sees a RST, not the clean FIN this test pins.
            awaitState(() -> server.liveConnections() == 1, 30_000);
            server.disconnect(ctx);
            assertThat(raw.getInputStream().read()).isEqualTo(-1);
        }
    }

    /** Bounded wait for a state condition (the manager's dispatch is async). */
    private static void awaitState(java.util.function.Supplier<Boolean> condition, long timeoutMs)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (!condition.get()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("state not reached within " + timeoutMs + " ms");
            }
            Thread.sleep(10);
        }
    }

    /** Reads until EOF (the one-shot servers close after the response).
     *  A quiet read (timeout while open) retries until the overall
     *  90 s deadline (D-39 scale) — a slow-but-healthy delivery under
     *  load is not a failure; a vanished peer is the -1. */
    private static String readUntilEof(InputStream in) throws Exception {
        var out = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
        while (true) {
            int read;
            try {
                read = in.read(buffer);
            } catch (java.net.SocketTimeoutException quiet) {
                if (System.nanoTime() > deadline) {
                    throw quiet;
                }
                continue;
            }
            if (read == -1) {
                break;
            }
            out.write(buffer, 0, read);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    /** A free loopback port (no listener behind it). */
    private static int freePort() throws java.io.IOException {
        try (var s = java.nio.channels.ServerSocketChannel.open()) {
            s.bind(new InetSocketAddress("127.0.0.1", 0));
            return ((InetSocketAddress) s.getLocalAddress()).getPort();
        }
    }
}
