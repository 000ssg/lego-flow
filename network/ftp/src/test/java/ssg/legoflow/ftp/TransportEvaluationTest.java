package ssg.legoflow.ftp;

import ssg.legoflow.ftp.client.FtpClient;
import ssg.legoflow.ftp.client.service.FtpClientService;
import ssg.legoflow.ftp.server.FtpServer;
import ssg.legoflow.ftp.server.FtpServerConfig;
import ssg.legoflow.ftp.server.InMemoryFileSystem;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Test;
import java.io.ByteArrayInputStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import static org.assertj.core.api.Assertions.*;

/**
 * A/B transport evaluation for the ftp module (enforce_dpdf effort,
 * PLAN.md §4). The identical mixed dual-channel workload — many small
 * NLST command/data round trips plus a batch of 256 KiB STOR uploads —
 * is driven through the direct-socket branch (A: {@link FtpClient}) and
 * the DP/DF/service branch (B: {@link FtpClientService}) against the
 * <b>same</b> peer (the socket-branch {@link FtpServer}), so server cost
 * is identical and cancels out of the comparison.
 *
 * <p>FTP is the dual-channel protocol: every NLST/STOR round trip opens a
 * short-lived data connection (passive), so this workload measures the
 * per-transfer channel setup/teardown as well as the control exchange —
 * the cost that decides whether the service branch's auxiliary-channel
 * path (manager register/unregister + selector) pays for itself against
 * raw ServerSocket/Socket.
 *
 * <p>Results are printed machine-greppable
 * ({@code EVAL ftp <branch> <metric> <value> <unit>}) and land in
 * {@code doc/plans/enforce_dpdf/WIP.md} as the evidence for the
 * keep-both-vs-service-prevailing decision (PLAN.md §2). The test asserts
 * correctness and sanity, never an A/B ordering — the numbers are the
 * evidence.
 *
 * <p>Tagged {@code transport-eval} so the measurements can be excluded
 * from a budget-constrained CI run in one place if ever needed.
 */
@Tag("transport-eval")
@Timeout(300)
class TransportEvaluationTest {

    // Workload profile: the typical FTP session mix — a steady stream of
    // small directory listings (each a control command + a short-lived
    // passive data connection) plus occasional bulk uploads. Kept short
    // (< 30 s per branch per PLAN §4.1).
    private static final int NLST_EXCHANGES = 300;
    private static final int STOR_EXCHANGES = 10;
    private static final int RUN_TOTAL = NLST_EXCHANGES + STOR_EXCHANGES;
    private static final int WARMUP_NLST = 20;
    private static final int RUNS = 5;
    private static final byte[] UPLOAD = payload(42, 256 * 1024);

    @Test
    void evalSocketBranch() throws Exception {
        evaluate("socket", port -> {
            var client = new FtpClient();
            client.connect("127.0.0.1", port);
            client.login("user", "pass");
            return new EvalClient(client, () -> {
                try { client.disconnect(); } catch (Exception ignored) {}
            });
        });
    }

    @Test
    void evalServiceBranch() throws Exception {
        var ctx = new DefaultServiceContext(ServiceUser.anonymous());
        // P0-2: no-timeout select mode (the new default for data selection) —
        // the baseline row of this eval ran on the bounded 50 ms poll.
        var mgr = new SelectableChannelManager(ctx, 8192, SelectableChannelManager.NO_TIMEOUT_SELECT);
        ctx.setAttribute("channelManager", mgr);
        mgr.startEventLoop();
        try {
            evaluate("service", port -> {
                var service = FtpClientService.builder("127.0.0.1", port)
                        .name("eval-ftp-client")
                        .build();
                service.connect(ctx);
                var client = service.getClient();
                client.login("user", "pass");
                return new EvalClient(client, () -> {
                    try { service.disconnect(ctx); } catch (Exception ignored) {}
                });
            });
        } finally {
            mgr.stopEventLoop();
            mgr.close();
        }
    }

    /**
     * Runs the workload against one client factory with the shared
     * socket-branch server as peer and emits the EVAL lines.
     */
    private static void evaluate(String branch, ClientFactory factory)
            throws Exception {
        var server = new FtpServer(FtpServerConfig.builder().host("127.0.0.1").port(0).build());
        server.setFileSystem(seededFs());
        server.start();
        System.out.printf("EVAL ftp %s os \"%s\"%n", branch, System.getProperty("os.name"));

        var rt = Runtime.getRuntime();
        var client = factory.create(server.getPort());
        try {
            // Warmup: JIT hot, connection/channel state settled.
            for (int i = 0; i < WARMUP_NLST; i++) {
                client.nlst();
            }
            client.put();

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
                for (int j = 0; j < NLST_EXCHANGES; j++) {
                    // final copy — javac 25.0.3-tem rejects capturing the
                    // for-loop variable itself in a lambda (WIP.md D-13d).
                    final int idx = j;
                    latencies[i++] = timed(client::nlst,
                            branch, "nlst #" + idx + " run " + run);
                }
                for (int j = 0; j < STOR_EXCHANGES; j++) {
                    final int idx = j;
                    latencies[i++] = timed(() -> { client.put(); return null; },
                            branch, "stor #" + idx + " run " + run);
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

                System.out.printf("EVAL ftp %s throughput_r%d %.2f exchanges_per_s%n", branch, run, tp);
                System.out.printf("EVAL ftp %s p50_r%d %.2f ms%n", branch, run, p50[run - 1]);
                System.out.printf("EVAL ftp %s p99_r%d %.2f ms%n", branch, run, p99[run - 1]);
                System.out.printf("EVAL ftp %s vthreads_delta_r%d %d threads%n", branch, run, v1 - v0);
                System.out.printf("EVAL ftp %s os_threads_delta_r%d %d threads%n", branch, run, o1 - o0);
                System.out.printf("EVAL ftp %s heap_delta_r%d %.2f MB%n", branch, run, (h1 - h0) / 1e6);
            }

            double tpMedian = median(throughput);
            double p50Median = median(p50);
            double p99Median = median(p99);
            System.out.printf("EVAL ftp %s throughput_median %.2f exchanges_per_s%n", branch, tpMedian);
            System.out.printf("EVAL ftp %s p50_median %.2f ms%n", branch, p50Median);
            System.out.printf("EVAL ftp %s p99_median %.2f ms%n", branch, p99Median);

            // Sanity — the measurement is the evidence, but a broken branch
            // must fail loudly, not publish numbers.
            assertThat(tpMedian).isPositive();
            assertThat(p99Median).isLessThan(5000);
            assertThat(client.nlst()).contains("seed.txt", "eval.bin");
        } finally {
            client.close();
            server.close();
        }
    }

    private static InMemoryFileSystem seededFs() throws Exception {
        var fs = new InMemoryFileSystem();
        try (var os = fs.writeFile("/seed.txt")) {
            os.write("seed-data".getBytes(StandardCharsets.UTF_8));
        }
        return fs;
    }

    private static byte[] payload(int seed, int size) {
        byte[] data = new byte[size];
        for (int i = 0; i < size; i++) {
            data[i] = (byte) ((i * 31 + seed) & 0xFF);
        }
        return data;
    }

    /** Times one exchange and fails the run if it throws. */
    private static long timed(ThrowingSupplier<?> exchange, String branch, String context) {
        long t0 = System.nanoTime();
        try {
            var result = exchange.get();
            if (result instanceof java.util.List<?> list && list.isEmpty()) {
                throw new AssertionError("empty NLST result on branch " + branch);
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

    /** A branch's client: the exchange entry points + teardown. */
    private record EvalClient(FtpClient client, AutoCloseable teardown)
            implements AutoCloseable {
        /** NLST round trip (control + data connection). */
        private java.util.List<String> nlst() throws Exception {
            return client.nlst("/");
        }
        /** 256 KiB STOR upload (control + data connection). */
        private void put() throws Exception {
            client.put(new ByteArrayInputStream(UPLOAD), "/eval.bin");
        }
        @Override
        public void close() {
            try { teardown.close(); } catch (Exception ignored) {}
        }
    }

    /** Creates a branch client against the server's port. */
    @FunctionalInterface
    private interface ClientFactory {
        EvalClient create(int port) throws Exception;
    }

    @FunctionalInterface
    private interface ThrowingSupplier<T> {
        T get() throws Exception;
    }
}
