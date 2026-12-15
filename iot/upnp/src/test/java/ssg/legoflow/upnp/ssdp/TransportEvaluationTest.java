package ssg.legoflow.upnp.ssdp;

import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import ssg.legoflow.upnp.ssdp.service.SsdpServiceService;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Test;
import java.lang.management.ManagementFactory;
import java.net.Inet4Address;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.ConcurrentLinkedQueue;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A/B transport evaluation for the upnp module (enforce_dpdf Phase 15).
 * The identical workload — a NOTIFY ssdp:alive firehose (one datagram per
 * device announcement, the SSDP steady-state; the M-SEARCH rate is
 * bounded by the MX wait and cannot discriminate) — is received through
 * BOTH branches:
 *
 * <ul>
 * <li><b>socket-receiver</b> — the self-owned-channel {@link SsdpService}
 *     (blocking receive on its own virtual thread);</li>
 * <li><b>service-receiver</b> — {@link SsdpServiceService} on the
 *     channel-manager selector (manager-driven {@code onDatagram}).</li>
 * </ul>
 *
 * <p>The firehose is a branch-neutral raw datagram channel, and both
 * receivers join the group on the same interface — the kernel delivers
 * every firehose datagram to BOTH (verified: group delivery reaches all
 * joined :1900 sockets). The branch difference is measured on EVERY
 * datagram: per-event delivery gap (p50/p99), event rate, and the
 * thread/heap footprint deltas.
 *
 * <p>Results are printed machine-greppable ({@code EVAL upnp
 * <branch> <metric> <value> <unit>}) and land in
 * {@code doc/plans/enforce_dpdf/WIP.md} as the evidence for the
 * keep-both-vs-service-prevailing decision. The test asserts
 * correctness and sanity, never an A/B ordering — the numbers are the
 * evidence.
 *
 * <p>Tagged {@code transport-eval} so the measurements can be excluded
 * from a budget-constrained CI run in one place if ever needed.
 *
 * <p>Skipped (not failed) where the environment cannot run it — the same
 * gate pattern as {@code SsdpServiceBranchE2ETest}: no multicast-capable
 * IPv4 interface, a port-1900/group-join refusal, {@code SO_REUSEPORT}
 * unsupported (Java on Windows), or a multicast-capable interface with
 * no multicast route (VPN/corporate networks — a {@code
 * NoRouteToHostException} on send). CI run 130410383915 hit both: the
 * Windows agent threw {@code UnsupportedOperationException} from the
 * {@code :1900} bind and the macOS agent had no multicast route — the
 * un-gated eval test failed the platform builds instead of skipping.
 */
@Tag("transport-eval")
@Timeout(300)
class TransportEvaluationTest {

    private static final int EVENTS_PER_RUN = 500;
    private static final int WARMUP = 20;
    private static final int RUNS = 5;
    /** Receive deadline per run — a hang detector, not a rate limiter. */
    private static final long RECEIVE_DEADLINE_MS = 10_000;

    /** A multicast-capable, up, non-loopback interface with an IPv4 address. */
    private static NetworkInterface iface() throws SocketException {
        var ifaces = NetworkInterface.getNetworkInterfaces();
        while (ifaces.hasMoreElements()) {
            var ni = ifaces.nextElement();
            if (!ni.isUp() || ni.isLoopback() || !ni.supportsMulticast()) {
                continue;
            }
            var addresses = ni.getInetAddresses();
            while (addresses.hasMoreElements()) {
                if (addresses.nextElement() instanceof Inet4Address i4 && !i4.isLoopbackAddress()) {
                    return ni;
                }
            }
        }
        throw new SocketException("no multicast-capable IPv4 interface — SSDP eval requires one");
    }

    @Test
    void evalSocketReceiver() throws Exception {
        // Environment gate (SsdpServiceBranchE2ETest pattern): no
        // multicast IPv4 interface, SO_REUSEPORT unsupported (Windows),
        // or a :1900/group-join refusal → skip, don't fail.
        SsdpService service;
        try {
            service = new SsdpService(iface());
            service.start();
        } catch (Exception e) {
            Assumptions.assumeTrue(false, "upnp A/B eval unavailable (socket branch) — " + e);
            return; // unreachable — assumeTrue(false) throws TestAbortedException
        }
        try {
            evaluate("socket-receiver", service::addListener);
        } finally {
            service.close();
        }
    }

    @Test
    void evalServiceReceiver() throws Exception {
        var ctx = new DefaultServiceContext(ServiceUser.anonymous());
        var mgr = new SelectableChannelManager(ctx, 8192, 50);
        ctx.setAttribute("channelManager", mgr);
        mgr.startEventLoop();
        SsdpServiceService service;
        try {
            service = SsdpServiceService.builder(iface()).name("eval-ssdp-receiver").build();
            service.connect(ctx);
        } catch (Exception e) {
            // Same environment gate as evalSocketReceiver — tear the rig
            // down, then abort (a skip, not a failure).
            mgr.stopEventLoop();
            mgr.close();
            Assumptions.assumeTrue(false, "upnp A/B eval unavailable (service branch) — " + e);
            return; // unreachable — assumeTrue(false) throws TestAbortedException
        }
        try {
            evaluate("service-receiver", service.core()::addListener);
        } finally {
            try { service.disconnect(ctx); } catch (Exception ignored) {}
            mgr.stopEventLoop();
            mgr.close();
        }
    }

    /**
     * Runs the firehose against one receiver and emits the EVAL lines.
     * The listener factory is the branch's event surface (both expose
     * the identical {@code SsdpListener} contract).
     */
    private static void evaluate(String branch,
                                 java.util.function.Consumer<SsdpListener> addListener) throws Exception {
        System.out.printf("EVAL upnp %s os \"%s\"%n", branch, System.getProperty("os.name"));
        var rt = Runtime.getRuntime();
        var networkInterface = iface();

        try (var sender = firehoseChannel(networkInterface)) {
            // Multicast EGRESS probe — the setup gate above cannot see
            // this one: a VPN/corporate network may expose a
            // multicast-capable interface and let the :1900 bind and
            // group join succeed, yet have no multicast route, so the
            // first SEND throws NoRouteToHostException (observed on a
            // macOS CI agent, run 130410383915). One probe datagram to
            // the group (unparseable by real UPnP stacks — the full run
            // sends ~5000 NOTIFYs, this is negligible) turns the
            // environment failure into a skip.
            try {
                sender.send(ByteBuffer.wrap("legoflow-ssdp-eval-probe".getBytes(StandardCharsets.US_ASCII)),
                        SsdpConstants.getMulticastSocketAddress());
            } catch (Exception e) {
                Assumptions.assumeTrue(false, "upnp A/B eval unavailable (multicast egress) — " + e);
            }
            // The measuring listener: timestamps each eval discovery.
            var arrivals = new ConcurrentLinkedQueue<Long>();
            var corrupt = new java.util.concurrent.atomic.AtomicInteger();
            SsdpListener listener = event -> {
                if (event instanceof SsdpEvent.DeviceDiscovered d
                        && d.usn().startsWith("eval-")) {
                    if (!d.usn().matches("eval-.+-r\\d+-\\d+")) {
                        corrupt.incrementAndGet();
                        return;
                    }
                    arrivals.offer(System.nanoTime());
                }
            };
            addListener.accept(listener);

            // Warmup: JIT hot, receive path settled.
            for (int i = 0; i < WARMUP; i++) {
                sender(alive("eval-warmup", "r0", i), sender);
            }
            Thread.sleep(250);

            double[] throughput = new double[RUNS];
            double[] p50 = new double[RUNS];
            double[] p99 = new double[RUNS];

            for (int run = 1; run <= RUNS; run++) {
                long v0 = Thread.getAllStackTraces().size();
                long o0 = ManagementFactory.getThreadMXBean().getThreadCount();
                long h0 = rt.totalMemory() - rt.freeMemory();

                arrivals.clear();
                long t0 = System.nanoTime();
                for (int j = 0; j < EVENTS_PER_RUN; j++) {
                    sender(alive(branch, "r" + run, j), sender);
                }
                // The receive deadline: a hang detector, not a rate limiter.
                long deadline = System.nanoTime() + RECEIVE_DEADLINE_MS * 1_000_000;
                while (arrivals.size() < EVENTS_PER_RUN && System.nanoTime() < deadline) {
                    Thread.sleep(5);
                }
                long fetchDoneNs = System.nanoTime();

                long v1 = Thread.getAllStackTraces().size();
                long o1 = ManagementFactory.getThreadMXBean().getThreadCount();
                long h1 = rt.totalMemory() - rt.freeMemory();

                var stamps = arrivals.stream().toArray(Long[]::new);
                Arrays.sort(stamps);
                int n = stamps.length;
                // Inter-event gaps: the per-dgram delivery cost the core sees.
                long[] gaps = new long[Math.max(0, n - 1)];
                for (int i = 1; i < n; i++) {
                    gaps[i - 1] = stamps[i] - stamps[i - 1];
                }
                Arrays.sort(gaps);
                double tp = n / ((fetchDoneNs - t0) / 1e9);
                throughput[run - 1] = tp;
                p50[run - 1] = gaps.length > 0 ? gaps[gaps.length / 2] / 1e6 : 0;
                p99[run - 1] = gaps.length > 0 ? gaps[(int) (gaps.length * 0.99)] / 1e6 : 0;

                System.out.printf("EVAL upnp %s received_r%d %d/%d events%n", branch, run, n, EVENTS_PER_RUN);
                System.out.printf("EVAL upnp %s throughput_r%d %.2f events_per_s%n", branch, run, tp);
                System.out.printf("EVAL upnp %s p50_r%d %.2f ms%n", branch, run, p50[run - 1]);
                System.out.printf("EVAL upnp %s p99_r%d %.2f ms%n", branch, run, p99[run - 1]);
                System.out.printf("EVAL upnp %s vthreads_delta_r%d %d threads%n", branch, run, v1 - v0);
                System.out.printf("EVAL upnp %s os_threads_delta_r%d %d threads%n", branch, run, o1 - o0);
                System.out.printf("EVAL upnp %s heap_delta_r%d %.2f MB%n", branch, run, (h1 - h0) / 1e6);
            }

            double tpMedian = median(throughput);
            double p50Median = median(p50);
            double p99Median = median(p99);
            System.out.printf("EVAL upnp %s throughput_median %.2f events_per_s%n", branch, tpMedian);
            System.out.printf("EVAL upnp %s p50_median %.2f ms%n", branch, p50Median);
            System.out.printf("EVAL upnp %s p99_median %.2f ms%n", branch, p99Median);

            // Sanity — the measurement is the evidence, but a broken branch
            // must fail loudly, not publish numbers.
            assertThat(corrupt.get())
                    .as("every delivered event must be a well-formed eval USN")
                    .isZero();
            assertThat(tpMedian).as("the firehose must be delivered").isPositive();
            assertThat(p99Median).isLessThan(1000);
        }
    }

    private static void sender(SsdpMessage message, DatagramChannel sender) throws Exception {
        sender.send(ByteBuffer.wrap(message.serialize().getBytes(StandardCharsets.UTF_8)),
                SsdpConstants.getMulticastSocketAddress());
    }

    private static SsdpMessage alive(String branch, String run, int index) {
        return SsdpMessage.alive(
                "http://eval.local/desc.xml",
                "upnp:legoflow-eval",
                "eval-" + branch + "-" + run + "-" + index,
                "LegoFlow/0.2", 1800);
    }

    /**
     * The branch-neutral firehose: a raw datagram channel that sends to
     * the group but joins nothing (it receives none of its own traffic).
     */
    private static DatagramChannel firehoseChannel(NetworkInterface networkInterface) throws Exception {
        // No SO_REUSEPORT: the sender binds an ephemeral port and joins
        // nothing — the option would only add a setOption failure surface
        // on platforms that do not expose it (the Windows JDK).
        var channel = DatagramChannel.open(java.net.StandardProtocolFamily.INET)
                .setOption(java.net.StandardSocketOptions.SO_REUSEADDR, true)
                .setOption(java.net.StandardSocketOptions.IP_MULTICAST_TTL, 4)
                .setOption(java.net.StandardSocketOptions.IP_MULTICAST_IF, networkInterface);
        channel.bind(new InetSocketAddress(0));
        channel.configureBlocking(false);
        return channel;
    }

    private static double median(double[] values) {
        var sorted = values.clone();
        Arrays.sort(sorted);
        return sorted[sorted.length / 2];
    }
}
