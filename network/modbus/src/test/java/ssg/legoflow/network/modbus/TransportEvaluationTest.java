package ssg.legoflow.network.modbus;

import ssg.legoflow.network.modbus.client.ModbusClient;
import ssg.legoflow.network.modbus.client.service.ModbusClientService;
import ssg.legoflow.network.modbus.server.DeviceMemory;
import ssg.legoflow.network.modbus.server.ModbusServer;
import ssg.legoflow.network.modbus.server.ModbusServerService;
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
 * A/B transport evaluation for the modbus module (enforce_dpdf effort,
 * PLAN.md §4). The identical SCADA-polling workload — a steady stream of
 * holding-register reads plus periodic multi-register setpoint writes on
 * one persistent connection — is run in both directions:
 *
 * <ul>
 * <li><b>client A/B</b> — socket {@link ModbusClient} vs service
 *     {@link ModbusClientService} against the <b>same</b> socket-branch
 *     {@link ModbusServer} peer (server cost identical, cancels out);</li>
 * <li><b>server A/B</b> — socket {@link ModbusServer} vs service
 *     {@link ModbusServerService} answering the <b>same</b> socket-branch
 *     {@link ModbusClient} peer (client cost identical, cancels out).</li>
 * </ul>
 *
 * <p>Results are printed machine-greppable ({@code EVAL modbus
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

    // Workload profile: the typical SCADA polling mix — a steady stream
    // of holding-register reads (setpoint/status polls) plus heavier
    // multi-register writes (setpoint updates). Kept short (< 30 s per
    // branch per PLAN §4.1).
    private static final int READ_EXCHANGES = 400;
    private static final int WRITE_EXCHANGES = 100;
    private static final int RUN_TOTAL = READ_EXCHANGES + WRITE_EXCHANGES;
    private static final int WARMUP = 20;
    private static final int RUNS = 5;

    // ── Client A/B (peer: socket server) ──

    @Test
    void evalSocketClient() throws Exception {
        var server = new ModbusServer(0, seededMemory());
        server.start();
        try {
            var client = new ModbusClient("127.0.0.1", server.localPort());
            evaluate("socket-client",
                    new ExchangeClient(
                            () -> client.readHoldingRegisters(0, 16),
                            (() -> { client.writeMultipleRegisters(16, new int[16]); return null; })),
                    client::close);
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
        var server = new ModbusServer(0, seededMemory());
        server.start();
        try {
            var service = ModbusClientService.builder("127.0.0.1", server.localPort())
                    .name("eval-modbus-client")
                    .connectTimeout(3000)
                    .readTimeout(5000)
                    .build();
            service.connect(ctx);
            evaluate("service-client",
                    new ExchangeClient(
                            () -> service.getClient().readHoldingRegisters(0, 16),
                            (() -> { service.getClient().writeMultipleRegisters(16, new int[16]); return null; })),
                    () -> { service.disconnect(ctx); });
        } finally {
            server.close();
            mgr.stopEventLoop();
            mgr.close();
        }
    }

    // ── Server A/B (peer: socket client, the measuring client) ──

    @Test
    void evalSocketServer() throws Exception {
        var server = new ModbusServer(0, seededMemory());
        server.start();
        try {
            var client = new ModbusClient("127.0.0.1", server.localPort());
            evaluate("socket-server",
                    new ExchangeClient(
                            () -> client.readHoldingRegisters(0, 16),
                            (() -> { client.writeMultipleRegisters(16, new int[16]); return null; })),
                    client::close);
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
        var server = ModbusServerService.builder("127.0.0.1", 0)
                .name("eval-modbus-server")
                .deviceMemory(seededMemory())
                .build();
        server.connect(ctx);
        try {
            var client = new ModbusClient("127.0.0.1", server.localPort());
            evaluate("service-server",
                    new ExchangeClient(
                            () -> client.readHoldingRegisters(0, 16),
                            (() -> { client.writeMultipleRegisters(16, new int[16]); return null; })),
                    client::close);
        } finally {
            server.disconnect(ctx);
            mgr.stopEventLoop();
            mgr.close();
        }
    }

    // ── Shared harness ──

    /**
     * Runs the workload through one measuring client against the shared
     * peer and emits the EVAL lines.
     */
    private static void evaluate(String branch, ExchangeClient client,
                                 AutoCloseable teardown) throws Exception {
        System.out.printf("EVAL modbus %s os \"%s\"%n", branch, System.getProperty("os.name"));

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
                    // final copy — javac 25.0.3-tem rejects capturing the
                    // for-loop variable itself in a lambda (WIP.md D-13d).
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

                System.out.printf("EVAL modbus %s throughput_r%d %.2f exchanges_per_s%n", branch, run, tp);
                System.out.printf("EVAL modbus %s p50_r%d %.2f ms%n", branch, run, p50[run - 1]);
                System.out.printf("EVAL modbus %s p99_r%d %.2f ms%n", branch, run, p99[run - 1]);
                System.out.printf("EVAL modbus %s vthreads_delta_r%d %d threads%n", branch, run, v1 - v0);
                System.out.printf("EVAL modbus %s os_threads_delta_r%d %d threads%n", branch, run, o1 - o0);
                System.out.printf("EVAL modbus %s heap_delta_r%d %.2f MB%n", branch, run, (h1 - h0) / 1e6);
            }

            double tpMedian = median(throughput);
            double p50Median = median(p50);
            double p99Median = median(p99);
            System.out.printf("EVAL modbus %s throughput_median %.2f exchanges_per_s%n", branch, tpMedian);
            System.out.printf("EVAL modbus %s p50_median %.2f ms%n", branch, p50Median);
            System.out.printf("EVAL modbus %s p99_median %.2f ms%n", branch, p99Median);

            // Sanity — the measurement is the evidence, but a broken branch
            // must fail loudly, not publish numbers.
            assertThat(tpMedian).isPositive();
            assertThat(p99Median).isLessThan(5000);
            int[] finalRead = (int[]) client.read().get();
            assertThat(finalRead[0]).isEqualTo(7);
        } finally {
            try { teardown.close(); } catch (Exception ignored) {}
        }
    }

    private static DeviceMemory seededMemory() {
        var memory = new DeviceMemory();
        int[] values = new int[64];
        for (int i = 0; i < values.length; i++) {
            values[i] = i + 7; // register 0 reads back 7 (sanity value)
        }
        memory.writeHoldingRegisters(0, values);
        return memory;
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
