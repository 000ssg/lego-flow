package ssg.legoflow.database.redis;

import ssg.legoflow.database.redis.client.RedisClient;
import ssg.legoflow.database.redis.protocol.RespType;
import ssg.legoflow.database.redis.server.RedisServer;
import ssg.legoflow.database.redis.service.RedisClientService;
import ssg.legoflow.database.redis.service.RedisServerService;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Test;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import static org.assertj.core.api.Assertions.*;

/**
 * A/B transport evaluation for the redis module (enforce_dpdf effort,
 * PLAN.md §4). The identical OLTP-polling workload — a steady stream of
 * point GETs (value-verified) plus lighter SETs on one persistent
 * connection — is run in both directions:
 *
 * <ul>
 * <li><b>client A/B</b> — socket {@link RedisClient} vs service
 *     {@link RedisClientService} against the <b>same</b> socket-branch
 *     {@link RedisServer} peer (server cost identical, cancels out);</li>
 * <li><b>server A/B</b> — socket {@link RedisServer} vs service
 *     {@link RedisServerService} answering the <b>same</b> socket-branch
 *     {@link RedisClient} peer (client cost identical, cancels out).</li>
 * </ul>
 *
 * <p>Results are printed machine-greppable ({@code EVAL redis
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

    // Workload profile: the typical OLTP polling mix — a steady stream
    // of point lookups plus lighter writes. Kept short (< 30 s per
    // branch per PLAN §4.1).
    private static final int READ_EXCHANGES = 400;
    private static final int WRITE_EXCHANGES = 100;
    private static final int RUN_TOTAL = READ_EXCHANGES + WRITE_EXCHANGES;
    private static final int WARMUP = 20;
    private static final int RUNS = 5;
    private static final int KEYS = 97;

    // ── Client A/B (peer: socket server) ──

    @Test
    void evalSocketClient() throws Exception {
        var server = new RedisServer();
        server.start(0);
        try {
            var client = new RedisClient("127.0.0.1", server.port());
            client.connect();
            seed(client);
            evaluate("socket-client", exchangeClient(client), client::close);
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
        var server = new RedisServer();
        server.start(0);
        try {
            var service = RedisClientService.builder("127.0.0.1", server.port())
                    .name("eval-redis-client")
                    .connectTimeout(3000)
                    .readTimeout(5000)
                    .build();
            service.connect(ctx);
            var client = service.client();
            seed(client);
            evaluate("service-client", exchangeClient(client),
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
        var server = new RedisServer();
        server.start(0);
        try {
            var client = new RedisClient("127.0.0.1", server.port());
            client.connect();
            seed(client);
            evaluate("socket-server", exchangeClient(client), client::close);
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
        var server = RedisServerService.builder("127.0.0.1", 0)
                .name("eval-redis-server")
                .build();
        server.connect(ctx);
        try {
            var client = new RedisClient("127.0.0.1", server.localPort());
            client.connect();
            seed(client);
            evaluate("service-server", exchangeClient(client), client::close);
        } finally {
            server.disconnect(ctx);
            mgr.stopEventLoop();
            mgr.close();
        }
    }

    // ── Shared harness ──

    /** Seeds the 97 point-lookup keys the workload targets. */
    private static void seed(RedisClient client) throws Exception {
        for (int i = 0; i < KEYS; i++) {
            assertThat(client.set("k" + i, "v" + i)).isEqualTo("OK");
        }
    }

    /** The identical exchange shapes for both client branches. */
    private static ExchangeClient exchangeClient(RedisClient client) {
        return new ExchangeClient(
                () -> {
                    // Point lookup: returns the seeded value (verified).
                    final int i = Math.abs((int) (System.nanoTime() % KEYS));
                    final String value = client.get("k" + i);
                    if (!("v" + i).equals(value)) {
                        throw new AssertionError(
                                "point GET k" + i + " returned " + value + ", expected v" + i);
                    }
                    return value;
                },
                () -> {
                    final int i = Math.abs((int) (System.nanoTime() % 1000));
                    RespType response = client.execute("SET", "w" + i, "x");
                    if (!"OK".equals(RedisClient.extractString(response))) {
                        throw new AssertionError("SET did not return OK: " + response);
                    }
                    return response;
                });
    }

    /**
     * Runs the workload through one measuring client against the shared
     * peer and emits the EVAL lines.
     */
    private static void evaluate(String branch, ExchangeClient client,
                                 AutoCloseable teardown) throws Exception {
        System.out.printf("EVAL redis %s os \"%s\"%n", branch, System.getProperty("os.name"));

        var rt = Runtime.getRuntime();
        try {
            // Warmup: JIT hot, channel/thread state settled.
            for (int i = 0; i < WARMUP; i++) {
                client.read().get();
            }
            client.write().get();

            double[] throughput = new double[RUNS];
            double[] p50 = new double[RUNS];
            double[] p99 = new double[RUNS];

            for (int run = 1; run <= RUNS; run++) {
                long v0 = Thread.getAllStackTraces().size();
                long o0 = ManagementFactory.getThreadMXBean().getThreadCount();
                long h0 = rt.totalMemory() - rt.freeMemory();

                long t0 = System.nanoTime();
                long[] latencies = new long[RUN_TOTAL];
                int i = 0;
                for (int j = 0; j < READ_EXCHANGES; j++) {
                    // final copy — javac rejects capturing the for-loop
                    // variable itself in a lambda (WIP.md D-13d).
                    final int idx = j;
                    latencies[i++] = timed(client.read(), branch, "read #" + idx + " run " + run, true);
                }
                for (int j = 0; j < WRITE_EXCHANGES; j++) {
                    final int idx = j;
                    latencies[i++] = timed(client.write(), branch, "write #" + idx + " run " + run, false);
                }
                long sendDoneNs = System.nanoTime();

                long v1 = Thread.getAllStackTraces().size();
                long o1 = ManagementFactory.getThreadMXBean().getThreadCount();
                long h1 = rt.totalMemory() - rt.freeMemory();

                Arrays.sort(latencies);
                int n = latencies.length;
                double tp = n / ((sendDoneNs - t0) / 1e9);
                throughput[run - 1] = tp;
                p50[run - 1] = latencies[n / 2] / 1e6;
                p99[run - 1] = latencies[(int) (n * 0.99)] / 1e6;

                System.out.printf("EVAL redis %s throughput_r%d %.2f exchanges_per_s%n", branch, run, tp);
                System.out.printf("EVAL redis %s p50_r%d %.2f ms%n", branch, run, p50[run - 1]);
                System.out.printf("EVAL redis %s p99_r%d %.2f ms%n", branch, run, p99[run - 1]);
                System.out.printf("EVAL redis %s vthreads_delta_r%d %d threads%n", branch, run, v1 - v0);
                System.out.printf("EVAL redis %s os_threads_delta_r%d %d threads%n", branch, run, o1 - o0);
                System.out.printf("EVAL redis %s heap_delta_r%d %.2f MB%n", branch, run, (h1 - h0) / 1e6);
            }

            double tpMedian = median(throughput);
            double p50Median = median(p50);
            double p99Median = median(p99);
            System.out.printf("EVAL redis %s throughput_median %.2f exchanges_per_s%n", branch, tpMedian);
            System.out.printf("EVAL redis %s p50_median %.2f ms%n", branch, p50Median);
            System.out.printf("EVAL redis %s p99_median %.2f ms%n", branch, p99Median);

            // Sanity — the measurement is the evidence, but a broken branch
            // must fail loudly, not publish numbers.
            assertThat(tpMedian).isPositive();
            assertThat(p99Median).isLessThan(5000);
            // One more verified read: the shape of a correct answer.
            final String finalRead = (String) client.read().get();
            assertThat(finalRead).startsWith("v");
        } finally {
            try { teardown.close(); } catch (Exception ignored) {}
        }
    }

    /** Times one exchange and fails the run if it throws. */
    private static long timed(SupplierThrows<Object> exchange, String branch, String context,
                              boolean verifyResult) {
        long t0 = System.nanoTime();
        try {
            var result = exchange.get();
            if (verifyResult && result == null) {
                throw new AssertionError(
                        "null result on branch " + branch + " — " + context);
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

    /** A measuring client: the two exchange shapes + nothing else. */
    private record ExchangeClient(
            SupplierThrows<Object> read,
            SupplierThrows<Object> write) {
    }

    @FunctionalInterface
    private interface SupplierThrows<T> {
        T get() throws Exception;
    }
}
