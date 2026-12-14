package ssg.legoflow.coap;

import ssg.legoflow.coap.client.CoapClient;
import ssg.legoflow.coap.client.CoapClientConfig;
import ssg.legoflow.coap.client.CoapResponse;
import ssg.legoflow.coap.client.service.CoapClientService;
import ssg.legoflow.coap.protocol.CoapCode;
import ssg.legoflow.coap.resource.CoapExchange;
import ssg.legoflow.coap.resource.CoapResource;
import ssg.legoflow.coap.server.CoapServer;
import ssg.legoflow.coap.server.CoapServerConfig;
import ssg.legoflow.coap.server.service.CoapServerService;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Test;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A/B transport evaluation for the coap module (enforce_dpdf effort,
 * PLAN.md §4). The identical workload — a steady stream of verified
 * single-message GETs (one request/response datagram pair per exchange)
 * — is run in both directions:
 *
 * <ul>
 * <li><b>client A/B</b> — socket {@link CoapClient} vs service
 *     {@link CoapClientService} against the <b>same</b> socket-branch
 *     {@link CoapServer} peer (server cost identical, cancels out);</li>
 * <li><b>server A/B</b> — socket {@link CoapServer} vs service
 *     {@link CoapServerService} answering the <b>same</b> socket-branch
 *     {@link CoapClient} peer (client cost identical, cancels out).</li>
 * </ul>
 *
 * <p>CoAP is a per-message protocol: every exchange is a full request →
 * response round trip, so — unlike smtp/imap, whose sessions amortize the
 * handoff over many exchanges — the branch difference is measured on
 * EVERY exchange, not just the first of a session.
 *
 * <p>Results are printed machine-greppable ({@code EVAL coap
 * <branch> <metric> <value> <unit>}) and land in
 * {@code doc/plans/enforce_dpdf/WIP.md} as the evidence for the
 * keep-both-vs-service-prevailing decision (PLAN.md §2). The test
 * asserts correctness and sanity, never an A/B ordering — the numbers
 * are the evidence.
 *
 * <p>Tagged {@code transport-eval} so the measurements can be excluded
 * from a budget-constrained CI run in one place if ever needed.
 */
@Tag("transport-eval")
@Timeout(300)
class TransportEvaluationTest {

    private static final byte[] PAYLOAD = "pong".getBytes(StandardCharsets.UTF_8);

    // Workload profile: a steady stream of verified single-message GETs
    // (one round trip per exchange; CoAP has no session to amortize).
    // Kept short (< 30 s per branch per PLAN §4.1).
    private static final int GET_EXCHANGES = 500;
    private static final int WARMUP = 20;
    private static final int RUNS = 5;

    // ── Client A/B (peer: socket server) ──

    @Test
    void evalSocketClient() throws Exception {
        var server = socketServer();
        try {
            var client = socketClient(server.getPort());
            evaluate("socket-client", () -> client.get("/eval"), client::close);
        } finally {
            server.close();
        }
    }

    @Test
    void evalServiceClient() throws Exception {
        var ctx = new DefaultServiceContext(ServiceUser.anonymous());
        var mgr = new SelectableChannelManager(ctx, 8192, 50);
        ctx.setAttribute("channelManager", mgr);
        mgr.startEventLoop();
        var server = socketServer();
        try {
            var service = CoapClientService.builder("127.0.0.1", server.getPort())
                    .name("eval-coap-client")
                    .build();
            service.connect(ctx);
            var client = service.client();
            evaluate("service-client", () -> client.get("/eval"),
                    () -> service.disconnect(ctx));
        } finally {
            server.close();
            mgr.stopEventLoop();
            mgr.close();
        }
    }

    // ── Server A/B (peer: socket client, the measuring client) ──

    @Test
    void evalSocketServer() throws Exception {
        var server = socketServer();
        try {
            var client = socketClient(server.getPort());
            evaluate("socket-server", () -> client.get("/eval"), client::close);
        } finally {
            server.close();
        }
    }

    @Test
    void evalServiceServer() throws Exception {
        var ctx = new DefaultServiceContext(ServiceUser.anonymous());
        var mgr = new SelectableChannelManager(ctx, 8192, 50);
        ctx.setAttribute("channelManager", mgr);
        mgr.startEventLoop();
        var service = CoapServerService.builder(0)
                .name("eval-coap-server")
                .build();
        evalResource(service.server());
        service.connect(ctx);
        try {
            var client = socketClient(service.localPort());
            evaluate("service-server", () -> client.get("/eval"), client::close);
        } finally {
            service.disconnect(ctx);
            mgr.stopEventLoop();
            mgr.close();
        }
    }

    // ── Shared harness ──

    private static CoapServer socketServer() throws Exception {
        var server = new CoapServer(CoapServerConfig.withPort(0));
        evalResource(server);
        server.start();
        return server;
    }

    /** The verifying echo resource: GET /eval → 2.05 "pong". */
    private static void evalResource(CoapServer server) {
        server.add(new CoapResource("eval", "/eval") {
            @Override
            public void handleGet(CoapExchange exchange) {
                exchange.respond(CoapCode.CONTENT, PAYLOAD, 0);
            }
        });
    }

    /** The measuring socket-branch client (identical in both A/B pairs). */
    private static CoapClient socketClient(int port) throws Exception {
        var config = new CoapClientConfig("127.0.0.1", port, 2000, 4, 512);
        return new CoapClient(config);
    }

    /**
     * Runs the workload through one measuring client against the shared
     * peer and emits the EVAL lines.
     */
    private static void evaluate(String branch, Exchange exchange,
                                 AutoCloseable teardown) throws Exception {
        System.out.printf("EVAL coap %s os \"%s\"%n", branch, System.getProperty("os.name"));

        var rt = Runtime.getRuntime();
        try {
            // Warmup: JIT hot, channel/thread state settled.
            for (int i = 0; i < WARMUP; i++) {
                exchange.send();
            }

            double[] throughput = new double[RUNS];
            double[] p50 = new double[RUNS];
            double[] p99 = new double[RUNS];

            for (int run = 1; run <= RUNS; run++) {
                long v0 = Thread.getAllStackTraces().size();
                long o0 = ManagementFactory.getThreadMXBean().getThreadCount();
                long h0 = rt.totalMemory() - rt.freeMemory();

                long t0 = System.nanoTime();
                long[] latencies = new long[GET_EXCHANGES];
                int i = 0;
                for (int j = 0; j < GET_EXCHANGES; j++) {
                    // final copy — javac rejects capturing the for-loop
                    // variable itself in a lambda (WIP.md D-13d).
                    final int idx = j;
                    latencies[i++] = timed(exchange, branch, "get #" + idx + " run " + run);
                }
                long fetchDoneNs = System.nanoTime();

                long v1 = Thread.getAllStackTraces().size();
                long o1 = ManagementFactory.getThreadMXBean().getThreadCount();
                long h1 = rt.totalMemory() - rt.freeMemory();

                Arrays.sort(latencies);
                int n = latencies.length;
                double tp = n / ((fetchDoneNs - t0) / 1e9);
                throughput[run - 1] = tp;
                p50[run - 1] = latencies[n / 2] / 1e6;
                p99[run - 1] = latencies[(int) (n * 0.99)] / 1e6;

                System.out.printf("EVAL coap %s throughput_r%d %.2f gets_per_s%n", branch, run, tp);
                System.out.printf("EVAL coap %s p50_r%d %.2f ms%n", branch, run, p50[run - 1]);
                System.out.printf("EVAL coap %s p99_r%d %.2f ms%n", branch, run, p99[run - 1]);
                System.out.printf("EVAL coap %s vthreads_delta_r%d %d threads%n", branch, run, v1 - v0);
                System.out.printf("EVAL coap %s os_threads_delta_r%d %d threads%n", branch, run, o1 - o0);
                System.out.printf("EVAL coap %s heap_delta_r%d %.2f MB%n", branch, run, (h1 - h0) / 1e6);
            }

            double tpMedian = median(throughput);
            double p50Median = median(p50);
            double p99Median = median(p99);
            System.out.printf("EVAL coap %s throughput_median %.2f gets_per_s%n", branch, tpMedian);
            System.out.printf("EVAL coap %s p50_median %.2f ms%n", branch, p50Median);
            System.out.printf("EVAL coap %s p99_median %.2f ms%n", branch, p99Median);

            // Sanity — the measurement is the evidence, but a broken branch
            // must fail loudly, not publish numbers.
            assertThat(tpMedian).isPositive();
            assertThat(p99Median).isLessThan(1000);
            // One more verified GET: the shape of a correct answer.
            exchange.send();
        } finally {
            try { teardown.close(); } catch (Exception ignored) {}
        }
    }

    /** Times one exchange, verifies the payload, and fails the run if it throws. */
    private static long timed(Exchange exchange, String branch, String context) {
        long t0 = System.nanoTime();
        try {
            var response = exchange.send();
            if (response == null || !response.isSuccess()
                    || !response.code().equals(CoapCode.CONTENT)
                    || !Arrays.equals(response.payload(), PAYLOAD)) {
                throw new AssertionError(
                        "eval GET returned no verified data on branch " + branch + " — " + context);
            }
        } catch (AssertionError e) {
            throw e;
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new AssertionError(
                    "eval exchange failed on branch " + branch + " — " + context, e);
        }
        return System.nanoTime() - t0;
    }

    private static double median(double[] values) {
        var sorted = values.clone();
        Arrays.sort(sorted);
        return sorted[sorted.length / 2];
    }

    /** A measuring client: the one verified GET shape + nothing else. */
    @FunctionalInterface
    private interface Exchange {
        CoapResponse send() throws Exception;
    }
}
