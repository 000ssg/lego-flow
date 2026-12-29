package ssg.legoflow.interop.upnp;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Timeout;
import ssg.legoflow.upnp.device.DeviceDescription;
import ssg.legoflow.upnp.device.ScpdDocument;
import ssg.legoflow.upnp.device.ServiceDescription;
import ssg.legoflow.upnp.gena.EventMessage;
import ssg.legoflow.upnp.gena.GenaSubscriber;
import ssg.legoflow.upnp.soap.SoapClient;
import ssg.legoflow.upnp.soap.SoapResponse;
import ssg.legoflow.upnp.ssdp.SsdpEvent;
import ssg.legoflow.upnp.ssdp.SsdpListener;
import ssg.legoflow.upnp.ssdp.SsdpMessage;
import ssg.legoflow.upnp.ssdp.SsdpService;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.StandardProtocolFamily;
import java.net.StandardSocketOptions;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * UPnP interop — FORWARD cell: the lego control-point side against the
 * reference IGD, miniupnpd 2.3.1 (Debian bookworm package — the maintained
 * IGD lineage; the original upnpd reference stopped at 1.1.1/2013). The
 * live-verified reference shape (the golden evidence for every assertion
 * below) is recorded in the WIP.md §8.40 ledger entry.
 *
 * <p><b>Network reality (why this group differs from every other interop
 * group)</b>: UPnP discovery is L2 MULTICAST (SSDP 239.255.255.250:1900).
 * The reference runs {@code network_mode: host} and this test must run IN
 * THE SAME network namespace: on CI ubuntu the host-net container IS the
 * runner's netns (the same one this JVM runs in); locally under Colima
 * the VM's netns is unreachable from the Mac (host-net mode has no
 * published ports) — the reachability gate in {@link #setUp()} SKIPs
 * (never fails) there, and the cross-stack leg is CI-verified. The
 * reference is reached at the netns's own LAN IP:5000 — NOT 127.0.0.1
 * (miniupnpd refuses HTTP peers outside the LAN defined by
 * {@code listening_ip}: "is not from a LAN, closing" — verified live).
 *
 * <p><b>Wire pins (live-captured from this exact reference, WIP §8.40)</b>:
 * <ul>
 *   <li>SSDP USN format is {@code UDN::NT}:
 *       {@code uuid:00000000-…::urn:schemas-upnp-org:device:InternetGatewayDevice:1}
 *       — the v1 IGD USN appears ONLY in the M-SEARCH 200 OK (miniupnpd
 *       matches searches against the DESCRIPTION, which
 *       {@code force_igd_desc_v1=yes} pins to IGDv1; the NOTIFY burst
 *       advertises the v2 USN set + {@code upnp:rootdevice} + the v1
 *       SERVICE USNs regardless).
 *   <li>M-SEARCH 200 OK: {@code CACHE-CONTROL: max-age=120},
 *       {@code SERVER: Debian/<kernel> UPnP/1.1 MiniUPnPd/2.3.1} (the
 *       kernel version is environment-dependent — the pin is the
 *       product token), {@code LOCATION: http://<lan>:5000/rootDesc.xml},
 *       the search target ECHOED in {@code ST} (no NT header on the
 *       response).
 *   <li>ssdp:all answers 13 200 OKs: rootdevice + IGDv2 device USNs +
 *       v1/v2 service USNs + one BARE-UDN USN (USN = the UDN alone —
 *       the search-by-UDN advertisement, UDA §1.5.1).
 *   <li>NOTIFY loopback: the reference egresses its NOTIFY socket with
 *       {@code IP_MULTICAST_LOOP=0} (upstream 2.3.1 {@code minissdp.c}:
 *       {@code loopchar = 0}) — a co-located control point in the same
 *       netns receives 0 of the every-5 s bursts (verified: a joined
 *       local socket got 0 while a self-sent LOOP=1 datagram
 *       round-tripped). The NOTIFY leg is therefore measure-or-skip
 *       gated; discovery is pinned by the M-SEARCH leg (RFC 6331).
 *   <li>Root description (IGDv1): L3Forwarding on the ROOT device
 *       ({@code /ctl/L3F}), WANCommonInterfaceConfig on WANDevice
 *       ({@code /ctl/CmnIfCfg}), WANIPConnection on WANConnectionDevice
 *       ({@code /ctl/IPConn}); control/event URLs are RELATIVE — resolved
 *       against LOCATION; deterministic UDN at every device level.
 *   <li>SOAP (exact output-argument names from the live responses):
 *       GetStatusInfo → {@code NewConnectionStatus=Connected,
 *       NewLastConnectionError=ERROR_NONE, NewUptime=<ui4>};
 *       GetConnectionTypeInfo → {@code NewConnectionType=IP_Routed,
 *       NewPossibleConnectionTypes=IP_Routed};
 *       GetCommonLinkProperties → {@code NewPhysicalLinkStatus=Up}
 *       ({@code NewWANAccessType} is environment-dependent — shape only);
 *       GetExternalIPAddress → {@code NewExternalIPAddress} (empty behind
 *       NAT, the public IP on the runner — shape only).
 *   <li>GENA: SUBSCRIBE → SID + {@code Timeout: Second-60} → initial
 *       NOTIFY {@code SEQ: 0} with the five {@code sendEvents="yes"}
 *       state variables (PossibleConnectionTypes, ConnectionStatus,
 *       ExternalIPAddress, PortMappingNumberOfEntries, SystemUpdateID) →
 *       UNSUBSCRIBE within the 60 s window (the reference removes a
 *       subscriber whose callback delivery fails and 412s on expired
 *       SIDs — spec-correct; the unsubscribe here is immediate).
 * </ul>
 *
 * <p><b>READ-ONLY contract</b>: the tests never request a port mapping
 * (AddPortMapping) — on a shared CI runner that mutates the host's NAT
 * rules.
 *
 * <p><b>Load-tolerance budgets</b> (D-38 30 s scale): each discovery /
 * NOTIFY / event wait is a 30 s latch — the reference answers in seconds
 * (NOTIFY every 5 s on {@code notify_interval=5}, M-SEARCH 200 OK in
 * ~55 ms live), so the budget bounds a stalled environment, not the
 * protocol. The class backstop outlasts the sum of the per-test budgets.
 *
 * @since 0.1.0
 */
@Tag("interop-upnp")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(value = 300, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class UpnpUpnpdClientInteropTest {

    /** The deterministic UDN — the reference's config-independent identity. */
    private static final String UDN = "uuid:00000000-0000-0000-0000-000000000000";
    private static final String IGD_V1 =
            "urn:schemas-upnp-org:device:InternetGatewayDevice:1";
    private static final String IGD_V1_USN = UDN + "::" + IGD_V1;
    private static final String ROOTDEVICE_USN = UDN + "::upnp:rootdevice";
    private static final String L3F_USN =
            UDN + "::urn:schemas-upnp-org:service:Layer3Forwarding:1";

    private static final String SERVICE_L3 =
            "urn:schemas-upnp-org:service:Layer3Forwarding:1";
    private static final String SERVICE_WAN_COMMON =
            "urn:schemas-upnp-org:service:WANCommonInterfaceConfig:1";
    private static final String SERVICE_WAN_IP_CONN =
            "urn:schemas-upnp-org:service:WANIPConnection:1";
    private static final String SERVICE_ID_WAN_IP_CONN =
            "urn:upnp-org:serviceId:WANIPConn1";

    private static final int HTTP_TIMEOUT_MS = 10_000;
    private static final long DISCOVERY_BUDGET_MS = 30_000;
    /**
     * Measure-or-skip window for the NOTIFY loopback gate (setUp): one
     * reference NOTIFY interval (5 s live) + margin for a load-stalled
     * runner. A raw probe, NOT the SsdpService — the probe must not
     * consume the service's first-sight-per-USN state that
     * {@link #testNotifyAlive} latches on.
     */
    private static final long NOTIFY_PROBE_BUDGET_MS = 10_000;
    /** Live-pinned: the reference answers M-SEARCH with max-age=120. */
    private static final int PINNED_MAX_AGE = 120;

    private NetworkInterface iface;
    private String host;
    private int port;
    private SsdpService ssdp;
    /** Set in setUp: whether the reference loops its NOTIFYs back to a
     * co-located joined socket (miniupnpd does NOT — see
     * {@link #probeNotifyLoopback()}). */
    private boolean notifyLoopback;

    private HttpClient http() {
        return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    private String httpGet(String path) throws Exception {
        var request = HttpRequest.newBuilder()
                .uri(URI.create("http://" + host + ":" + port + path))
                .timeout(Duration.ofMillis(HTTP_TIMEOUT_MS))
                .GET().build();
        var response = http().send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("GET %s", path).isEqualTo(200);
        return response.body();
    }

    /**
     * The netns's PRIMARY interface (the one the reference's entrypoint
     * used: its default-route iface) — preferred physical names
     * (en-/eth-/wlan-prefixed) over tunnels (the module's
     * findAllPhysicalInterfaces precedence).
     *
     * @return the interface, or {@code null} where none fits (SKIP)
     */
    private static NetworkInterface pickMulticastInterface() {
        try {
            for (var candidate : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (candidate.isLoopback() || !candidate.isUp()) {
                    continue;
                }
                var names = candidate.getName().toLowerCase();
                if (!names.startsWith("en") && !names.startsWith("eth") && !names.startsWith("wlan")) {
                    continue;
                }
                if (Collections.list(candidate.getInetAddresses()).stream()
                        .anyMatch(a -> a instanceof Inet4Address)) {
                    return candidate;
                }
            }
        } catch (java.net.SocketException e) {
            // the environment cannot enumerate interfaces — the caller SKIPs
        }
        return null;
    }

    /**
     * The netns's LAN IP on that interface (the same one the reference
     * resolved into {@code listening_ip}); overridable via
     * {@code interop.upnpd.host}.
     */
    private static String lanHost(NetworkInterface on) throws Exception {
        var override = System.getProperty("interop.upnpd.host");
        if (override != null && !override.isBlank()) {
            return override;
        }
        for (var addr : Collections.list(on.getInetAddresses())) {
            if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                return addr.getHostAddress();
            }
        }
        throw new IllegalStateException("no IPv4 address on " + on.getName());
    }

    /**
     * Environment gate (SKIP, never fail): the reference must be
     * reachable at the netns's LAN IP — false when this JVM is NOT in
     * the reference's network namespace (local Colima: the Mac cannot
     * reach the VM's host-net container). Bounded retry (the
     * FtpInteropTest @BeforeAll shape: the reference may still be
     * settling behind the gate).
     */
    private boolean referenceReachable() {
        long[] backoffMs = {0, 200, 500, 1000, 2000};
        for (var delay : backoffMs) {
            if (delay > 0) {
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            try {
                var request = HttpRequest.newBuilder()
                        .uri(URI.create("http://" + host + ":" + port + "/rootDesc.xml"))
                        .timeout(Duration.ofSeconds(5))
                        .GET().build();
                var response = http().send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200) {
                    return true;
                }
            } catch (Exception e) {
                // retry
            }
        }
        return false;
    }

    /**
     * Multicast environment gate — the module's SsdpMulticastEnv shape
     * (a test-scope helper in iot/upnp, inlined here the way the module
     * inlines it into its demo tests): a SO_REUSEPORT capability probe
     * + one probe datagram to the SSDP group on the chosen interface
     * (the send-side case the bind gate cannot see — a VPN-captured
     * 224.0.0.0/4 route). Measure or skip — never fail an environment.
     */
    private void assumeMulticastEgress() {
        boolean reusePort;
        try (var channel = java.nio.channels.DatagramChannel.open(
                StandardProtocolFamily.INET)) {
            channel.setOption(StandardSocketOptions.SO_REUSEPORT, true);
            reusePort = true;
        } catch (UnsupportedOperationException unsupported) {
            reusePort = false;
        } catch (IOException e) {
            // An open failure is not a support verdict — the rig's own
            // bind is the one that skips where the port is refused.
            reusePort = true;
        }
        assumeTrue(reusePort,
                "SO_REUSEPORT unsupported on this JDK — the SSDP rig cannot run");

        try (var probe = java.nio.channels.DatagramChannel.open(
                StandardProtocolFamily.INET)
                .setOption(StandardSocketOptions.SO_REUSEADDR, true)
                .setOption(StandardSocketOptions.IP_MULTICAST_TTL, 4)
                .setOption(StandardSocketOptions.IP_MULTICAST_LOOP, true)
                .setOption(StandardSocketOptions.IP_MULTICAST_IF, iface)) {
            try {
                probe.setOption(StandardSocketOptions.SO_REUSEPORT, true);
            } catch (UnsupportedOperationException unsupported) {
                // best-effort, like the module's own gate
            }
            probe.bind(new InetSocketAddress(1900));
            probe.send(ByteBuffer.wrap("legoflow-interop-upnp-probe".getBytes(
                            StandardCharsets.US_ASCII)),
                    new InetSocketAddress(InetAddress.getByName("239.255.255.250"), 1900));
        } catch (Exception e) {
            assumeTrue(false, "multicast egress unavailable on " + iface.getName() + " — "
                    + e + " (a VPN may have captured 224.0.0.0/4 — the module's "
                    + "Network Diagnostics)");
        }
    }

    @BeforeAll
    void setUp() throws Exception {
        this.iface = pickMulticastInterface();
        assumeTrue(iface != null,
                "no physical (en*/eth*/wlan*) multicast interface with an IPv4 address");
        this.host = lanHost(iface);
        this.port = Integer.getInteger("interop.upnpd.port", 5000);

        assumeTrue(referenceReachable(),
                "the reference IGD is not reachable at " + host + ":" + port
                        + " — this JVM is not in the reference's network namespace "
                        + "(local Colima mode: the VM's host-net container is unreachable "
                        + "from the Mac; the cross-stack leg runs on CI ubuntu, where a "
                        + "host-net container IS the runner's netns)");

        assumeMulticastEgress();

        ssdp = new SsdpService(iface);
        ssdp.start();
        this.notifyLoopback = probeNotifyLoopback();
    }

    @AfterAll
    void tearDown() throws Exception {
        if (ssdp != null) {
            ssdp.close();
        }
    }

    /**
     * Measure-or-skip gate for the NOTIFY leg: a RAW joined socket (not
     * the SsdpService — the probe must not consume the service's
     * first-sight-per-USN state that {@link #testNotifyAlive} latches
     * on) counts the reference's NOTIFY datagrams for one interval +
     * margin.
     *
     * <p><b>The verified reference quirk</b>: miniupnpd deliberately
     * egresses its NOTIFY socket with {@code IP_MULTICAST_LOOP=0}
     * (upstream 2.3.1 {@code minissdp.c},
     * {@code OpenAndConfSSDPNotifySocket}: {@code unsigned char
     * loopchar = 0;}) — a control point CO-LOCATED in the same netns
     * therefore never receives its NOTIFYs (verified live: a joined
     * local socket received 0 of 3 bursts while a self-sent LOOP=1
     * datagram round-tripped through the same socket). A spec-compliant
     * control point must discover via M-SEARCH (RFC 6331's polling
     * path) and must not depend on NOTIFY from a co-located device —
     * the M-SEARCH legs of this class are the interop pin; lego's
     * NOTIFY handling is pinned in the iot/upnp suite where lego is the
     * sender. Where a reference DOES loop (a different IGD), the gate
     * passes and {@link #testNotifyAlive} runs; on miniupnpd it SKIPs
     * (never fails) with this rationale.
     */
    private boolean probeNotifyLoopback() {
        try (var channel = java.nio.channels.DatagramChannel.open(
                StandardProtocolFamily.INET)
                .setOption(StandardSocketOptions.SO_REUSEADDR, true)
                .setOption(StandardSocketOptions.SO_REUSEPORT, true)
                .setOption(StandardSocketOptions.IP_MULTICAST_TTL, 4)
                .setOption(StandardSocketOptions.IP_MULTICAST_LOOP, true)
                .setOption(StandardSocketOptions.IP_MULTICAST_IF, iface)) {
            channel.bind(new InetSocketAddress(1900));
            channel.join(InetAddress.getByName("239.255.255.250"), iface);
            channel.configureBlocking(false);
            var buf = ByteBuffer.allocate(4096);
            long deadline = System.nanoTime()
                    + TimeUnit.MILLISECONDS.toNanos(NOTIFY_PROBE_BUDGET_MS);
            while (System.nanoTime() < deadline) {
                while (channel.receive(buf) != null) {
                    buf.flip();
                    var payload = new byte[buf.remaining()];
                    buf.get(payload);
                    buf.clear();
                    if (new String(payload, StandardCharsets.US_ASCII).contains("NOTIFY")) {
                        return true;
                    }
                }
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * M-SEARCH by the v1 IGD device type → 200 OK. The wire pin:
     * miniupnpd matches the search against the DESCRIPTION (IGDv1 per
     * {@code force_igd_desc_v1=yes}) even though the NOTIFY set carries
     * the v2 USNs — the 441-byte 200 OK with
     * {@code USN: uuid:…::urn:schemas-upnp-org:device:InternetGatewayDevice:1}
     * is the capture. lego's {@code SsdpService.search()} sends with an
     * ephemeral source port and collects the unicast 200 OK on the
     * transient collector (the deterministic same-host path).
     */
    @Test
    void testMsearchByV1IGDType() throws Exception {
        CompletableFuture<List<SsdpMessage>> search = ssdp.search(IGD_V1);
        var responses = search.get(DISCOVERY_BUDGET_MS, TimeUnit.MILLISECONDS);
        var igd = responses.stream()
                .filter(m -> IGD_V1_USN.equals(m.usn().orElse(null)))
                .toList();
        assertThat(igd).as("200 OK for the v1 IGD USN (all %d): %s",
                responses.size(),
                responses.stream().map(SsdpMessage::usn).toList())
                .isNotEmpty();
        var message = igd.get(0);
        assertThat(message.location())
                .hasValue("http://" + host + ":" + port + "/rootDesc.xml");
        // The 200 OK ECHOES the search target in ST and carries no NT
        // header (live capture: ST=...InternetGatewayDevice:1, no NT) —
        // the pin is on the echo, not on a notification type.
        assertThat(message.searchTarget()).hasValue(IGD_V1);
        assertThat(message.server().orElse("")).contains("UPnP/1.1 MiniUPnPd");
        assertThat(message.maxAge()).isEqualTo(PINNED_MAX_AGE);
    }

    /**
     * M-SEARCH {@code ssdp:all} → the reference answers for each USN it
     * advertises. Live-pinned set (13 200 OKs on the deterministic UDN,
     * WIP §8.40): the {@code upnp:rootdevice} discovery entry point,
     * the IGDv2 device USNs, the v1/v2 SERVICE USNs (Layer3Forwarding:1,
     * WANCommonInterfaceConfig:1, …), and one BARE-UDN USN — USN equal
     * to the UDN alone, no {@code ::NT} suffix (the search-by-UDN
     * advertisement: a USN of the form {@code UDN} matches every device
     * level sharing the UDN, UDA §1.5.1). The pin: the three
     * characteristic members are present and every USN is on the
     * deterministic UDN (bare or {@code UDN::NT}-suffixed).
     */
    @Test
    void testMsearchAll() throws Exception {
        var responses = ssdp.searchAll().get(DISCOVERY_BUDGET_MS, TimeUnit.MILLISECONDS);
        assertThat(responses).isNotEmpty();
        var usns = responses.stream().map(SsdpMessage::usn).flatMap(java.util.Optional::stream).toList();
        assertThat(usns).as("ssdp:all USN set (all %d): %s", usns.size(), usns)
                .contains(ROOTDEVICE_USN, L3F_USN, UDN);
        assertThat(usns).allMatch(usn -> usn.startsWith(UDN));
    }

    /**
     * NOTIFY ssdp:alive: the reference advertises every 5 s
     * ({@code notify_interval=5}); the NOTIFY set is 13 USNs (the v2
     * device/service USNs + {@code upnp:rootdevice} + the v1 SERVICE
     * USNs L3Forwarding/WANCommonInterfaceConfig — the v1 IGD *device*
     * USN is M-SEARCH-only, see above). The 30 s latch bounds a stalled
     * delivery, never the protocol.
     *
     * <p><b>Measure-or-skip</b>: this leg requires the reference to
     * loop its NOTIFYs back to a co-located joined socket. miniupnpd
     * deliberately does not ({@code IP_MULTICAST_LOOP=0} on the NOTIFY
     * socket — upstream {@code minissdp.c} {@code loopchar = 0},
     * verified live + the raw probe in {@link #setUp()}); on such a
     * reference the test SKIPs with the rationale, and the discovery
     * pin is the M-SEARCH leg instead (RFC 6331's polling path is the
     * spec-mandated discovery mechanism).
     */
    @Test
    void testNotifyAlive() throws Exception {
        assumeTrue(notifyLoopback,
                "reference does not loop its NOTIFYs back to a co-located "
                        + "joined socket (miniupnpd sets IP_MULTICAST_LOOP=0 on the "
                        + "NOTIFY socket — upstream minissdp.c) — same-host NOTIFY "
                        + "reception is impossible; discovery is pinned by the "
                        + "M-SEARCH legs (RFC 6331 polling) and lego's NOTIFY "
                        + "handling by the iot/upnp suite (lego as sender)");
        var discovered = new CopyOnWriteArrayList<String>();
        var rootLatch = new CountDownLatch(1);
        SsdpListener listener = event -> {
            if (event instanceof SsdpEvent.DeviceDiscovered d) {
                discovered.add(d.usn());
                if (ROOTDEVICE_USN.equals(d.usn())) {
                    rootLatch.countDown();
                }
            }
        };
        ssdp.addListener(listener);
        try {
            assertThat(rootLatch.await(DISCOVERY_BUDGET_MS, TimeUnit.MILLISECONDS))
                    .as("NOTIFY alive for %s within 30 s (5 s cadence); saw %d USNs",
                            ROOTDEVICE_USN, discovered.size())
                    .isTrue();
        } finally {
            ssdp.removeListener(listener);
        }
        // The v1 Layer3Forwarding service USN rides in the same burst.
        assertThat(discovered).contains(L3F_USN);
    }

    /**
     * Root description: the lego {@code DeviceDescription} parser
     * against the reference's actual XML — the IGDv1 tree with the
     * services at their SPECIFIC device levels, the deterministic UDN
     * at every level, and the RELATIVE control/event URLs (a control
     * point resolves them against LOCATION).
     */
    @Test
    void testRootDescription() throws Exception {
        var root = DeviceDescription.parseXml(httpGet("/rootDesc.xml"));
        assertThat(root.deviceType()).isEqualTo(IGD_V1);
        assertThat(root.udn()).isEqualTo(UDN);
        assertThat(root.friendlyName()).isEqualTo("Debian router");
        assertThat(root.manufacturer()).isEqualTo("Debian");

        // L3Forwarding on the ROOT device.
        var rootServices = root.services().stream()
                .map(ServiceDescription::serviceType)
                .toList();
        assertThat(rootServices).containsExactly(SERVICE_L3);
        var l3 = root.services().get(0);
        assertThat(l3.controlUrl()).isEqualTo("/ctl/L3F");
        assertThat(l3.eventSubUrl()).isEqualTo("/evt/L3F");

        // Embedded tree: WANDevice with the WANConnectionDevice inside.
        assertThat(root.embeddedDevices()).hasSize(1);
        var wanDevice = root.embeddedDevices().get(0);
        assertThat(wanDevice.deviceType())
                .isEqualTo("urn:schemas-upnp-org:device:WANDevice:1");
        assertThat(wanDevice.udn()).isEqualTo(UDN);

        var wanCommon = wanDevice.services().stream()
                .map(ServiceDescription::serviceType)
                .toList();
        assertThat(wanCommon).containsExactly(SERVICE_WAN_COMMON);
        assertThat(wanDevice.services().get(0).controlUrl()).isEqualTo("/ctl/CmnIfCfg");

        assertThat(wanDevice.embeddedDevices()).hasSize(1);
        var wanConn = wanDevice.embeddedDevices().get(0);
        assertThat(wanConn.deviceType())
                .isEqualTo("urn:schemas-upnp-org:device:WANConnectionDevice:1");
        assertThat(wanConn.udn()).isEqualTo(UDN);

        // WANIPConnection with the serviceId the GENA leg subscribes.
        assertThat(wanConn.services()).hasSize(1);
        var wanIpConn = wanConn.services().get(0);
        assertThat(wanIpConn.serviceType()).isEqualTo(SERVICE_WAN_IP_CONN);
        assertThat(wanIpConn.serviceId()).isEqualTo(SERVICE_ID_WAN_IP_CONN);
        assertThat(wanIpConn.controlUrl()).isEqualTo("/ctl/IPConn");
        assertThat(wanIpConn.eventSubUrl()).isEqualTo("/evt/IPConn");
        assertThat(wanIpConn.scpdUrl()).isEqualTo("/WANIPCn.xml");
    }

    /**
     * SCPD documents: the lego {@code ScpdDocument} parser against the
     * reference's action/state-variable sets (action names pinned from
     * the live-fetched /WANIPCn.xml and /WANCfg.xml — note the 2.3.1
     * names: {@code GetConnectionTypeInfo} on WANIPConnection; the
     * WANCommonInterfaceConfig service exposes NO GetConnectionType).
     */
    @Test
    void testScpdDocuments() throws Exception {
        var wanIpScpd = ScpdDocument.parseXml(httpGet("/WANIPCn.xml"));
        assertThat(wanIpScpd.findAction("GetStatusInfo")).isPresent();
        assertThat(wanIpScpd.findAction("GetConnectionTypeInfo")).isPresent();
        assertThat(wanIpScpd.findAction("GetExternalIPAddress")).isPresent();
        assertThat(wanIpScpd.findStateVariable("ConnectionStatus")).isPresent();
        assertThat(wanIpScpd.findStateVariable("ExternalIPAddress")).isPresent();

        var wanCommonScpd = ScpdDocument.parseXml(httpGet("/WANCfg.xml"));
        assertThat(wanCommonScpd.findAction("GetCommonLinkProperties")).isPresent();
        assertThat(wanCommonScpd.findAction("GetTotalBytesSent")).isPresent();
        assertThat(wanCommonScpd.findStateVariable("PhysicalLinkStatus")).isPresent();
    }

    /**
     * SOAP GetStatusInfo (WANIPConnection): the lego {@code SoapClient}
     * envelope against the reference's actual response — the stable
     * values verified live in BOTH a NAT environment (local Colima VM:
     * Connected / ERROR_NONE) and a public WAN (CI runner).
     */
    @Test
    void testSoapGetStatusInfo() throws Exception {
        var controlUrl = URI.create("http://" + host + ":" + port + "/ctl/IPConn");
        try (var client = new SoapClient(Duration.ofSeconds(10))) {
            SoapResponse response = client.invoke(controlUrl, SERVICE_WAN_IP_CONN,
                    "GetStatusInfo", Map.of());
            assertThat(response.success()).as("SOAP fault: %s", response.fault()).isTrue();
            var out = response.outputArguments();
            assertThat(out.get("NewConnectionStatus")).isEqualTo("Connected");
            assertThat(out.get("NewLastConnectionError")).isEqualTo("ERROR_NONE");
            assertThat(out.get("NewUptime")).matches("\\d+");
        }
    }

    /**
     * SOAP GetConnectionTypeInfo (WANIPConnection): the 2.3.1 action
     * name (the IGD-spec GetConnectionType does not exist in this
     * reference's SCPD) with the live-pinned IP_Routed values.
     */
    @Test
    void testSoapGetConnectionTypeInfo() throws Exception {
        var controlUrl = URI.create("http://" + host + ":" + port + "/ctl/IPConn");
        try (var client = new SoapClient(Duration.ofSeconds(10))) {
            SoapResponse response = client.invoke(controlUrl, SERVICE_WAN_IP_CONN,
                    "GetConnectionTypeInfo", Map.of());
            assertThat(response.success()).as("SOAP fault: %s", response.fault()).isTrue();
            var out = response.outputArguments();
            assertThat(out.get("NewConnectionType")).isEqualTo("IP_Routed");
            assertThat(out.get("NewPossibleConnectionTypes")).isEqualTo("IP_Routed");
        }
    }

    /**
     * SOAP GetCommonLinkProperties (WANCommonInterfaceConfig): the
     * second service's control URL. NewPhysicalLinkStatus=Up is stable
     * (the reference runs ON that interface); NewWANAccessType is
     * environment-dependent (Cable on the VM/runner) — shape only.
     */
    @Test
    void testSoapGetCommonLinkProperties() throws Exception {
        var controlUrl = URI.create("http://" + host + ":" + port + "/ctl/CmnIfCfg");
        try (var client = new SoapClient(Duration.ofSeconds(10))) {
            SoapResponse response = client.invoke(controlUrl, SERVICE_WAN_COMMON,
                    "GetCommonLinkProperties", Map.of());
            assertThat(response.success()).as("SOAP fault: %s", response.fault()).isTrue();
            var out = response.outputArguments();
            assertThat(out.get("NewPhysicalLinkStatus")).isEqualTo("Up");
            assertThat(out.get("NewWANAccessType")).isNotBlank();
        }
    }

    /**
     * GetExternalIPAddress — RESPONSE SHAPE only: the value is
     * environment-dependent (empty behind NAT, the public IP on the
     * runner) — the READ-ONLY contract never asserts a specific value,
     * only the output-argument's presence (live: the NAT environment
     * answers 200 with an empty NewExternalIPAddress).
     */
    @Test
    void testSoapGetExternalIpAddressShape() throws Exception {
        var controlUrl = URI.create("http://" + host + ":" + port + "/ctl/IPConn");
        try (var client = new SoapClient(Duration.ofSeconds(10))) {
            SoapResponse response = client.invoke(controlUrl, SERVICE_WAN_IP_CONN,
                    "GetExternalIPAddress", Map.of());
            assertThat(response.success()).as("SOAP fault: %s", response.fault()).isTrue();
            assertThat(response.outputArguments()).containsKey("NewExternalIPAddress");
        }
    }

    /**
     * GENA: the full subscribe → initial NOTIFY → unsubscribe cycle
     * against the reference's event endpoint. The callback URL is the
     * netns LAN IP + the lego subscriber's ephemeral port (in a
     * host-net CI run the JVM IS the netns, so the reference's NOTIFY
     * reaches it; locally the whole class SKIPs before this leg).
     * The initial NOTIFY carries {@code SEQ: 0} with the five
     * {@code sendEvents="yes"} state variables — the ExternalIPAddress
     * VALUE is environment-dependent, its PRESENCE pinned.
     * UNSUBSCRIBE is immediate (inside the 60 s window — the reference
     * 412s on expired SIDs, spec-correct).
     */
    @Test
    void testGenaSubscribeNotifyUnsubscribe() throws Exception {
        var eventSubUrl = URI.create("http://" + host + ":" + port + "/evt/IPConn");
        var events = new CopyOnWriteArrayList<EventMessage>();
        var latch = new CountDownLatch(1);
        try (var subscriber = new GenaSubscriber(host, 0)) {
            subscriber.start();
            subscriber.addListener(event -> {
                events.add(event);
                latch.countDown();
            });
            var subscription = subscriber.subscribe(eventSubUrl, SERVICE_ID_WAN_IP_CONN,
                    Duration.ofSeconds(60));
            assertThat(subscription.sid()).isNotBlank();
            assertThat(subscription.callbackUrl().toString())
                    .startsWith("http://" + host + ":" + subscriber.getCallbackPort() + "/");

            assertThat(latch.await(DISCOVERY_BUDGET_MS, TimeUnit.MILLISECONDS))
                    .as("the initial GENA NOTIFY within 30 s (live: ~1 s)")
                    .isTrue();
            var event = events.get(0);
            assertThat(event.sid()).isEqualTo(subscription.sid());
            assertThat(event.seq()).isZero();
            var variables = event.changedVariables();
            assertThat(variables)
                    .containsKeys("PossibleConnectionTypes", "ConnectionStatus",
                            "ExternalIPAddress", "PortMappingNumberOfEntries", "SystemUpdateID");
            assertThat(variables.get("PossibleConnectionTypes")).isEqualTo("IP_Routed");
            assertThat(variables.get("ConnectionStatus")).isEqualTo("Connected");

            subscriber.unsubscribe(subscription);
        }
    }
}
