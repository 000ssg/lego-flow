package ssg.legoflow.database.mysql;

import ssg.legoflow.database.mysql.client.MysqlClient;
import ssg.legoflow.database.mysql.client.MysqlResult;
import ssg.legoflow.database.mysql.client.service.MysqlClientService;
import ssg.legoflow.database.mysql.protocol.ColumnType;
import ssg.legoflow.database.mysql.server.MysqlServer;
import ssg.legoflow.database.mysql.server.MysqlServerService;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Test;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.LinkedHashMap;
import static org.assertj.core.api.Assertions.*;

/**
 * A/B transport evaluation for the mysql module (enforce_dpdf effort,
 * PLAN.md §4). The identical OLTP-polling workload — a steady stream of
 * single-row point queries plus periodic single-row inserts on one
 * persistent connection — is run in both directions:
 *
 * <ul>
 * <li><b>client A/B</b> — socket {@link MysqlClient} vs service
 *     {@link MysqlClientService} against the <b>same</b> socket-branch
 *     {@link MysqlServer} peer (server cost identical, cancels out);</li>
 * <li><b>server A/B</b> — socket {@link MysqlServer} vs service
 *     {@link MysqlServerService} answering the <b>same</b> socket-branch
 *     {@link MysqlClient} peer (client cost identical, cancels out).</li>
 * </ul>
 *
 * <p>Results are printed machine-greppable ({@code EVAL mysql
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
    // of single-row point queries (lookups) plus lighter single-row
    // inserts. Kept short (< 30 s per branch per PLAN §4.1).
    private static final int READ_EXCHANGES = 400;
    private static final int WRITE_EXCHANGES = 100;
    private static final int RUN_TOTAL = READ_EXCHANGES + WRITE_EXCHANGES;
    private static final int WARMUP = 20;
    private static final int RUNS = 5;

    // ── Client A/B (peer: socket server) ──

    @Test
    void evalSocketClient() throws Exception {
        var server = seededServer();
        try {
            var client = MysqlClient.connect("127.0.0.1", server.actualPort(), "test", "test", "testdb");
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
        var server = seededServer();
        try {
            var service = MysqlClientService.builder("127.0.0.1", server.actualPort())
                    .username("test").password("test").database("testdb")
                    .name("eval-mysql-client")
                    .connectTimeout(3000)
                    .readTimeout(5000)
                    .build();
            service.connect(ctx);
            evaluate("service-client", exchangeClient(service.client()),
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
        var server = seededServer();
        try {
            var client = MysqlClient.connect("127.0.0.1", server.actualPort(), "test", "test", "testdb");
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
        var server = MysqlServerService.builder("127.0.0.1", 0)
                .name("eval-mysql-server")
                .build();
        seedCore(server.server());
        server.connect(ctx);
        try {
            var client = MysqlClient.connect("127.0.0.1", server.localPort(), "test", "test", "testdb");
            evaluate("service-server", exchangeClient(client), client::close);
        } finally {
            server.disconnect(ctx);
            mgr.stopEventLoop();
            mgr.close();
        }
    }

    // ── Shared harness ──

    /** A socket-branch peer server with the eval workload tables. */
    private static MysqlServer seededServer() throws Exception {
        var server = new MysqlServer("127.0.0.1", 0);
        seedCore(server);
        server.start();
        return server;
    }

    /** Creates the user/database/tables the workload needs (branch-neutral). */
    private static void seedCore(MysqlServer server) {
        server.addUser("test", "test");
        var db = server.createDatabase("testdb");
        var cols = new LinkedHashMap<String, ColumnType>();
        // MySQL's 4-byte INT is type code LONG (0x03).
        cols.put("id", ColumnType.LONG);
        // 97 rows — the point query targets id = nanoTime % 97 + 1.
        var t = db.createTable("t", cols) ? db.getTable("t") : null;
        for (int id = 1; id <= 97; id++) {
            t.insert(java.util.Map.of("id", String.valueOf(id)));
        }
        db.createTable("w", cols);
    }

    /** The identical exchange shapes for both client branches. */
    private static ExchangeClient exchangeClient(MysqlClient client) {
        return new ExchangeClient(
                () -> {
                    // Point query: returns a single row with id = the
                    // value sent (verified in the sanity check).
                    final int id = Math.abs((int) (System.nanoTime() % 97)) + 1;
                    MysqlResult r = client.query("SELECT id FROM t WHERE id = " + id);
                    if (!r.next() || r.getInt("id") != id) {
                        throw new AssertionError("point query returned a wrong row for id " + id);
                    }
                    return r;
                },
                () -> {
                    long affected = client.execute(
                            "INSERT INTO w (id) VALUES (" + (Math.abs((int) (System.nanoTime() % 1000))) + ")");
                    if (affected != 1) {
                        throw new AssertionError("insert did not affect one row: " + affected);
                    }
                    return affected;
                });
    }

    /**
     * Runs the workload through one measuring client against the shared
     * peer and emits the EVAL lines.
     */
    private static void evaluate(String branch, ExchangeClient client,
                                 AutoCloseable teardown) throws Exception {
        System.out.printf("EVAL mysql %s os \"%s\"%n", branch, System.getProperty("os.name"));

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

                System.out.printf("EVAL mysql %s throughput_r%d %.2f exchanges_per_s%n", branch, run, tp);
                System.out.printf("EVAL mysql %s p50_r%d %.2f ms%n", branch, run, p50[run - 1]);
                System.out.printf("EVAL mysql %s p99_r%d %.2f ms%n", branch, run, p99[run - 1]);
                System.out.printf("EVAL mysql %s vthreads_delta_r%d %d threads%n", branch, run, v1 - v0);
                System.out.printf("EVAL mysql %s os_threads_delta_r%d %d threads%n", branch, run, o1 - o0);
                System.out.printf("EVAL mysql %s heap_delta_r%d %.2f MB%n", branch, run, (h1 - h0) / 1e6);
            }

            double tpMedian = median(throughput);
            double p50Median = median(p50);
            double p99Median = median(p99);
            System.out.printf("EVAL mysql %s throughput_median %.2f exchanges_per_s%n", branch, tpMedian);
            System.out.printf("EVAL mysql %s p50_median %.2f ms%n", branch, p50Median);
            System.out.printf("EVAL mysql %s p99_median %.2f ms%n", branch, p99Median);

            // Sanity — the measurement is the evidence, but a broken branch
            // must fail loudly, not publish numbers.
            assertThat(tpMedian).isPositive();
            assertThat(p99Median).isLessThan(5000);
            // The exchange lambda already consumed the row (MysqlResult is
            // a cursor) and verified its value — assert the shape here.
            MysqlResult finalRead = (MysqlResult) client.read().get();
            assertThat(finalRead.rowCount()).isEqualTo(1);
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
