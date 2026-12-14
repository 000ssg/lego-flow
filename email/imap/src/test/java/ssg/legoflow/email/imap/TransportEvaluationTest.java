package ssg.legoflow.email.imap;

import ssg.legoflow.email.imap.client.ImapClient;
import ssg.legoflow.email.imap.client.ImapClientConfig;
import ssg.legoflow.email.imap.server.ImapServer;
import ssg.legoflow.email.imap.server.InMemoryMailStore;
import ssg.legoflow.email.imap.service.ImapClientService;
import ssg.legoflow.email.imap.service.ImapServerService;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Test;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Set;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A/B transport evaluation for the imap module (enforce_dpdf effort,
 * PLAN.md §4). The identical workload — a steady stream of verified
 * single-message FETCHes (one untagged FETCH line + the tagged reply per
 * exchange) on one persistent SELECTed connection — is run in both
 * directions:
 *
 * <ul>
 * <li><b>client A/B</b> — socket {@link ImapClient} vs service
 *     {@link ImapClientService} against the <b>same</b> socket-branch
 *     {@link ImapServer} peer (server cost identical, cancels out);</li>
 * <li><b>server A/B</b> — socket {@link ImapServer} vs service
 *     {@link ImapServerService} answering the <b>same</b> socket-branch
 *     {@link ImapClient} peer (client cost identical, cancels out).</li>
 * </ul>
 *
 * <p>Results are printed machine-greppable ({@code EVAL imap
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

    private static final String USER = "evaluser";
    private static final String PASS = "evalpass";
    private static final byte[] MESSAGE =
            "Subject: eval\r\nFrom: eval@example.com\r\n\r\nBody".getBytes(StandardCharsets.UTF_8);

    // Workload profile: mailbox access — a steady stream of verified
    // single-message FETCHes on a selected mailbox (one round trip per
    // exchange; the SELECT is setup, not part of the timed loop). Kept
    // short (< 30 s per branch per PLAN §4.1).
    private static final int FETCH_EXCHANGES = 500;
    private static final int WARMUP = 20;
    private static final int RUNS = 5;

    // ── Client A/B (peer: socket server) ──

    @Test
    void evalSocketClient() throws Exception {
        var server = socketServer();
        try {
            var client = socketClient(server.port());
            client.select("INBOX");
            evaluate("socket-client", exchange(client), client::close);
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
            var service = ImapClientService.builder("127.0.0.1", server.port())
                    .auth(USER, PASS)
                    .name("eval-imap-client")
                    .connectTimeout(3000)
                    .readTimeout(5000)
                    .build();
            service.connect(ctx);
            var client = service.client();
            client.select("INBOX");
            evaluate("service-client", exchange(client),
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
            var client = socketClient(server.port());
            client.select("INBOX");
            evaluate("socket-server", exchange(client), client::close);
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
        var store = evalStore();
        var server = ImapServerService.builder("127.0.0.1", 0, store)
                .name("eval-imap-server")
                .build();
        server.connect(ctx);
        try {
            var client = socketClient(server.localPort());
            client.select("INBOX");
            evaluate("service-server", exchange(client), client::close);
        } finally {
            server.disconnect(ctx);
            mgr.stopEventLoop();
            mgr.close();
        }
    }

    // ── Shared harness ──

    /** The shared server core's store: one user, one seeded message. */
    private static InMemoryMailStore evalStore() {
        var store = new InMemoryMailStore().addUser(USER, PASS);
        store.getMailbox("INBOX").append(MESSAGE, Set.of(), Instant.now());
        return store;
    }

    private static ImapServer socketServer() throws Exception {
        var server = new ImapServer("localhost", 0, evalStore());
        server.start();
        return server;
    }

    /** The measuring socket-branch client (identical in both A/B pairs). */
    private static ImapClient socketClient(int port) throws Exception {
        var config = ImapClientConfig.builder("127.0.0.1", port)
                .credentials(USER, PASS)
                .connectTimeout(Duration.ofSeconds(3))
                .readTimeout(Duration.ofSeconds(5))
                .build();
        var client = new ImapClient(config);
        client.connect();
        if (!client.login()) {
            throw new AssertionError("eval socket client login failed");
        }
        return client;
    }

    /** The identical exchange shape for both client branches: one verified FETCH. */
    private static ExchangeClient exchange(ImapClient client) {
        return new ExchangeClient(
                () -> {
                    // One FETCH of the single seeded message: the result
                    // must carry verified data (the seeded byte length).
                    var results = client.fetch("1", "(FLAGS RFC822.SIZE)");
                    if (results.isEmpty() || results.get(0).size() != MESSAGE.length) {
                        throw new AssertionError(
                                "fetch returned no verified data: " + results.size() + " results");
                    }
                    return results;
                });
    }

    /**
     * Runs the workload through one measuring client against the shared
     * peer and emits the EVAL lines.
     */
    private static void evaluate(String branch, ExchangeClient client,
                                 AutoCloseable teardown) throws Exception {
        System.out.printf("EVAL imap %s os \"%s\"%n", branch, System.getProperty("os.name"));

        var rt = Runtime.getRuntime();
        try {
            // Warmup: JIT hot, channel/thread state settled.
            for (int i = 0; i < WARMUP; i++) {
                client.send().get();
            }

            double[] throughput = new double[RUNS];
            double[] p50 = new double[RUNS];
            double[] p99 = new double[RUNS];

            for (int run = 1; run <= RUNS; run++) {
                long v0 = Thread.getAllStackTraces().size();
                long o0 = ManagementFactory.getThreadMXBean().getThreadCount();
                long h0 = rt.totalMemory() - rt.freeMemory();

                long t0 = System.nanoTime();
                long[] latencies = new long[FETCH_EXCHANGES];
                int i = 0;
                for (int j = 0; j < FETCH_EXCHANGES; j++) {
                    // final copy — javac rejects capturing the for-loop
                    // variable itself in a lambda (WIP.md D-13d).
                    final int idx = j;
                    latencies[i++] = timed(client.send(), branch, "fetch #" + idx + " run " + run);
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

                System.out.printf("EVAL imap %s throughput_r%d %.2f fetches_per_s%n", branch, run, tp);
                System.out.printf("EVAL imap %s p50_r%d %.2f ms%n", branch, run, p50[run - 1]);
                System.out.printf("EVAL imap %s p99_r%d %.2f ms%n", branch, run, p99[run - 1]);
                System.out.printf("EVAL imap %s vthreads_delta_r%d %d threads%n", branch, run, v1 - v0);
                System.out.printf("EVAL imap %s os_threads_delta_r%d %d threads%n", branch, run, o1 - o0);
                System.out.printf("EVAL imap %s heap_delta_r%d %.2f MB%n", branch, run, (h1 - h0) / 1e6);
            }

            double tpMedian = median(throughput);
            double p50Median = median(p50);
            double p99Median = median(p99);
            System.out.printf("EVAL imap %s throughput_median %.2f fetches_per_s%n", branch, tpMedian);
            System.out.printf("EVAL imap %s p50_median %.2f ms%n", branch, p50Median);
            System.out.printf("EVAL imap %s p99_median %.2f ms%n", branch, p99Median);

            // Sanity — the measurement is the evidence, but a broken branch
            // must fail loudly, not publish numbers.
            assertThat(tpMedian).isPositive();
            assertThat(p99Median).isLessThan(1000);
            // One more verified fetch: the shape of a correct answer.
            var finalResults = client.send().get();
            assertThat(finalResults).hasSize(1);
            assertThat(finalResults.get(0).size()).isEqualTo(MESSAGE.length);
        } finally {
            try { teardown.close(); } catch (Exception ignored) {}
        }
    }

    /** Times one exchange and fails the run if it throws. */
    private static <T> long timed(SupplierThrows<T> exchange, String branch, String context) {
        long t0 = System.nanoTime();
        try {
            exchange.get();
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

    /** A measuring client: the one exchange shape + nothing else. */
    private record ExchangeClient(SupplierThrows<java.util.List<ssg.legoflow.email.imap.client.FetchResult>> send) {
    }

    @FunctionalInterface
    private interface SupplierThrows<T> {
        T get() throws Exception;
    }
}
