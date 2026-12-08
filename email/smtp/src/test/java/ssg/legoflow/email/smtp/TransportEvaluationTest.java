package ssg.legoflow.email.smtp;

import ssg.legoflow.email.smtp.client.SmtpClient;
import ssg.legoflow.email.smtp.client.SmtpClientConfig;
import ssg.legoflow.email.smtp.server.InMemoryMessageStore;
import ssg.legoflow.email.smtp.server.SmtpServer;
import ssg.legoflow.email.smtp.service.SmtpClientService;
import ssg.legoflow.email.smtp.service.SmtpServerService;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Test;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A/B transport evaluation for the smtp module (enforce_dpdf effort,
 * PLAN.md §4). The identical send workload — a steady stream of full
 * mail transactions (MAIL FROM → RCPT TO → DATA → dot-stuffed body →
 * 250 reply) on one persistent connection — is run in both directions:
 *
 * <ul>
 * <li><b>client A/B</b> — socket {@link SmtpClient} vs service
 *     {@link SmtpClientService} against the <b>same</b> socket-branch
 *     {@link SmtpServer} peer (server cost identical, cancels out);</li>
 * <li><b>server A/B</b> — socket {@link SmtpServer} vs service
 *     {@link SmtpServerService} answering the <b>same</b> socket-branch
 *     {@link SmtpClient} peer (client cost identical, cancels out).</li>
 * </ul>
 *
 * <p>Results are printed machine-greppable ({@code EVAL smtp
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

    private static final String SENDER = "eval@example.com";
    private static final String RCPT = "sink@example.com";

    // Workload profile: mail submission — a steady stream of full send
    // transactions (heavier than a point lookup: multiple command
    // round trips + a multi-line reply per exchange). Kept short
    // (< 30 s per branch per PLAN §4.1).
    private static final int SEND_EXCHANGES = 500;
    private static final int RUN_TOTAL = SEND_EXCHANGES;
    private static final int WARMUP = 20;
    private static final int RUNS = 5;

    // ── Client A/B (peer: socket server) ──

    @Test
    void evalSocketClient() throws Exception {
        var server = new SmtpServer("localhost", 0);
        server.setMessageStore(new InMemoryMessageStore());
        server.start();
        try {
            var client = socketClient(server.getPort());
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
        var server = new SmtpServer("localhost", 0);
        server.setMessageStore(new InMemoryMessageStore());
        server.start();
        try {
            var service = SmtpClientService.builder("127.0.0.1", server.getPort())
                    .name("eval-smtp-client")
                    .connectTimeout(3000)
                    .readTimeout(5000)
                    .build();
            service.connect(ctx);
            var client = service.client();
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
        var server = new SmtpServer("localhost", 0);
        server.setMessageStore(new InMemoryMessageStore());
        server.start();
        try {
            var client = socketClient(server.getPort());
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
        var server = SmtpServerService.builder("127.0.0.1", 0, new InMemoryMessageStore())
                .name("eval-smtp-server")
                .build();
        server.connect(ctx);
        try {
            var client = socketClient(server.localPort());
            evaluate("service-server", exchangeClient(client), client::close);
        } finally {
            server.disconnect(ctx);
            mgr.stopEventLoop();
            mgr.close();
        }
    }

    // ── Shared harness ──

    /** The measuring socket-branch client (identical in both A/B pairs). */
    private static SmtpClient socketClient(int port) throws Exception {
        var config = SmtpClientConfig.builder("127.0.0.1", port)
                .connectTimeout(java.time.Duration.ofSeconds(3))
                .readTimeout(java.time.Duration.ofSeconds(5))
                .build();
        var client = new SmtpClient(config);
        client.connect();
        return client;
    }

    /** The identical exchange shape for both client branches: one full send. */
    private static ExchangeClient exchangeClient(SmtpClient client) {
        return new ExchangeClient(
                () -> {
                    // One full mail transaction: MAIL FROM → RCPT TO →
                    // DATA → dot-stuffed body → 250 reply (verified).
                    var reply = client.send(SENDER, List.of(RCPT),
                            "Subject: eval\r\nFrom: " + SENDER + "\r\nTo: " + RCPT + "\r\n\r\nBody");
                    if (reply.code() != 250) {
                        throw new AssertionError(
                                "send rejected: " + reply.code() + " " + reply.text());
                    }
                    return reply;
                });
    }

    /**
     * Runs the workload through one measuring client against the shared
     * peer and emits the EVAL lines.
     */
    private static void evaluate(String branch, ExchangeClient client,
                                 AutoCloseable teardown) throws Exception {
        System.out.printf("EVAL smtp %s os \"%s\"%n", branch, System.getProperty("os.name"));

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
                long[] latencies = new long[RUN_TOTAL];
                int i = 0;
                for (int j = 0; j < SEND_EXCHANGES; j++) {
                    // final copy — javac rejects capturing the for-loop
                    // variable itself in a lambda (WIP.md D-13d).
                    final int idx = j;
                    latencies[i++] = timed(client.send(), branch, "send #" + idx + " run " + run);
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

                System.out.printf("EVAL smtp %s throughput_r%d %.2f sends_per_s%n", branch, run, tp);
                System.out.printf("EVAL smtp %s p50_r%d %.2f ms%n", branch, run, p50[run - 1]);
                System.out.printf("EVAL smtp %s p99_r%d %.2f ms%n", branch, run, p99[run - 1]);
                System.out.printf("EVAL smtp %s vthreads_delta_r%d %d threads%n", branch, run, v1 - v0);
                System.out.printf("EVAL smtp %s os_threads_delta_r%d %d threads%n", branch, run, o1 - o0);
                System.out.printf("EVAL smtp %s heap_delta_r%d %.2f MB%n", branch, run, (h1 - h0) / 1e6);
            }

            double tpMedian = median(throughput);
            double p50Median = median(p50);
            double p99Median = median(p99);
            System.out.printf("EVAL smtp %s throughput_median %.2f sends_per_s%n", branch, tpMedian);
            System.out.printf("EVAL smtp %s p50_median %.2f ms%n", branch, p50Median);
            System.out.printf("EVAL smtp %s p99_median %.2f ms%n", branch, p99Median);

            // Sanity — the measurement is the evidence, but a broken branch
            // must fail loudly, not publish numbers.
            assertThat(tpMedian).isPositive();
            assertThat(p99Median).isLessThan(1000);
            // One more verified send: the shape of a correct answer.
            var finalReply = (ssg.legoflow.email.smtp.protocol.SmtpReply) client.send().get();
            assertThat(finalReply.code()).isEqualTo(250);
        } finally {
            try { teardown.close(); } catch (Exception ignored) {}
        }
    }

    /** Times one exchange and fails the run if it throws. */
    private static long timed(SupplierThrows<Object> exchange, String branch, String context) {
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
    private record ExchangeClient(SupplierThrows<Object> send) {
    }

    @FunctionalInterface
    private interface SupplierThrows<T> {
        T get() throws Exception;
    }
}
