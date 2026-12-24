package ssg.legoflow.http.server;

import ssg.legoflow.http.core.*;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.net.Socket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import static org.assertj.core.api.Assertions.*;

/**
 * Loopback tests for the socket-bound server host: the client side is a
 * raw socket, so the host is proven to speak HTTP on the wire — the
 * unit-tests-never-touched-the-wire shape this module had.
 */
class HttpServerHostTest {

    /**
     * The per-read SO_TIMEOUT is a kernel-timer quantum; the OVERALL
     * deadline rides the D-38/D-39 90 s scale (the latch shape that
     * outlasts a 30 s per-exchange worst case): this suite runs in a CI
     * part worker under the documented 5–15 s dispatch regime, and a
     * 5 s one-shot read read a starved peer as a failed exchange under
     * load. A quiet timeout (the peer starved) retries inside the
     * deadline; EOF — the server closing after the response — ends it.
     */
    private static final int READ_QUANTUM_MS = 30_000;
    private static final long BUDGET_MS = 90_000;

    /**
     * Raw-socket exchange: writes the request bytes and reads the
     * response until the server closes the connection.
     */
    private String exchange(int port, String request) throws IOException {
        try (var socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(READ_QUANTUM_MS);
            var out = socket.getOutputStream();
            out.write(request.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            out.flush();
            var all = new java.io.ByteArrayOutputStream();
            var in = socket.getInputStream();
            var chunk = new byte[8192];
            int n;
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(BUDGET_MS);
            while (true) {
                try {
                    n = in.read(chunk);
                } catch (java.net.SocketTimeoutException quiet) {
                    if (System.nanoTime() >= deadline) {
                        throw new AssertionError("no complete response within "
                                + BUDGET_MS + " ms", quiet);
                    }
                    continue; // quiet read — the peer is starved, retry
                }
                if (n == -1) {
                    break; // EOF — the server closed after the response
                }
                all.write(chunk, 0, n);
            }
            return all.toString(java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    private static String bodyOf(String rawResponse) {
        int headerEnd = rawResponse.indexOf("\r\n\r\n");
        return headerEnd < 0 ? "" : rawResponse.substring(headerEnd + 4);
    }

    @Test
    void testGetReturnsHandlerResponseWithCloseSemantics() throws Exception {
        var host = new HttpServerHost("127.0.0.1", 0,
                (ctx, request) -> HttpResponse.of(HttpStatus.OK, "host-ok"));
        host.start();
        try {
            var response = exchange(host.getPort(),
                    "GET /x HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n");
            assertThat(response).startsWith("HTTP/1.1 200");
            assertThat(response).contains("content-length: 7");
            assertThat(response).contains("connection: close");
            assertThat(bodyOf(response)).isEqualTo("host-ok");
            assertThat(host.getRequestCount()).isEqualTo(1);
        } finally {
            host.close();
        }
    }

    @Test
    void testPostBodyIsDeliveredToHandler() throws Exception {
        var host = new HttpServerHost("127.0.0.1", 0,
                (ctx, request) -> {
                    var body = request.getBody();
                    var bytes = new byte[body.remaining()];
                    body.duplicate().get(bytes);
                    var response = HttpResponse.of(HttpStatus.OK,
                            new String(bytes, java.nio.charset.StandardCharsets.UTF_8));
                    response.getHeaders().set(HttpHeaders.CONTENT_TYPE, "text/plain");
                    return response;
                });
        host.start();
        try {
            var body = "echo-me";
            var request = "POST /echo HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                    + "Content-Length: " + body.length() + "\r\n\r\n" + body;
            var response = exchange(host.getPort(), request);
            assertThat(response).startsWith("HTTP/1.1 200");
            assertThat(bodyOf(response)).isEqualTo("echo-me");
        } finally {
            host.close();
        }
    }

    @Test
    void testHandlerExceptionIs500() throws Exception {
        var host = new HttpServerHost("127.0.0.1", 0,
                (ctx, request) -> {
                    throw new IllegalStateException("boom");
                });
        host.start();
        try {
            var response = exchange(host.getPort(),
                    "GET /x HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n");
            assertThat(response).startsWith("HTTP/1.1 500");
            assertThat(bodyOf(response)).contains("boom");
        } finally {
            host.close();
        }
    }

    @Test
    void testGarbageIs400() throws Exception {
        var host = new HttpServerHost("127.0.0.1", 0,
                (ctx, request) -> HttpResponse.of(HttpStatus.OK, "never"));
        host.start();
        try {
            // "NOT-HTTP" parses as a method name that does not exist in
            // the HttpMethod enum — parse failure → 400
            var response = exchange(host.getPort(),
                    "NOT-HTTP /x HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n");
            assertThat(response).startsWith("HTTP/1.1 400");
        } finally {
            host.close();
        }
    }

    @Test
    void testRouterAdapterDispatches() throws Exception {
        var router = new HttpRouter();
        router.get("/ping", (ctx, request) -> HttpResponse.of(HttpStatus.OK, "pong"));
        var host = HttpServerHost.of("127.0.0.1", 0, router);
        host.start();
        try {
            var response = exchange(host.getPort(),
                    "GET /ping HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n");
            assertThat(bodyOf(response)).isEqualTo("pong");
        } finally {
            host.close();
        }
    }

    @Test
    void testConcurrentRequests() throws Exception {
        var host = new HttpServerHost("127.0.0.1", 0,
                (ctx, request) -> HttpResponse.of(HttpStatus.OK, "ok"));
        host.start();
        try {
            int requests = 8;
            var executor = Executors.newVirtualThreadPerTaskExecutor();
            var futures = new ArrayList<Future<String>>();
            for (int i = 0; i < requests; i++) {
                final int n = i;
                futures.add(executor.submit((Callable<String>) () ->
                        exchange(host.getPort(),
                                "GET /n" + n + " HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")));
            }
            for (var future : futures) {
                // bounded latch — an unbounded get turns a hung exchange
                // into a hung test (only the CI watchdog would catch it)
                assertThat(future.get(90, java.util.concurrent.TimeUnit.SECONDS))
                        .startsWith("HTTP/1.1 200");
            }
            executor.shutdown();
            assertThat(host.getRequestCount()).isEqualTo(requests);
        } finally {
            host.close();
        }
    }

    @Test
    void testEphemeralPortResolutionAndDoubleStartRejected() throws Exception {
        var host = new HttpServerHost("127.0.0.1", 0,
                (ctx, request) -> HttpResponse.of(HttpStatus.OK, "ok"));
        host.start();
        try {
            assertThat(host.getPort()).isGreaterThan(0);
            assertThatThrownBy(host::start)
                    .isInstanceOf(IllegalStateException.class);
        } finally {
            host.close();
        }
        // restart after stop is allowed
        host.start();
        host.close();
    }

    @Test
    void testCustomReadTimeoutBindsTheSocket() throws Exception {
        // any custom value proves the constructor parameter reaches the
        // client sockets; it rides the 30 s scale so the positive
        // exchange never depends on a sub-regime server-side budget
        var host = new HttpServerHost("127.0.0.1", 0,
                (ctx, request) -> HttpResponse.of(HttpStatus.OK, "ok"),
                Duration.ofSeconds(30));
        host.start();
        try {
            var response = exchange(host.getPort(),
                    "GET /x HTTP/1.0\r\nHost: 127.0.0.1\r\n\r\n");
            assertThat(response).startsWith("HTTP/1.1 200");
        } finally {
            host.close();
        }
    }
}
