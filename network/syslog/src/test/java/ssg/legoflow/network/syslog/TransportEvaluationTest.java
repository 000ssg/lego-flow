package ssg.legoflow.network.syslog;

import ssg.legoflow.network.syslog.protocol.Facility;
import ssg.legoflow.network.syslog.protocol.Severity;
import ssg.legoflow.network.syslog.protocol.SyslogMessage;
import ssg.legoflow.network.syslog.service.SyslogSenderService;
import ssg.legoflow.network.syslog.transport.TcpCollector;
import ssg.legoflow.network.syslog.transport.TcpSender;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Test;
import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import static org.assertj.core.api.Assertions.*;

/**
 * A/B transport evaluation for the syslog module (enforce_dpdf effort,
 * PLAN.md §4). The identical one-way telemetry workload — many small
 * messages plus a batch of ~1 KB bulk messages over one long-lived TCP
 * connection — is driven through the direct-socket branch (A:
 * {@link TcpSender}) and the DP/DF/service branch (B:
 * {@link SyslogSenderService}). Both send into the <b>same</b>
 * receiver — the socket-branch {@link TcpCollector} — so receiver cost
 * is identical and cancels out of the comparison.
 *
 * <p>Metric semantics (asymmetric by design, and why two clocks are
 * kept):
 * <ul>
 *   <li>{@code p50/p99} — time until <i>{@code send()} returns</i>.
 *       Socket branch: the blocking write's kernel handoff. Service
 *       branch: the enqueue + selector wakeup (the actual write happens
 *       on the selector thread).</li>
 *   <li>{@code drain} — time until the receiver has confirmed the last
 *       message of the run (delivery-confirmed wall clock). This is the
 *       end-to-end number: it catches the service branch's write tail
 *       that the send-side clock does not see.</li>
 * </ul>
 *
 * <p>Results are printed machine-greppable
 * ({@code EVAL syslog <branch> <metric> <value> <unit>}) and land in
 * {@code doc/plans/enforce_dpdf/WIP.md} as the evidence for the
 * keep-both-vs-service-prevailing decision (PLAN.md §2). The test
 * asserts correctness and sanity, never an A/B ordering — the numbers
 * are the evidence. Syslog is one-way fire-and-forget: no
 * request/response tail like DNS, so the expected delta is small —
 * per the owner rule, a negligible delta points at service-prevailing.
 *
 * <p>Tagged {@code transport-eval} so the measurements can be excluded
 * from a budget-constrained CI run in one place if ever needed.
 */
@Tag("transport-eval")
@Timeout(300)
class TransportEvaluationTest {

    // Workload profile: a long-lived telemetry connection — a steady
    // trickle of small records plus occasional bulk records. Kept short
    // (< 30 s per branch per PLAN §4.1).
    private static final int SMALL_MESSAGES = 2000;
    private static final int BULK_MESSAGES = 200;
    private static final int WARMUP_MESSAGES = 100;
    private static final int RUNS = 5;
    private static final int RUN_TOTAL = SMALL_MESSAGES + BULK_MESSAGES;
    private static final String BULK_PAYLOAD = "x".repeat(1000);

    @Test
    void evalSocketBranch() throws Exception {
        evaluate("socket", port -> {
            var sender = new TcpSender("127.0.0.1", port);
            return new EvaluationSender(sender::send, () -> {
                sender.close();
            });
        });
    }

    @Test
    void evalServiceBranch() throws Exception {
        var ctx = new DefaultServiceContext(ServiceUser.anonymous());
        var mgr = new SelectableChannelManager(ctx, 8192, 50);
        ctx.setAttribute("channelManager", mgr);
        mgr.startEventLoop();
        try {
            evaluate("service", port -> {
                var service = SyslogSenderService.builder("127.0.0.1", port)
                        .name("eval-syslog-sender")
                        .build();
                service.connect(ctx);
                return new EvaluationSender(service::send, () -> {
                    try { service.disconnect(ctx); } catch (Exception ignored) {}
                });
            });
        } finally {
            mgr.stopEventLoop();
            mgr.close();
        }
    }

    /**
     * Runs the workload against one sender factory with the shared
     * socket-branch collector as receiver and emits the EVAL lines.
     */
    private static void evaluate(String branch, SenderFactory factory)
            throws Exception {
        var received = new AtomicLong();
        CountDownLatch[] runLatch = new CountDownLatch[1];
        long[] target = new long[1];
        var collector = new TcpCollector(0);
        collector.start(msg -> {
            long c = received.incrementAndGet();
            if (runLatch[0] != null && c >= target[0]) {
                runLatch[0].countDown();
            }
        });
        int port = collector.localPort();
        System.out.printf("EVAL syslog %s os \"%s\"%n", branch, System.getProperty("os.name"));

        var rt = Runtime.getRuntime();
        var sender = factory.create(port);
        try {
            // Warmup: JIT hot, connection/channel state settled.
            for (int i = 0; i < WARMUP_MESSAGES; i++) {
                sender.send().accept(smallMessage(i));
            }
            awaitDelivered(received, WARMUP_MESSAGES);

            double[] throughput = new double[RUNS];
            double[] p50 = new double[RUNS];
            double[] p99 = new double[RUNS];
            double[] drain = new double[RUNS];

            for (int run = 1; run <= RUNS; run++) {
                long v0 = Thread.getAllStackTraces().size();
                long o0 = ManagementFactory.getThreadMXBean().getThreadCount();
                long h0 = rt.totalMemory() - rt.freeMemory();

                runLatch[0] = new CountDownLatch(1);
                target[0] = received.get() + RUN_TOTAL;

                long t0 = System.nanoTime();
                long[] latencies = new long[RUN_TOTAL];
                int i = 0;
                for (int j = 0; j < SMALL_MESSAGES; j++) {
                    // final copy — javac 25.0.3-tem rejects capturing the
                    // for-loop variable itself in a lambda (WIP.md D-13d),
                    // although JLS 4.12.2 says the pattern is legal.
                    final int idx = j;
                    latencies[i++] = timed(
                            () -> sender.send().accept(smallMessage(idx)),
                            branch, "small #" + j + " run " + run);
                }
                for (int j = 0; j < BULK_MESSAGES; j++) {
                    final int idx = j;
                    latencies[i++] = timed(
                            () -> sender.send().accept(bulkMessage(idx)),
                            branch, "bulk #" + j + " run " + run);
                }
                long sendDoneNs = System.nanoTime();

                // Drain: until the receiver has confirmed the last message.
                assertThat(runLatch[0].await(30, TimeUnit.SECONDS))
                        .as("receiver confirmed all %d messages (run %d)", RUN_TOTAL, run)
                        .isTrue();
                long drainNs = System.nanoTime() - sendDoneNs;

                long v1 = Thread.getAllStackTraces().size();
                long o1 = ManagementFactory.getThreadMXBean().getThreadCount();
                long h1 = rt.totalMemory() - rt.freeMemory();

                Arrays.sort(latencies);
                int n = latencies.length;
                double tp = n / ((sendDoneNs - t0) / 1e9);
                throughput[run - 1] = tp;
                p50[run - 1] = latencies[n / 2] / 1e6;
                p99[run - 1] = latencies[(int) (n * 0.99)] / 1e6;
                drain[run - 1] = drainNs / 1e6;

                System.out.printf("EVAL syslog %s throughput_r%d %.2f messages_per_s%n", branch, run, tp);
                System.out.printf("EVAL syslog %s p50_r%d %.2f ms%n", branch, run, p50[run - 1]);
                System.out.printf("EVAL syslog %s p99_r%d %.2f ms%n", branch, run, p99[run - 1]);
                System.out.printf("EVAL syslog %s drain_r%d %.2f ms%n", branch, run, drain[run - 1]);
                System.out.printf("EVAL syslog %s vthreads_delta_r%d %d threads%n", branch, run, v1 - v0);
                System.out.printf("EVAL syslog %s os_threads_delta_r%d %d threads%n", branch, run, o1 - o0);
                System.out.printf("EVAL syslog %s heap_delta_r%d %.2f MB%n", branch, run, (h1 - h0) / 1e6);
            }

            double tpMedian = median(throughput);
            double p50Median = median(p50);
            double p99Median = median(p99);
            double drainMedian = median(drain);
            System.out.printf("EVAL syslog %s throughput_median %.2f messages_per_s%n", branch, tpMedian);
            System.out.printf("EVAL syslog %s p50_median %.2f ms%n", branch, p50Median);
            System.out.printf("EVAL syslog %s p99_median %.2f ms%n", branch, p99Median);
            System.out.printf("EVAL syslog %s drain_median %.2f ms%n", branch, drainMedian);

            // Sanity — the measurement is the evidence, but a broken branch
            // must fail loudly, not publish numbers.
            assertThat(tpMedian).isPositive();
            assertThat(p99Median).isLessThan(5000);
            assertThat(drainMedian).isLessThan(5000);
            assertThat(received.get()).isGreaterThanOrEqualTo((long) WARMUP_MESSAGES + RUNS * RUN_TOTAL);
        } finally {
            sender.close();
            collector.close();
        }
    }

    /**
     * Warmup delivery gate: waits until the receiver confirms the count.
     * (Bounded poll of a confirmed counter on loopback — the per-run
     * gate below uses a latch.)
     */
    private static void awaitDelivered(AtomicLong received, long expected) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (received.get() < expected && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(received.get()).as("warmup delivery").isGreaterThanOrEqualTo(expected);
    }

    /** Times one send() call (send-side clock). */
    private static long timed(ThrowingRunnable send, String branch, String context) {
        long t0 = System.nanoTime();
        try {
            send.run();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new AssertionError(
                    "eval send failed on branch " + branch + " — " + context, e);
        }
        return System.nanoTime() - t0;
    }

    private static double median(double[] values) {
        var sorted = values.clone();
        Arrays.sort(sorted);
        return sorted[sorted.length / 2];
    }

    private static SyslogMessage smallMessage(int i) {
        return SyslogMessage.builder(Facility.DAEMON, Severity.INFO)
                .hostname("evalhost")
                .message("eval small " + i)
                .build();
    }

    private static SyslogMessage bulkMessage(int i) {
        return SyslogMessage.builder(Facility.DAEMON, Severity.INFO)
                .hostname("evalhost")
                .message(BULK_PAYLOAD + "#" + i)
                .build();
    }

    /** A branch's sender: the send() entry point + teardown. */
    private record EvaluationSender(ThrowingConsumer<SyslogMessage> send,
                                    AutoCloseable close) {}

    /** Creates a branch sender against the collector's port. */
    @FunctionalInterface
    private interface SenderFactory {
        EvaluationSender create(int port) throws Exception;
    }

    @FunctionalInterface
    private interface ThrowingConsumer<T> {
        void accept(T t) throws Exception;
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }
}
