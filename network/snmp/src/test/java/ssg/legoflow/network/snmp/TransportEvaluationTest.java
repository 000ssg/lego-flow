package ssg.legoflow.network.snmp;

import ssg.legoflow.network.common.oid.ObjectIdentifier;
import ssg.legoflow.network.snmp.client.SnmpManager;
import ssg.legoflow.network.snmp.client.service.SnmpManagerService;
import ssg.legoflow.network.snmp.protocol.SnmpPdu;
import ssg.legoflow.network.snmp.protocol.SnmpValue;
import ssg.legoflow.network.snmp.server.MibTree;
import ssg.legoflow.network.snmp.server.SnmpAgent;
import ssg.legoflow.network.snmp.server.service.SnmpAgentService;
import ssg.legoflow.network.snmp.security.UsmEngine;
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
 * A/B transport evaluation for the snmp module (enforce_dpdf effort,
 * PLAN.md §4). The identical UDP request/response workload — a steady
 * stream of single-OID GETs plus heavier GETBULK walks — is run in both
 * directions:
 *
 * <ul>
 * <li><b>manager A/B</b> — socket {@link SnmpManager} vs service
 *     {@link SnmpManagerService} against the <b>same</b> socket-branch
 *     {@link SnmpAgent} peer (server cost identical, cancels out);</li>
 * <li><b>agent A/B</b> — socket {@link SnmpAgent} vs service
 *     {@link SnmpAgentService} answering the <b>same</b> socket-branch
 *     {@link SnmpManager} peer (client cost identical, cancels out).</li>
 * </ul>
 *
 * <p>retries=0 keeps the latency samples free of retransmission noise; a
 * healthy loopback peer never times out. Results are printed
 * machine-greppable ({@code EVAL snmp <branch> <metric> <value> <unit>})
 * and land in {@code doc/plans/enforce_dpdf/WIP.md} as the evidence for
 * the keep-both-vs-service-prevailing decision (PLAN.md §2). The test
 * asserts correctness and sanity, never an A/B ordering — the numbers
 * are the evidence.
 *
 * <p>Tagged {@code transport-eval} so the measurements can be excluded
 * from a budget-constrained CI run in one place if ever needed.
 */
@Tag("transport-eval")
@Timeout(300)
class TransportEvaluationTest {

    // Workload profile: the typical manager polling mix — a steady stream
    // of single-OID GETs (sysDescr-style) plus heavier GETBULK walks.
    // Kept short (< 30 s per branch per PLAN §4.1).
    private static final int GET_EXCHANGES = 300;
    private static final int GETBULK_EXCHANGES = 100;
    private static final int RUN_TOTAL = GET_EXCHANGES + GETBULK_EXCHANGES;
    private static final int WARMUP = 20;
    private static final int RUNS = 5;
    private static final ObjectIdentifier OID = ObjectIdentifier.parse("1.3.6.1.2.1.1.1.0");
    private static final ObjectIdentifier WALK_ROOT = ObjectIdentifier.parse("1.3.6.1.2.1.1");

    /**
     * Per-exchange timeout. A healthy loopback exchange is sub-millisecond;
     * the budget exists to detect a stuck exchange, not to rate-limit it.
     * The old 3 s budget was exhausted by whole-JVM stalls under the
     * full-graph parallel CI load (observed: TimeoutException on the
     * service-manager branch, run 129734488109) — 30 s absorbs that while
     * the class-level @Timeout(300) still catches a genuinely hung
     * exchange. retries=0 is unchanged: retransmissions would pollute the
     * latency samples.
     */
    private static final int EXCHANGE_TIMEOUT_MS = 30_000;

    // ── Manager A/B (peer: socket agent) ──

    @Test
    void evalSocketManager() throws Exception {
        var agent = new SnmpAgent(seededMib(), agentUsm());
        agent.start();
        try {
            var client = new SnmpManager("127.0.0.1", agent.localPort(),
                    managerUsm(), EXCHANGE_TIMEOUT_MS, 0);
            evaluate("socket-manager",
                    new ExchangeClient(() -> client.get(OID), () -> client.getBulk(0, 10, WALK_ROOT)),
                    client::close);
        } finally {
            agent.close();
        }
    }

    @Test
    void evalServiceManager() throws Exception {
        var ctx = new DefaultServiceContext(ServiceUser.anonymous());
        var mgr = new SelectableChannelManager(ctx, 8192, 50);
        ctx.setAttribute("channelManager", mgr);
        mgr.startEventLoop();
        var agent = new SnmpAgent(seededMib(), agentUsm());
        agent.start();
        try {
            var service = SnmpManagerService.builder("127.0.0.1", agent.localPort())
                    .name("eval-snmp-manager")
                    .usmEngine(managerUsm())
                    .timeoutMs(EXCHANGE_TIMEOUT_MS)
                    .retries(0)
                    .build();
            service.connect(ctx);
            evaluate("service-manager",
                    new ExchangeClient(() -> service.get(OID), () -> service.getBulk(0, 10, WALK_ROOT)),
                    () -> { service.disconnect(ctx); });
        } finally {
            agent.close();
            mgr.stopEventLoop();
            mgr.close();
        }
    }

    // ── Agent A/B (peer: socket manager, the measuring client) ──

    @Test
    void evalSocketAgent() throws Exception {
        var agent = new SnmpAgent(seededMib(), agentUsm());
        agent.start();
        try {
            var client = new SnmpManager("127.0.0.1", agent.localPort(),
                    managerUsm(), EXCHANGE_TIMEOUT_MS, 0);
            evaluate("socket-agent",
                    new ExchangeClient(() -> client.get(OID), () -> client.getBulk(0, 10, WALK_ROOT)),
                    client::close);
        } finally {
            agent.close();
        }
    }

    @Test
    void evalServiceAgent() throws Exception {
        var ctx = new DefaultServiceContext(ServiceUser.anonymous());
        var mgr = new SelectableChannelManager(ctx, 8192, 50);
        ctx.setAttribute("channelManager", mgr);
        mgr.startEventLoop();
        var agent = SnmpAgentService.builder("127.0.0.1", 0)
                .name("eval-snmp-agent")
                .mibTree(seededMib())
                .usmEngine(agentUsm())
                .build();
        agent.connect(ctx);
        try {
            var client = new SnmpManager("127.0.0.1", agent.port(),
                    managerUsm(), EXCHANGE_TIMEOUT_MS, 0);
            evaluate("service-agent",
                    new ExchangeClient(() -> client.get(OID), () -> client.getBulk(0, 10, WALK_ROOT)),
                    client::close);
        } finally {
            agent.disconnect(ctx);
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
        System.out.printf("EVAL snmp %s os \"%s\"%n", branch, System.getProperty("os.name"));

        var rt = Runtime.getRuntime();
        try {
            // Warmup: JIT hot, channel/thread state settled.
            for (int i = 0; i < WARMUP; i++) {
                client.get().get();
            }
            client.getBulk().get();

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
                for (int j = 0; j < GET_EXCHANGES; j++) {
                    // final copy — javac 25.0.3-tem rejects capturing the
                    // for-loop variable itself in a lambda (WIP.md D-13d).
                    final int idx = j;
                    latencies[i++] = timed(client.get(), branch, "get #" + idx + " run " + run);
                }
                for (int j = 0; j < GETBULK_EXCHANGES; j++) {
                    final int idx = j;
                    latencies[i++] = timed(client.getBulk(), branch, "getbulk #" + idx + " run " + run);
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

                System.out.printf("EVAL snmp %s throughput_r%d %.2f exchanges_per_s%n", branch, run, tp);
                System.out.printf("EVAL snmp %s p50_r%d %.2f ms%n", branch, run, p50[run - 1]);
                System.out.printf("EVAL snmp %s p99_r%d %.2f ms%n", branch, run, p99[run - 1]);
                System.out.printf("EVAL snmp %s vthreads_delta_r%d %d threads%n", branch, run, v1 - v0);
                System.out.printf("EVAL snmp %s os_threads_delta_r%d %d threads%n", branch, run, o1 - o0);
                System.out.printf("EVAL snmp %s heap_delta_r%d %.2f MB%n", branch, run, (h1 - h0) / 1e6);
            }

            double tpMedian = median(throughput);
            double p50Median = median(p50);
            double p99Median = median(p99);
            System.out.printf("EVAL snmp %s throughput_median %.2f exchanges_per_s%n", branch, tpMedian);
            System.out.printf("EVAL snmp %s p50_median %.2f ms%n", branch, p50Median);
            System.out.printf("EVAL snmp %s p99_median %.2f ms%n", branch, p99Median);

            // Sanity — the measurement is the evidence, but a broken branch
            // must fail loudly, not publish numbers.
            assertThat(tpMedian).isPositive();
            assertThat(p99Median).isLessThan(5000);
            var finalGet = client.get().get();
            assertThat(finalGet.errorStatus()).isEqualTo(0);
            assertThat(((SnmpValue.OctetString) finalGet.varBindList().get(0).value()).asString())
                    .isEqualTo("eval-agent");
        } finally {
            try { teardown.close(); } catch (Exception ignored) {}
        }
    }

    private static MibTree seededMib() {
        var mib = new MibTree();
        mib.put("1.3.6.1.2.1.1.1.0", SnmpValue.OctetString.of("eval-agent"));
        mib.put("1.3.6.1.2.1.1.2.0", SnmpValue.Oid.of("1.3.6.1.4.1.99"));
        mib.put("1.3.6.1.2.1.1.3.0", new SnmpValue.TimeTicks(50000));
        mib.put("1.3.6.1.2.1.1.4.0", SnmpValue.OctetString.of("admin@test.com"));
        mib.put("1.3.6.1.2.1.1.5.0", SnmpValue.OctetString.of("test-agent"));
        mib.put("1.3.6.1.2.1.1.6.0", SnmpValue.OctetString.of("Lab Room"));
        return mib;
    }

    private static UsmEngine agentUsm() {
        return new UsmEngine(new byte[]{0x01, 0x02, 0x03, 0x04, 0x05});
    }

    private static UsmEngine managerUsm() {
        return new UsmEngine(new byte[]{0x0A, 0x0B, 0x0C});
    }

    /** Times one exchange and fails the run if it throws or misbehaves. */
    private static long timed(SupplierThrows<SnmpPdu.Response> exchange,
                              String branch, String context) {
        long t0 = System.nanoTime();
        try {
            var result = exchange.get();
            if (result.errorStatus() != 0) {
                throw new AssertionError(
                        "non-zero errorStatus on branch " + branch + " — " + context);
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
            SupplierThrows<SnmpPdu.Response> get,
            SupplierThrows<SnmpPdu.Response> getBulk) {
    }

    @FunctionalInterface
    private interface SupplierThrows<T> {
        T get() throws Exception;
    }

}
