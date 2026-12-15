package ssg.legoflow.network.dns;

import ssg.legoflow.network.dns.client.DnsClient;
import ssg.legoflow.network.dns.client.DnsClientService;
import ssg.legoflow.network.dns.protocol.DnsMessage;
import ssg.legoflow.network.dns.protocol.DnsRecord;
import ssg.legoflow.network.dns.protocol.RecordType;
import ssg.legoflow.network.dns.protocol.ResponseCode;
import ssg.legoflow.network.dns.rdata.ARecord;
import ssg.legoflow.network.dns.server.AuthoritativeZone;
import ssg.legoflow.network.dns.server.DnsServer;
import ssg.legoflow.network.dns.server.DnsServerService;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Test;
import java.lang.management.ManagementFactory;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.*;

/**
 * A/B transport evaluation for the dns module (enforce_dpdf effort,
 * PLAN.md §4): the identical workload — many small A-record queries
 * (UDP, ~60 B round trips) plus a batch of 60-record answers that exceed
 * the 512-byte UDP limit and force the TC→TCP fallback (RFC 1035) — run
 * through the direct-socket branch (A: {@link DnsClient} + {@link DnsServer})
 * and the DP/DF/service branch (B: {@link DnsClientService} +
 * {@link DnsServerService}). Both branches answer from the identical zone.
 *
 * <p>Results are printed in machine-greppable form
 * ({@code EVAL dns <branch> <metric> <value> <unit>}) and land in
 * {@code doc/plans/enforce_dpdf/WIP.md} as the evidence for the
 * keep-both-vs-service-only decision (PLAN.md §2). The test asserts
 * correctness and sanity, never an A/B ordering — the numbers are the
 * evidence. The expected differentiator: branch A opens a fresh TCP
 * connection per fallback query, branch B reuses its manager-driven
 * channels.
 *
 * <p>Tagged {@code transport-eval} so the measurements can be excluded
 * from a budget-constrained CI run in one place if ever needed.
 */
@Tag("transport-eval")
@Timeout(300)
class TransportEvaluationTest {

    // Workload profile: DNS's typical exchange — many small UDP lookups +
    // occasional truncated answers needing the TCP fallback. Kept short
    // (< 30 s per run per PLAN §4.1).
    private static final int SMALL_QUERIES = 1000;
    private static final int BULK_QUERIES = 100;
    private static final int WARMUP_QUERIES = 50;
    private static final int RUNS = 5;

    /** 60 A records — the answer section exceeds the 512-byte UDP limit. */
    private static final int BULK_RECORDS = 60;

    /**
     * Per-query deadline. A healthy loopback round trip is ~1 ms; the budget
     * exists to detect a stuck exchange, not to rate-limit it. The old 5 s
     * budget was exhausted by whole-JVM stalls under the full-graph parallel
     * CI load (observed: SOTE on one query, run 129734488109); 30 s was in
     * turn exhausted on macos-latest (run 130048558049) — 60 s absorbs that
     * while the class-level @Timeout(300) still catches a genuinely hung
     * exchange (it cannot be masked per-query).
     */
    private static final Duration QUERY_DEADLINE = Duration.ofSeconds(60);

    @Test
    void evalSocketBranch() throws Exception {
        var server = new DnsServer(new InetSocketAddress("localhost", 0));
        server.addZone(zone());
        server.start();
        int port = server.boundAddress().getPort();
        try (var client = new DnsClient(
                new InetSocketAddress("localhost", port), QUERY_DEADLINE)) {
            try {
                measure("socket", client::query);
            } catch (AssertionError e) {
                // TEMP diagnostic (enforce_dpdf 2.4): which side dropped the
                // exchange? expected sent = 50 warmup + 5*(1000+100) = 5550.
                System.out.printf("DIAG socket failure: server queriesReceived=%d responsesSent=%d%n",
                        server.queriesReceived(), server.responsesSent());
                throw e;
            }
        } finally {
            server.close();
        }
    }

    @Test
    void evalServiceBranch() throws Exception {
        var serverCtx = new DefaultServiceContext(ServiceUser.anonymous());
        // P0-2: no-timeout select mode (the new default for data selection) —
        // the baseline row of this eval ran on the bounded 50 ms poll.
        var serverMgr = new SelectableChannelManager(serverCtx, 8192, SelectableChannelManager.NO_TIMEOUT_SELECT);
        serverCtx.setAttribute("channelManager", serverMgr);
        serverMgr.startEventLoop();
        var serverService = DnsServerService.builder("localhost", 0)
                .name("eval-dns-server")
                .zones(zone())
                .build();
        var clientCtx = new DefaultServiceContext(ServiceUser.anonymous());
        var clientMgr = new SelectableChannelManager(clientCtx, 8192, SelectableChannelManager.NO_TIMEOUT_SELECT);
        clientCtx.setAttribute("channelManager", clientMgr);
        clientMgr.startEventLoop();
        DnsClientService clientService = null;
        try {
            serverService.connect(serverCtx);
            int port = serverService.port();
            assertThat(port).isPositive();

            clientService = DnsClientService.builder("localhost", port)
                    .timeout(QUERY_DEADLINE)
                    .name("eval-dns-client")
                    .build();
            clientService.connect(clientCtx);
            measure("service", clientService::query);
        } finally {
            if (clientService != null && clientService.isConnected()) {
                try { clientService.disconnect(clientCtx); } catch (Exception ignored) {}
            }
            if (serverService.isConnected()) {
                try { serverService.disconnect(serverCtx); } catch (Exception ignored) {}
            }
            clientMgr.stopEventLoop();
            clientMgr.close();
            serverMgr.stopEventLoop();
            serverMgr.close();
        }
    }

    /** Runs the workload and emits the EVAL lines for one branch. */
    private static void measure(String branch, ThrowingFunction<DnsMessage, DnsMessage> query)
            throws Exception {
        System.out.printf("EVAL dns %s os \"%s\"%n", branch, System.getProperty("os.name"));

        // Warmup: JIT hot, connection/channel state settled.
        for (int i = 0; i < WARMUP_QUERIES; i++) {
            checkSmall(query.apply(smallQuery()));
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
            long[] latencies = new long[SMALL_QUERIES + BULK_QUERIES];
            int i = 0;
            for (int j = 0; j < SMALL_QUERIES; j++) {
                latencies[i++] = timedQuery(
                        () -> checkSmall(query.apply(smallQuery())),
                        branch, "small #" + j + " run " + run + " (query " + i + ")");
            }
            for (int j = 0; j < BULK_QUERIES; j++) {
                latencies[i++] = timedQuery(
                        () -> checkBulk(query.apply(bulkQuery())),
                        branch, "bulk #" + j + " run " + run + " (query " + i + ")");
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

            System.out.printf("EVAL dns %s throughput_r%d %.2f queries_per_s%n", branch, run, tp);
            System.out.printf("EVAL dns %s p50_r%d %.2f ms%n", branch, run, p50[run - 1]);
            System.out.printf("EVAL dns %s p99_r%d %.2f ms%n", branch, run, p99[run - 1]);
            System.out.printf("EVAL dns %s vthreads_delta_r%d %d threads%n", branch, run, v1 - v0);
            System.out.printf("EVAL dns %s os_threads_delta_r%d %d threads%n", branch, run, o1 - o0);
            System.out.printf("EVAL dns %s heap_delta_r%d %.2f MB%n", branch, run, (h1 - h0) / 1e6);
        }

        double tpMedian = median(throughput);
        double p50Median = median(p50);
        double p99Median = median(p99);
        System.out.printf("EVAL dns %s throughput_median %.2f queries_per_s%n", branch, tpMedian);
        System.out.printf("EVAL dns %s p50_median %.2f ms%n", branch, p50Median);
        System.out.printf("EVAL dns %s p99_median %.2f ms%n", branch, p99Median);

        // Sanity — the measurement is the evidence, but a broken branch must
        // fail loudly, not publish numbers.
        assertThat(tpMedian).isPositive();
        assertThat(p99Median).isLessThan(5000);
    }

    /** Times one query and verifies its response shape (the branch must work). */
    private static long timedQuery(ThrowingRunnable query, String branch, String context) {
        long t0 = System.nanoTime();
        try {
            query.run();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new AssertionError(
                    "eval query failed on branch " + branch + " — " + context, e);
        }
        return System.nanoTime() - t0;
    }

    /** A query call whose response must have the small-answer shape. */
    private static void checkSmall(DnsMessage response) {
        assertThat(response.header().rCode()).isEqualTo(ResponseCode.NOERROR);
        assertThat(response.answers()).hasSize(1);
    }

    /** A query call whose response must be the untruncated bulk answer. */
    private static void checkBulk(DnsMessage response) {
        // tc == false proves the TC→TCP fallback delivered the full answer.
        assertThat(response.header().tc()).isFalse();
        assertThat(response.header().rCode()).isEqualTo(ResponseCode.NOERROR);
        assertThat(response.answers()).hasSize(BULK_RECORDS);
    }

    private static DnsMessage smallQuery() {
        return DnsMessage.query("example.com.", RecordType.A);
    }

    private static DnsMessage bulkQuery() {
        return DnsMessage.query("bulk.example.com.", RecordType.A);
    }

    /** Identical zone for both branches: one A record + a 60-record bulk name. */
    private static AuthoritativeZone zone() {
        var zone = AuthoritativeZone.create("example.com", "ns1.example.com",
                "admin.example.com", 1L, 3600, 900, 604800, 86400);
        zone.addRecord(DnsRecord.of("example.com.", 3600, ARecord.of("93.184.216.34")));
        for (int i = 0; i < BULK_RECORDS; i++) {
            zone.addRecord(DnsRecord.of("bulk.example.com.", 300,
                    ARecord.of("10.0." + (i / 250) + "." + (i % 250))));
        }
        return zone;
    }

    private static double median(double[] values) {
        var sorted = values.clone();
        Arrays.sort(sorted);
        return sorted[sorted.length / 2];
    }

    /** A check that may throw (checked) exceptions — the query calls do. */
    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    /** A query call that may throw (checked) exceptions. */
    @FunctionalInterface
    private interface ThrowingFunction<T, R> {
        R apply(T t) throws Exception;
    }
}
