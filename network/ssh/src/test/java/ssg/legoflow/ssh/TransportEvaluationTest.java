package ssg.legoflow.ssh;

import ssg.legoflow.ssh.auth.AuthContext;
import ssg.legoflow.ssh.auth.PasswordAuth;
import ssg.legoflow.ssh.client.SshClient;
import ssg.legoflow.ssh.client.service.SshClientService;
import ssg.legoflow.ssh.connection.SessionChannel;
import ssg.legoflow.ssh.hostkey.Ed25519;
import ssg.legoflow.ssh.hostkey.SshKeyPair;
import ssg.legoflow.ssh.server.CommandFactory;
import ssg.legoflow.ssh.server.SshServer;
import ssg.legoflow.ssh.server.service.SshServerService;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.ServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Test;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import static org.assertj.core.api.Assertions.*;

/**
 * A/B transport evaluation for the ssh module (enforce_dpdf effort,
 * PLAN.md §4): the identical workload — bulk channel transfer (64 KB
 * stdin-echo round trips) plus many small exchanges (256 B) — run through
 * the direct-socket branch (A) and the DP/DF/service branch (B).
 *
 * <p>Results are printed in machine-greppable form
 * ({@code EVAL ssh <branch> <metric> <value> <unit>}) and land in
 * {@code doc/plans/enforce_dpdf/WIP.md} as the evidence for the
 * keep-both-vs-service-only decision (PLAN.md §2). The test asserts
 * correctness and sanity, never an A/B ordering — the numbers are the
 * evidence.
 *
 * <p>Tagged {@code transport-eval} so the measurements can be excluded
 * from a budget-constrained CI run in one place if ever needed.
 */
@Tag("transport-eval")
@Timeout(300)
class TransportEvaluationTest {

    private static final String TEST_USER = "testuser";
    private static final String TEST_PASS = "testpass123";

    // Workload profile: ssh's typical exchange — bulk data channel transfer
    // + many small exec replies. Kept short (< 30 s per run per PLAN §4.1).
    private static final int SMALL = 256;
    private static final int BULK = 64 * 1024;
    // Larger sample (PLAN §2: near-threshold deltas are re-measured with a
    // larger sample) — still < 30 s per run.
    private static final int SMALL_EXCHANGES = 300;
    private static final int BULK_EXCHANGES = 30;
    private static final int WARMUP_EXCHANGES = 20;
    private static final int RUNS = 5;

    /**
     * Per-exchange deadline — a hang detector, not a rate limiter. A
     * healthy loopback exchange (fresh kex + exec + verified read-back) is
     * well under a second; the budget absorbs whole-JVM stalls on loaded
     * CI runners (run 130048558049: the old 15 s deadline was exhausted on
     * macos-latest mid-eval) while the class-level @Timeout(300) still
     * catches a genuinely hung exchange.
     */
    private static final long EXCHANGE_DEADLINE_MS = 60_000;

    @Test
    void evalSocketBranch() throws Exception {
        var server = new SshServer();
        configure(server);
        server.bind(0);
        int port = server.port();
        try (var client = new SshClient()) {
            client.connect("localhost", port);
            assertThat(client.authenticate(TEST_USER, new PasswordAuth(TEST_PASS)))
                    .isInstanceOf(ssg.legoflow.ssh.auth.AuthResult.Success.class);
            measure("socket", client);
        } finally {
            server.close();
        }
    }

    @Test
    void evalServiceBranch() throws Exception {
        var context = new DefaultServiceContext(ServiceUser.anonymous());
        var manager = new SelectableChannelManager(context, 65536, 50);
        context.setAttribute("channelManager", manager);
        manager.startEventLoop();
        var serverService = SshServerService.builder("localhost", 0)
                .hostKey(SshKeyPair.generate(new Ed25519()))
                .authenticator(authContext())
                .commandFactory(echoFactory())
                .name("eval-ssh-server")
                .build();
        SshClientService clientService = null;
        try {
            serverService.connect(context);
            int port = serverService.port();
            assertThat(port).isGreaterThan(0);

            clientService = SshClientService.builder("localhost", port)
                    .name("eval-ssh-client")
                    .build();
            clientService.connect(context);
            var client = clientService.getClient();
            assertThat(client).isNotNull();
            assertThat(client.authenticate(TEST_USER, new PasswordAuth(TEST_PASS)))
                    .isInstanceOf(ssg.legoflow.ssh.auth.AuthResult.Success.class);
            measure("service", client);
        } finally {
            if (clientService != null && clientService.isConnected()) {
                try { clientService.disconnect(context); } catch (Exception ignored) {}
            }
            if (serverService.isConnected()) {
                try { serverService.disconnect(context); } catch (Exception ignored) {}
            }
            manager.stopEventLoop();
        }
    }

    /** Runs the workload and emits the EVAL lines for one branch. */
    private static void measure(String branch, SshClient client) throws Exception {
        System.out.printf("EVAL ssh %s os \"%s\"%n", branch, System.getProperty("os.name"));

        // Warmup: JIT + KEX-independent paths hot, connection state settled.
        for (int i = 0; i < WARMUP_EXCHANGES; i++) {
            exchange(client, SMALL);
        }

        var rt = Runtime.getRuntime();
        double[] throughput = new double[RUNS];
        double[] p50 = new double[RUNS];
        double[] p99 = new double[RUNS];

        for (int run = 1; run <= RUNS; run++) {
            long v0 = Thread.getAllStackTraces().size();
            long o0 = ManagementFactory.getThreadMXBean().getThreadCount();
            long h0 = rt.totalMemory() - rt.freeMemory();

            long t0 = System.nanoTime();
            long[] latencies = new long[SMALL_EXCHANGES + BULK_EXCHANGES];
            int i = 0;
            for (int j = 0; j < SMALL_EXCHANGES; j++) {
                latencies[i++] = exchange(client, SMALL);
            }
            for (int j = 0; j < BULK_EXCHANGES; j++) {
                latencies[i++] = exchange(client, BULK);
            }
            long elapsedNs = System.nanoTime() - t0;

            long v1 = Thread.getAllStackTraces().size();
            long o1 = ManagementFactory.getThreadMXBean().getThreadCount();
            long h1 = rt.totalMemory() - rt.freeMemory();

            Arrays.sort(latencies);
            int n = latencies.length;
            double tp = n / (elapsedNs / 1e9);
            throughput[run - 1] = tp;
            p50[run - 1] = latencies[n / 2] / 1e6;
            p99[run - 1] = latencies[(int) (n * 0.99)] / 1e6;

            System.out.printf("EVAL ssh %s throughput_r%d %.2f exchanges_per_s%n", branch, run, tp);
            System.out.printf("EVAL ssh %s p50_r%d %.2f ms%n", branch, run, p50[run - 1]);
            System.out.printf("EVAL ssh %s p99_r%d %.2f ms%n", branch, run, p99[run - 1]);
            System.out.printf("EVAL ssh %s vthreads_delta_r%d %d threads%n", branch, run, v1 - v0);
            System.out.printf("EVAL ssh %s os_threads_delta_r%d %d threads%n", branch, run, o1 - o0);
            System.out.printf("EVAL ssh %s heap_delta_r%d %.2f MB%n", branch, run, (h1 - h0) / 1e6);
        }

        double tpMedian = median(throughput);
        double p50Median = median(p50);
        double p99Median = median(p99);
        System.out.printf("EVAL ssh %s throughput_median %.2f exchanges_per_s%n", branch, tpMedian);
        System.out.printf("EVAL ssh %s p50_median %.2f ms%n", branch, p50Median);
        System.out.printf("EVAL ssh %s p99_median %.2f ms%n", branch, p99Median);

        // Sanity — the measurement is the evidence, but a broken branch must
        // fail loudly, not publish numbers.
        assertThat(tpMedian).isPositive();
        assertThat(p99Median).isLessThan(5000);
    }

    /**
     * One exchange: open a session, exec the stdin-echo command, send the
     * payload as stdin + EOF, and read it all back — verifying every byte.
     *
     * @return latency in nanoseconds
     */
    private static long exchange(SshClient client, int size) throws Exception {
        long t0 = System.nanoTime();
        SessionChannel session = client.openSession();
        session.requestExec("cat-eval");
        byte[] payload = pattern(size);
        session.sendData(payload);
        session.sendEof();

        long received = 0;
        long deadline = System.currentTimeMillis() + EXCHANGE_DEADLINE_MS;
        while (received < payload.length) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError(
                        "eval exchange stalled at " + received + "/" + payload.length);
            }
            byte[] data = session.receiveData(2000);
            if (data == null) continue;
            for (int i = 0; i < data.length; i++) {
                if (data[i] != payload[(int) (received + i)]) {
                    throw new AssertionError(
                            "payload mismatch at byte " + (received + i));
                }
            }
            received += data.length;
        }
        return System.nanoTime() - t0;
    }

    private static byte[] pattern(int size) {
        var out = new byte[size];
        for (int i = 0; i < size; i++) {
            out[i] = (byte) ((i * 31 + (i >> 8) * 7) & 0xFF);
        }
        return out;
    }

    private static double median(double[] values) {
        var sorted = values.clone();
        Arrays.sort(sorted);
        return sorted[sorted.length / 2];
    }

    /**
     * Echoes the client's stdin verbatim to stdout — the eval workload's
     * command. Overrides the 5-arg variant (the SAM is the 3-arg one).
     */
    private static CommandFactory echoFactory() {
        return new CommandFactory() {
            @Override
            public int executeCommand(String user, java.io.InputStream in,
                                      String command, java.io.OutputStream out,
                                      java.io.OutputStream err) {
                if (!command.startsWith("cat")) {
                    return 1;
                }
                try {
                    var buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        out.write(buf, 0, n);
                    }
                    out.flush();
                    return 0;
                } catch (java.io.IOException e) {
                    return 1;
                }
            }

            @Override
            public int executeCommand(String command, java.io.OutputStream out,
                                      java.io.OutputStream err) {
                return 1; // not used by the eval workload
            }
        };
    }

    private static AuthContext authContext() {
        var ctx = new AuthContext();
        ctx.setPasswordValidator((user, pass) ->
                TEST_USER.equals(user) && TEST_PASS.equals(pass));
        return ctx;
    }

    private static void configure(SshServer server) {
        server.setHostKey(SshKeyPair.generate(new Ed25519()));
        server.setAuthenticator(authContext());
        server.setCommandFactory(echoFactory());
    }
}
