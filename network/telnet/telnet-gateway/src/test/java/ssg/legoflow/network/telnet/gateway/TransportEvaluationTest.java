package ssg.legoflow.network.telnet.gateway;

import ssg.legoflow.network.telnet.gateway.service.TelnetClientService;
import ssg.legoflow.network.telnet.gateway.service.TelnetServerService;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Test;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import static org.assertj.core.api.Assertions.*;

/**
 * A/B transport evaluation for the telnet module (enforce_dpdf effort,
 * PLAN.md §4). Telnet is a stream protocol (no transactions), so the
 * identical workload is an ECHO round-trip stream: the client sends a
 * 256-byte text chunk, the server's gateway (echo enabled by default)
 * reflects it, and the client times send → full-echo arrival. Run in
 * both directions:
 *
 * <ul>
 * <li><b>client A/B</b> — socket {@link TelnetClient} vs service
 *     {@link TelnetClientService} against the <b>same</b> socket-branch
 *     {@link TelnetServer} peer (server cost identical, cancels out);</li>
 * <li><b>server A/B</b> — socket {@link TelnetServer} vs service
 *     {@link TelnetServerService} answering the <b>same</b> socket-branch
 *     {@link TelnetClient} peer (client cost identical, cancels out).</li>
 * </ul>
 *
 * <p>Results are printed machine-greppable ({@code EVAL telnet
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

    // Workload profile: a sustained interactive-text stream — 256-byte
    // chunks echoed end-to-end. Kept short (< 30 s per branch per
    // PLAN §4.1).
    /**
     * The vt100 terminal module registers "vt100" with the TerminalFactory
     * in a static initializer — load its class so the service server's
     * per-client terminal lookup succeeds (the socket branch has the
     * same dependency).
     */
    @BeforeAll
    static void registerTerminal() throws Exception {
        Class.forName("ssg.legoflow.network.terminals.vt100.VT100Terminal");
    }

    private static final int CHUNK_LENGTH = 256;
    private static final int EXCHANGES = 400;
    private static final int WARMUP = 20;
    private static final int RUNS = 5;

    /** The bytes of one exchange (plain ASCII — no IAC bytes in the data). */
    private static byte[] chunk() {
        var c = new byte[CHUNK_LENGTH];
        for (int i = 0; i < c.length; i++) c[i] = (byte) ('A' + i % 26);
        return c;
    }

    /** Accumulates callback chunks until one full echo has arrived. */
    private static final class EchoReader {
        private final int expected;
        private byte[] sink;
        private CountDownLatch latch;
        private int filled;

        EchoReader(int expected) {
            this.expected = expected;
            begin();
        }

        void begin() {
            sink = new byte[expected];
            filled = 0;
            latch = new CountDownLatch(1);
        }

        void onData(byte[] d) {
            synchronized (this) {
                System.arraycopy(d, 0, sink, filled, d.length);
                filled += d.length;
                if (filled >= expected) latch.countDown();
            }
        }

        void await(long ms) throws InterruptedException {
            if (!latch.await(ms, TimeUnit.MILLISECONDS)) {
                throw new AssertionError("echo not received within " + ms + " ms");
            }
        }

        byte[] value() { return sink; }
    }

    /** A measuring client: one send + one data registration. */
    private record ExchangeClient(Consumer<byte[]> send, Consumer<Consumer<byte[]>> registerData) {}

    // ── Client A/B (peer: socket server) ──

    @Test
    void evalSocketClient() throws Exception {
        var server = TelnetServer.builder().port(0).build();
        server.start();
        try {
            var client = TelnetClient.builder()
                    .connect("127.0.0.1", server.getPort())
                    .connectTimeout(3000)
                    .build();
            client.start();
            try {
                evaluate("socket-client",
                        new ExchangeClient(client::send, client::onData),
                        client::close);
            } finally {
                client.close();
            }
        } finally {
            server.stop();
        }
    }

    @Test
    void evalServiceClient() throws Exception {
        var ctx = new DefaultServiceContext(ServiceUser.anonymous());
        var mgr = new SelectableChannelManager(ctx, 8192, 50);
        ctx.setAttribute("channelManager", mgr);
        mgr.startEventLoop();
        var server = TelnetServer.builder().port(0).build();
        server.start();
        try {
            var service = TelnetClientService.builder("127.0.0.1", server.getPort())
                    .name("eval-telnet-client")
                    .connectTimeout(3000)
                    .readTimeout(5000)
                    .build();
            service.connect(ctx);
            evaluate("service-client",
                    new ExchangeClient(service::send, service::onData),
                    () -> { service.disconnect(ctx); });
        } finally {
            server.stop();
            mgr.stopEventLoop();
            mgr.close();
        }
    }

    // ── Server A/B (peer: socket client, the measuring client) ──

    @Test
    void evalSocketServer() throws Exception {
        var server = TelnetServer.builder().port(0).build();
        server.start();
        try {
            var client = TelnetClient.builder()
                    .connect("127.0.0.1", server.getPort())
                    .connectTimeout(3000)
                    .build();
            client.start();
            evaluate("socket-server",
                    new ExchangeClient(client::send, client::onData),
                    client::close);
        } finally {
            server.stop();
        }
    }

    @Test
    void evalServiceServer() throws Exception {
        var ctx = new DefaultServiceContext(ServiceUser.anonymous());
        var mgr = new SelectableChannelManager(ctx, 8192, 50);
        ctx.setAttribute("channelManager", mgr);
        mgr.startEventLoop();
        var server = TelnetServerService.builder("127.0.0.1", 0)
                .name("eval-telnet-server")
                .build();
        server.connect(ctx);
        try {
            var client = TelnetClient.builder()
                    .connect("127.0.0.1", server.localPort())
                    .connectTimeout(3000)
                    .build();
            client.start();
            evaluate("service-server",
                    new ExchangeClient(client::send, client::onData),
                    client::close);
        } finally {
            server.disconnect(ctx);
            mgr.stopEventLoop();
            mgr.close();
        }
    }

    // ── Shared harness ──

    /**
     * Runs the echo-stream workload through one measuring client against
     * the shared peer and emits the EVAL lines.
     */
    private static void evaluate(String branch, ExchangeClient client,
                                 AutoCloseable teardown) throws Exception {
        System.out.printf("EVAL telnet %s os \"%s\"%n", branch, System.getProperty("os.name"));

        var rt = Runtime.getRuntime();
        var reader = new EchoReader(CHUNK_LENGTH);
        client.registerData().accept(reader::onData);
        var chunk = chunk();

        try {
            // Warmup: JIT hot, channel/thread state settled.
            for (int i = 0; i < WARMUP; i++) {
                reader.begin();
                client.send().accept(chunk);
                reader.await(5000);
            }

            double[] throughput = new double[RUNS];
            double[] p50 = new double[RUNS];
            double[] p99 = new double[RUNS];

            for (int run = 1; run <= RUNS; run++) {
                long v0 = Thread.getAllStackTraces().size();
                long o0 = ManagementFactory.getThreadMXBean().getThreadCount();
                long h0 = rt.totalMemory() - rt.freeMemory();

                long t0 = System.nanoTime();
                long[] latencies = new long[EXCHANGES];
                for (int j = 0; j < EXCHANGES; j++) {
                    // final copy — javac 25.0.3-tem rejects capturing the
                    // for-loop variable itself in a lambda (WIP.md D-13d).
                    final int idx = j;
                    latencies[idx] = timed(branch, idx, run, client, reader);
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

                System.out.printf("EVAL telnet %s throughput_r%d %.2f exchanges_per_s%n", branch, run, tp);
                System.out.printf("EVAL telnet %s p50_r%d %.2f ms%n", branch, run, p50[run - 1]);
                System.out.printf("EVAL telnet %s p99_r%d %.2f ms%n", branch, run, p99[run - 1]);
                System.out.printf("EVAL telnet %s vthreads_delta_r%d %d threads%n", branch, run, v1 - v0);
                System.out.printf("EVAL telnet %s os_threads_delta_r%d %d threads%n", branch, run, o1 - o0);
                System.out.printf("EVAL telnet %s heap_delta_r%d %.2f MB%n", branch, run, (h1 - h0) / 1e6);
            }

            double tpMedian = median(throughput);
            double p50Median = median(p50);
            double p99Median = median(p99);
            System.out.printf("EVAL telnet %s throughput_median %.2f exchanges_per_s%n", branch, tpMedian);
            System.out.printf("EVAL telnet %s p50_median %.2f ms%n", branch, p50Median);
            System.out.printf("EVAL telnet %s p99_median %.2f ms%n", branch, p99Median);

            // Sanity — the measurement is the evidence, but a broken branch
            // must fail loudly, not publish numbers.
            assertThat(tpMedian).isPositive();
            assertThat(p99Median).isLessThan(5000);
            reader.begin();
            client.send().accept(chunk);
            reader.await(5000);
            assertThat(reader.value()).isEqualTo(chunk);
        } finally {
            try { teardown.close(); } catch (Exception ignored) {}
        }
    }

    /** Times one echo round trip and fails the run if it throws. */
    private static long timed(String branch, int idx, int run, ExchangeClient client, EchoReader reader) {
        long t0 = System.nanoTime();
        try {
            reader.begin();
            client.send().accept(chunk());
            reader.await(5000);
        } catch (AssertionError e) {
            throw e;
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new AssertionError(
                    "eval exchange failed on branch " + branch + " — #" + idx + " run " + run, e);
        }
        return System.nanoTime() - t0;
    }

    private static double median(double[] values) {
        var sorted = values.clone();
        Arrays.sort(sorted);
        return sorted[sorted.length / 2];
    }
}
