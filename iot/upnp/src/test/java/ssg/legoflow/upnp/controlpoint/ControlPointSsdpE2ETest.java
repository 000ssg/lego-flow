package ssg.legoflow.upnp.controlpoint;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import ssg.legoflow.upnp.ssdp.SsdpEvent;
import ssg.legoflow.upnp.ssdp.SsdpMulticastEnv;
import ssg.legoflow.upnp.ssdp.SsdpService;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * L3 E2E for the socket-branch {@link ControlPoint}: REAL multicast SSDP
 * on 239.255.255.250:1900 (loopback ON) between a device-side
 * {@link SsdpService} (NOTIFY alive/byebye, M-SEARCH) and a
 * {@code ControlPoint(iface)} on the same host, with the device
 * description XML fetched over loopback HTTP. Covers the whole
 * discovery pipeline that the unit tests cannot reach:
 * {@code handleSsdpEvent} dispatch, the USN→UDN extraction, the
 * description fetch/classification, the multi-service and embedded-device
 * registration, the UDN-alias dedupe, the failed-device record +
 * refresh retry, the SearchReceived log arm, the periodic M-SEARCH
 * re-scan, and the stop/close teardown of the SSDP service.
 *
 * <p>The identities are unique per test instance (random UUIDs) so real
 * UPnP stacks on the network cannot answer FOR the rig. Skipped (not
 * failed) where the environment cannot run it: no multicast-capable
 * IPv4 interface, or port 1900 held by the host's own UPnP stack — the
 * same gate as {@code SsdpServiceBranchE2ETest}.
 *
 * <p>Real UPnP stacks on the LAN (routers, media players) ARE discovered
 * by this CP and legitimately share its views: the group leg always
 * exposed them, and the search leg no longer drops them in a delivery
 * lottery — {@code SsdpService.search()} sends the M-SEARCH with an
 * EPHEMERAL source port and receives the 200 OK answers on the transient
 * socket bound to that port, so the answers land deterministically
 * (previously the same-host unicast to (hostIp, 1900) was delivered by
 * the kernel to ONE of the co-located :1900 sockets and starved on a
 * machine whose hash picked the wrong socket — CI 134593700627 /
 * 134701147783; see {@code SsdpServiceBranchE2ETest}'s javadoc).
 * Topology assertions therefore filter the rig UDN out of the CP views
 * ({@link #rigDevices}); absence assertions target the rig UDN — a LAN
 * device that answered an M-SEARCH may legitimately remain after the rig
 * device is removed.
 *
 * <p>Window recovery for the RIG is driven, not left to luck: the rig's
 * device core has no registered identities — it cannot answer the CP's
 * M-SEARCH (a core with no identities answers nothing) — so its ONLY
 * in-window recovery is the RELIABLE group-delivery NOTIFY leg, which
 * {@link #announce} re-sends every 5 s. A window in which every group
 * NOTIFY is dropped starves for the FULL latch budget regardless of
 * scale — CI run 134593700627 starved the 90 s latch this way in the
 * sibling suite, and the 30 s scale starved under the local 18-fork
 * `mvn -T 1C` regime. The 90 s latches / 120 s class backstop
 * (D-38/D-39) then bound a genuinely broken multicast environment.
 */
@Timeout(120)
class ControlPointSsdpE2ETest {

    private static final String SERVER_ID = "LegoFlow/0.2";
    private static final int MAX_AGE = 1800;

    private final UUID id = UUID.randomUUID();
    private final String nt = "upnp:legoflow-cp-e2e-" + id;

    private NetworkInterface iface;
    private SsdpService device;
    private ControlPoint cp;
    private HttpServer server;
    private ScheduledExecutorService announcer;

    @BeforeEach
    void startRig() throws IOException {
        var iface = multicastIface();
        Assumptions.assumeTrue(iface != null,
                "no multicast-capable IPv4 interface (e.g. Windows) — SSDP E2E skipped");
        Assumptions.assumeTrue(SsdpMulticastEnv.reusePortSupported(),
                "SO_REUSEPORT unsupported (e.g. Windows JDK) — SSDP E2E skipped");
        SsdpMulticastEnv.assumeMulticastEgress(iface);
        // Probe :1900 + group join before wiring anything: the host's own
        // UPnP stack (ControlCenter & co.) can hold the port, and a
        // restricted namespace can refuse the join.
        try {
            var probe = new SsdpService(iface);
            probe.start();
            probe.close();
        } catch (Exception e) {
            Assumptions.assumeTrue(false, "SSDP E2E unavailable — " + e);
        }
        this.iface = iface;

        device = new SsdpService(iface);
        device.start();

        // Window recovery (see the class javadoc): re-announces the
        // per-test USNs every 5 s on the reliable group-delivery leg.
        announcer = Executors.newSingleThreadScheduledExecutor(r -> {
            var t = new Thread(r, "e2e-cp-announcer");
            t.setDaemon(true);
            return t;
        });

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            var bytes = descriptionFor(exchange.getRequestURI().getPath())
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/xml; charset=\"UTF-8\"");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();

        cp = new ControlPoint(iface);
        cp.getMessageLog().setEnabled(true);
        cp.start();
    }

    @AfterEach
    void stopRig() {
        if (announcer != null) {
            announcer.shutdownNow();
            announcer = null;
        }
        if (cp != null) {
            try { cp.close(); } catch (Exception ignored) {}
        }
        if (device != null) {
            try { device.close(); } catch (IOException ignored) {}
        }
        if (server != null) server.stop(0);
    }

    private String location(String path) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + path;
    }

    private String usn(String suffix) {
        return "uuid:cp-e2e-" + suffix + "-" + id + "::" + nt;
    }

    /**
     * Three immediate advertises (per-datagram loss is normal — the
     * latch waits for the first that arrives) plus a 5 s periodic
     * re-announce of the same USN (the window's group-delivery recovery
     * — see the class javadoc). Returns the periodic handle: cancel it
     * before any phase that asserts the device is GONE (byebye /
     * removal / refresh), so a late re-announce cannot re-register the
     * device under the assertion.
     */
    private ScheduledFuture<?> announce(String path, String usn) throws IOException {
        var loc = location(path);
        for (int i = 0; i < 3; i++) {
            device.advertise(loc, nt, usn, SERVER_ID, MAX_AGE);
        }
        return reannounce(loc, usn);
    }

    /** The 5 s periodic re-announce of an already-announced USN. */
    private ScheduledFuture<?> reannounce(String loc, String usn) {
        return announcer.scheduleAtFixedRate(() -> {
            try {
                device.advertise(loc, nt, usn, SERVER_ID, MAX_AGE);
            } catch (IOException ignored) {
                // rig teardown — the latch outcome is already decided
            }
        }, 5, 5, TimeUnit.SECONDS);
    }

    private CountDownLatch awaitUdn(String udn) {
        var latch = new CountDownLatch(1);
        cp.addDeviceListener(new DeviceListener() {
            @Override
            public void onDeviceAdded(DeviceProxy d) {
                if (d.getUdn().equals(udn)) latch.countDown();
            }

            @Override
            public void onDeviceRemoved(DeviceProxy d) {
                if (d.getUdn().equals(udn)) latch.countDown();
            }
        });
        return latch;
    }

    /**
     * Filters a CP device view to this rig's UDN. With the deterministic
     * M-SEARCH response path (the core sends with an EPHEMERAL source
     * port — the 200 OK unicast lands on the single socket bound to it),
     * real UPnP stacks on the LAN (routers, media players) are now
     * RELIABLY discovered by this CP and their proxies legitimately share
     * its views — the group-delivery leg always exposed the same noise,
     * the search leg used to drop it in the delivery lottery. Topology
     * assertions filter the rig UDN out of the views; absence assertions
     * target the rig UDN (a real LAN device may legitimately remain).
     */
    private static <T extends DeviceProxy> List<T> rigDevices(String udn,
            java.util.function.Supplier<List<T>> view) {
        return view.get().stream().filter(d -> d.getUdn().equals(udn)).toList();
    }

    /**
     * Awaits a discovery/removal latch on the 90 s scale and, on
     * starvation, fails with the CP message-log state as the diagnostic:
     * ZERO received "NOTIFY alive" entries mean the group-delivery leg
     * never reached the CP (the environment's multicast is dead — e.g. a
     * CI runner's veth blackout), while at least one means NOTIFYs
     * arrived and the pipeline failed to register the device. The
     * M-SEARCH arm count is the state of the CP's own periodic re-scan.
     * The message log is enabled in {@link #startRig} for this purpose.
     */
    /**
     * Awaits the discovery latch on the 90 s scale and, on starvation,
     * fails with the RIG-SPECIFIC CP message-log state as the diagnostic
     * (CI 135085157416: the earlier whole-log counts were all real-LAN
     * devices' and proved nothing about the rig). Per rig UDN: ZERO
     * "NOTIFY alive" entries mean the group-delivery leg never delivered
     * the rig to the CP (environment multicast dead or the rig's egress
     * starved — the 5 s re-announce fired throughout the window; the rig
     * device core has no registered identities, so it has no M-SEARCH
     * response leg); otherwise a recorded {@code FailedDevice} for the
     * rig UDN means the description fetch itself failed (a transient
     * stall outlasting the 5 s fetch timeout — the negative cache then
     * suppresses retries until its 30 s backoff elapses); with no failed
     * record. The diagnostic is the rig-scoped CHECKPOINT TRAIL
     * (CI 136766760707: the pre-fix "GET description" entry carried no
     * UDN, so its count was LAN-wide and could not be attributed to the
     * rig — the starve could not say which stage parked). The
     * explicit {@code refetchDevice} drive seam is available to a
     * follow-up deterministic-drive redesign of this suite if it flakes.
     *
     * @param announcedUdn the UDN part of the announced USN (in the
     *                     rig's USNs and the negative-cache key — for
     *                     the UDN-mismatch rig that is the SSDP UDN, not
     *                     the description UDN the latch awaits)
     */
    private void expectLatch(CountDownLatch latch, String what, String announcedUdn)
            throws InterruptedException {
        if (latch.await(90, TimeUnit.SECONDS)) {
            return;
        }
        var entries = cp.getMessageLog().getEntries();
        long rigNotifies = entries.stream()
                .filter(e -> e.summary().startsWith("NOTIFY alive") && e.summary().contains(announcedUdn))
                .count();
        long claims = entries.stream()
                .filter(e -> (e.summary().startsWith("Fetch claim: ") || e.summary().startsWith("Fetch stale-reclaim: ")
                        || e.summary().startsWith("Fetch claim (explicit, re-stamped): "))
                        && e.summary().endsWith(announcedUdn))
                .count();
        // UDN-scoped (the pre-fix location-only summary made this count
        // LAN-wide — CI 136766760707)
        long fetchAttempts = entries.stream()
                .filter(e -> e.summary().startsWith("GET description: " + announcedUdn))
                .count();
        long descriptions = entries.stream()
                .filter(e -> e.summary().startsWith("Description XML for " + announcedUdn))
                .count();
        long registered = entries.stream()
                .filter(e -> e.summary().startsWith("Device registered: " + announcedUdn))
                .count();
        long allNotifies = entries.stream()
                .filter(e -> e.summary().startsWith("NOTIFY alive")).count();
        long allSearches = entries.stream()
                .filter(e -> e.summary().contains("M-SEARCH")).count();
        var failed = cp.getFailedDevices().stream()
                .filter(f -> f.udn().equals(announcedUdn))
                .findFirst().orElse(null);

        String leg;
        if (rigNotifies == 0) {
            leg = "the group-delivery NOTIFY leg never delivered the RIG to the CP (environment multicast dead or the rig's egress starved — the 5 s re-announce fired throughout the window; the rig core has no M-SEARCH response leg)";
        } else if (fetchAttempts == 0) {
            leg = failed != null
                    ? "the rig's fetch never started — inside the failed-fetch backoff: \"" + failed.errorMessage()
                            + "\" @ " + failed.location() + " (CI 135085157416)"
                    : "the leg delivered the rig but no description fetch was ever attempted — "
                            + claims + " claim(s) logged (a guard blocked the pipeline)";
        } else if (descriptions == 0) {
            leg = "the fetch STARTED (" + fetchAttempts + " attempt(s)) but never completed — parked in the HTTP send or a parked fetch vthread";
        } else if (registered == 0) {
            leg = "the description was RECEIVED but the device never registered — the classify/notify stage parked";
        } else {
            leg = "the trail shows registration yet the latch never fired — cache/listener inconsistency";
        }
        var failedText = failed != null
                ? " | FailedDevice: \"" + failed.errorMessage() + "\" @ " + failed.location()
                : " | no FailedDevice record";
        throw new AssertionError(what + " — the 90 s latch starved; rig UDN " + announcedUdn
                + " — checkpoint trail: " + rigNotifies + " NOTIFY alive(s), " + claims + " claim(s), "
                + fetchAttempts + " fetch attempt(s), " + descriptions + " description(s) received, "
                + registered + " registration(s) — parked at: " + leg + failedText
                + " (LAN-wide: " + allNotifies + " NOTIFY alive(s), " + allSearches + " M-SEARCH arm(s))");
    }

    @Test
    void notifyAliveDiscoversAMediaServer() throws Exception {
        var udn = "uuid:cp-e2e-server-" + id;
        var latch = awaitUdn(udn);
        announce("/server.xml", usn("server"));

        expectLatch(latch, "NOTIFY alive → description fetch → proxy must land", udn);
        var servers = rigDevices(udn, cp::discoverMediaServers);
        assertThat(servers).hasSize(1);
        var proxy = servers.getFirst();
        assertThat(proxy.getFriendlyName()).isEqualTo("Rig Server");
        assertThat(proxy.getDeviceType()).isEqualTo("urn:schemas-upnp-org:device:MediaServer:1");
        assertThat(proxy.getBaseUrl().toString()).isEqualTo(location("") + "/");
        assertThat(cp.getDevices()).contains(proxy);
    }

    @Test
    void twoServiceUsnsForOneUdnRegisterOnce() throws Exception {
        var udn = "uuid:cp-e2e-renderer-" + id;
        var latch = awaitUdn(udn);
        // A renderer announces every service USN — same UDN, extra datagrams.
        announce("/renderer.xml", usn("renderer"));
        var serviceUsn = udn + "::urn:schemas-upnp-org:service:AVTransport:1";
        // The service USN rides the same 5 s recovery — a lone datagram
        // for it would leave the AVTransport classification unrecoverable.
        announce("/renderer.xml", serviceUsn);

        expectLatch(latch, "both service USNs must register the UDN once", udn);
        var renderers = rigDevices(udn, cp::discoverMediaRenderers);
        assertThat(renderers)
                .as("duplicate USNs for one UDN must register the proxy once")
                .hasSize(1);
        assertThat(renderers.getFirst().getFriendlyName()).isEqualTo("Rig Renderer");
        // Multi-service device: a renderer that also offers ContentDirectory
        // is additionally registered as a media server.
        assertThat(rigDevices(udn, cp::discoverMediaServers)).hasSize(1);
    }

    @Test
    void mediaServerWithAvTransportGetsASecondaryRenderer() throws Exception {
        var udn = "uuid:cp-e2e-savt-" + id;
        var latch = awaitUdn(udn);
        announce("/server-avt.xml", usn("savt"));

        expectLatch(latch, "the server + its secondary renderer must register", udn);
        assertThat(rigDevices(udn, cp::discoverMediaServers)).hasSize(1);
        var renderers = rigDevices(udn, cp::discoverMediaRenderers);
        assertThat(renderers).hasSize(1);
        assertThat(renderers.getFirst().getFriendlyName()).isEqualTo("Rig Server AVT (Renderer)");
    }

    @Test
    void genericDeviceWithContentDirectoryRegisteredAsServer() throws Exception {
        var udn = "uuid:cp-e2e-gcd-" + id;
        var latch = awaitUdn(udn);
        announce("/generic-cd.xml", usn("gcd"));

        expectLatch(latch, "the generic device must register as a server", udn);
        assertThat(rigDevices(udn, cp::discoverMediaServers)).hasSize(1);
        assertThat(rigDevices(udn, cp::discoverMediaRenderers)).isEmpty();
        assertThat(rigDevices(udn, cp::getDevices)).hasSize(1);
    }

    @Test
    void genericDeviceWithAvTransportRegisteredAsRenderer() throws Exception {
        var udn = "uuid:cp-e2e-gavt-" + id;
        var latch = awaitUdn(udn);
        announce("/generic-avt.xml", usn("gavt"));

        expectLatch(latch, "the generic device must register as a renderer", udn);
        assertThat(rigDevices(udn, cp::discoverMediaRenderers)).hasSize(1);
        assertThat(rigDevices(udn, cp::discoverMediaServers)).isEmpty();
        assertThat(rigDevices(udn, cp::getDevices)).hasSize(1);
    }

    @Test
    void embeddedDevicesRegisterUnderTheirOwnUdns() throws Exception {
        // Note: a child WITHOUT a UDN cannot be exercised through this
        // path — DeviceDescription.parseXml rejects UDN-less devices
        // ("Missing required field: UDN"), so the UDN-less arm of
        // registerEmbeddedDevices is unreachable via a fetched description.
        var parentUdn = "uuid:cp-e2e-parent-" + id;
        var childUdn = "uuid:cp-e2e-child-1-" + id;
        var latch = new CountDownLatch(2); // parent + child-1
        cp.addDeviceListener(new DeviceListener() {
            @Override
            public void onDeviceAdded(DeviceProxy d) {
                if (d.getUdn().equals(parentUdn) || d.getUdn().equals(childUdn)) {
                    latch.countDown();
                }
            }

            @Override
            public void onDeviceRemoved(DeviceProxy d) {
            }
        });
        announce("/embedded.xml", usn("parent"));

        expectLatch(latch, "parent + child-1 must both register", parentUdn);
        var udns = cp.getDevices().stream().map(DeviceProxy::getUdn).toList();
        assertThat(udns).contains(parentUdn, childUdn);
        // The child whose UDN equals the parent's is skipped (already
        // cached) — it must not overwrite the parent's cache entry.
        var parent = cp.getDevices().stream()
                .filter(d -> d.getUdn().equals(parentUdn)).findFirst().orElseThrow();
        assertThat(parent.getFriendlyName()).isEqualTo("Rig Parent");
    }

    @Test
    void udnMismatchRegistersAnAliasKeyAndRemovesBoth() throws Exception {
        var ssdpUdn = "uuid:cp-e2e-ssdp-" + id;
        var descUdn = "uuid:cp-e2e-desc-" + id;
        var latch = awaitUdn(descUdn);
        var announceTask = announce("/alias.xml", usn("ssdp"));

        // The rig's announced USN carries the SSDP UDN — the diagnostic
        // filters on it (the description UDN is what the latch awaits).
        expectLatch(latch, "the aliased device must register under the description UDN", ssdpUdn);
        // The proxy is cached under BOTH UDNs but deduplicated in getDevices.
        var rig = rigDevices(descUdn, cp::getDevices);
        assertThat(rig).hasSize(1);
        assertThat(rig.getFirst().getUdn()).isEqualTo(descUdn);

        // Stop the recovery before the removal phase — a late re-announce
        // would re-register the device under the assertions below.
        announceTask.cancel(false);

        var removed = new CountDownLatch(1);
        cp.addDeviceListener(new DeviceListener() {
            @Override
            public void onDeviceAdded(DeviceProxy d) {
            }

            @Override
            public void onDeviceRemoved(DeviceProxy d) {
                removed.countDown();
            }
        });
        cp.removeDevice(ssdpUdn); // remove via the alias key
        assertThat(removed.await(10, TimeUnit.SECONDS)).isTrue();
        // UDN absence, not a global empty view: real LAN devices that
        // answered this CP's M-SEARCH may legitimately remain
        // (see {@link #rigDevices}).
        assertThat(cp.getDevices())
                .as("the alias key removal drops every entry of the rig device")
                .noneMatch(d -> d.getUdn().equals(descUdn) || d.getUdn().equals(ssdpUdn));
    }

    @Test
    void fetchFailureIsRecordedAndRefreshClearsIt() throws Exception {
        int deadPort;
        try (var probe = new ServerSocket(0)) {
            deadPort = probe.getLocalPort();
        }
        var usn = usn("fail");
        var loc = "http://127.0.0.1:" + deadPort + "/nope.xml";
        for (int i = 0; i < 3; i++) {
            device.advertise(loc, nt, usn, SERVER_ID, MAX_AGE);
        }
        // The window's group-delivery recovery: re-announce the dead-port
        // USN so a dropped immediate datagram cannot starve the record.
        var reannounceTask = reannounce(loc, usn);

        // The fetch runs on a virtual thread — poll the failure record.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (cp.getFailedDevices().isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertThat(cp.getFailedDevices())
                .describedAs("an unreachable description must be recorded, not lost")
                .hasSize(1);
        var failed = cp.getFailedDevices().getFirst();
        assertThat(failed.udn()).isEqualTo("uuid:cp-e2e-fail-" + id);
        assertThat(failed.location()).isEqualTo(loc);
        assertThat(failed.errorMessage()).isNotNull();
        assertThat(failed.responseText()).isNull(); // the HTTP leg itself failed

        // Stop the recovery before the refresh phase: a re-announce
        // already in flight would re-record the failure AFTER the clear
        // (the record lands a few ms behind the datagram — the fetch
        // must fail first), so re-clear until the record stays gone.
        reannounceTask.cancel(false);
        cp.refresh(); // clears failed + pending so a retry is possible
        long drain = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!cp.getFailedDevices().isEmpty() && System.nanoTime() < drain) {
            cp.refresh();
            Thread.sleep(50);
        }
        assertThat(cp.getFailedDevices()).isEmpty();
        assertThat(cp.isRunning()).isTrue();
    }

    @Test
    void notifyByebyeRemovesTheDevice() throws Exception {
        // The USN carries the SSDP UDN ("bye"); the description XML carries
        // the SERVER UDN. The proxy is registered under the description UDN
        // with the SSDP UDN as an alias — and the byebye's DeviceLost
        // resolves the SSDP UDN, exercising the alias-key removal.
        var ssdpUdn = "uuid:cp-e2e-bye-" + id;
        var udn = "uuid:cp-e2e-server-" + id; // the UDN the proxy carries
        var addedLatch = awaitUdn(udn);
        var announceTask = announce("/server.xml", usn("bye"));
        // The rig's announced USN carries the SSDP UDN — the diagnostic
        // filters on it (the description UDN is what the latch awaits).
        expectLatch(addedLatch, "the device must be discovered (byebye)", ssdpUdn);
        assertThat(rigDevices(udn, cp::getDevices)).hasSize(1);
        // Stop the recovery before the byebye — a late re-announce would
        // re-register the device under the removal assertions below.
        announceTask.cancel(false);

        var removed = new CountDownLatch(1);
        cp.addDeviceListener(new DeviceListener() {
            @Override
            public void onDeviceAdded(DeviceProxy d) {
            }

            @Override
            public void onDeviceRemoved(DeviceProxy d) {
                if (d.getUdn().equals(udn)) removed.countDown();
            }
        });
        device.sendByebye(nt, usn("bye")); // USN → ssdpUdn → alias removal
        assertThat(removed.await(90, TimeUnit.SECONDS))
                .describedAs("NOTIFY byebye must remove the device and notify")
                .isTrue();
        // UDN absence, not a global empty view (see {@link #rigDevices}).
        assertThat(cp.getDevices())
                .as("the byebye must remove the rig device")
                .noneMatch(d -> d.getUdn().equals(udn) || d.getUdn().equals(ssdpUdn));
    }

    @Test
    void receivedMsearchIsLogged() throws Exception {
        // The CP's own M-SEARCH (refresh) loops back through the joined
        // group; the SearchReceived arm must log it.
        cp.refresh();
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        AtomicReference<String> entry = new AtomicReference<>();
        while (entry.get() == null && System.nanoTime() < deadline) {
            entry.set(cp.getMessageLog().getEntries().stream()
                    .filter(e -> e.protocol().equals("SSDP") && e.summary().contains("M-SEARCH (ST="))
                    .map(e -> e.summary()).findFirst().orElse(null));
            if (entry.get() == null) Thread.sleep(100);
        }
        assertThat(entry.get())
                .describedAs("the SearchReceived arm logs the incoming M-SEARCH")
                .isNotNull();
    }

    @Test
    void periodicRescanReissuesMsearch() throws Exception {
        // The one-shot M-SEARCH at start can be lost, and a device that
        // announces after the CP started is missed by it — the periodic
        // re-scan (10 s) must re-issue. Counted on the device side: the
        // M-SEARCHes join-delivered to the group fire SearchReceived
        // there (the reliable leg). Two within 30 s = initial + rescan.
        var seen = new CountDownLatch(2);
        device.addListener(event -> {
            if (event instanceof SsdpEvent.SearchReceived) {
                seen.countDown();
            }
        });
        assertThat(seen.await(90, TimeUnit.SECONDS))
                .describedAs("initial M-SEARCH + a periodic rescan must both arrive")
                .isTrue();
    }

    @Test
    void stopAndCloseAreIdempotent() {
        cp.stop();
        assertThat(cp.isRunning()).isFalse();
        assertThatCode(cp::stop).doesNotThrowAnyException();
        assertThatCode(cp::close).doesNotThrowAnyException();
    }

    /** Per-run descriptions: the UDNs embed the instance UUID. */
    private String descriptionFor(String path) {
        var udn = "uuid:cp-e2e-" + switch (path) {
            case "/server.xml" -> "server";
            case "/renderer.xml" -> "renderer";
            case "/server-avt.xml" -> "savt";
            case "/generic-cd.xml" -> "gcd";
            case "/generic-avt.xml" -> "gavt";
            case "/embedded.xml" -> "parent";
            case "/alias.xml" -> "desc";
            default -> "unknown";
        } + "-" + id;

        var serviceList = switch (path) {
            case "/renderer.xml" ->
                    services("AVTransport:1", "urn:upnp-org:serviceId:AVTransport", "avt/control")
                    + services("ContentDirectory:1", "urn:upnp-org:serviceId:ContentDirectory", "cd/control");
            case "/server-avt.xml", "/generic-avt.xml" ->
                    services("AVTransport:1", "urn:upnp-org:serviceId:AVTransport", "avt/control");
            default ->
                    services("ContentDirectory:1", "urn:upnp-org:serviceId:ContentDirectory", "cd/control");
        };

        var deviceType = switch (path) {
            case "/renderer.xml" -> "urn:schemas-upnp-org:device:MediaRenderer:1";
            case "/server-avt.xml" -> "urn:schemas-upnp-org:device:MediaServer:1";
            case "/generic-cd.xml", "/generic-avt.xml" -> "urn:device:rig:1";
            default -> "urn:schemas-upnp-org:device:MediaServer:1";
        };

        var friendlyName = switch (path) {
            case "/server.xml" -> "Rig Server";
            case "/renderer.xml" -> "Rig Renderer";
            case "/server-avt.xml" -> "Rig Server AVT";
            case "/generic-cd.xml" -> "Rig Generic";
            case "/generic-avt.xml" -> "Rig Generic AVT";
            case "/embedded.xml" -> "Rig Parent";
            case "/alias.xml" -> "Rig Alias";
            default -> "Rig Unknown";
        };

        var deviceList = "/embedded.xml".equals(path)
                ? """
                  <deviceList>
                  <device>
                  <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>
                  <friendlyName>Child One</friendlyName>
                  <UDN>uuid:cp-e2e-child-1-%s</UDN>
                  </device>
                  <device>
                  <deviceType>urn:device:rig:1</deviceType>
                  <friendlyName>Child Dup</friendlyName>
                  <UDN>%s</UDN>
                  </device>
                  </deviceList>
                  """.formatted(id, udn)
                : "";

        return """
                <?xml version="1.0"?>
                <root xmlns="urn:schemas-upnp-org:device-1-0">
                <specVersion><major>1</major><minor>0</minor></specVersion>
                <device>
                <deviceType>%s</deviceType>
                <friendlyName>%s</friendlyName>
                <manufacturer>Rig</manufacturer>
                <modelName>Rig</modelName>
                <UDN>%s</UDN>
                <serviceList>
                %s
                </serviceList>
                %s
                </device>
                </root>
                """.formatted(deviceType, friendlyName, udn, serviceList, deviceList);
    }

    private static String services(String type, String serviceId, String controlUrl) {
        return """
                <service>
                <serviceType>urn:schemas-upnp-org:service:%s</serviceType>
                <serviceId>%s</serviceId>
                <SCPDURL>/s.xml</SCPDURL>
                <controlURL>%s</controlURL>
                <eventSubURL>/s/event</eventSubURL>
                </service>
                """.formatted(type, serviceId, controlUrl);
    }

    /** A multicast-capable, up, non-loopback interface with an IPv4 address. */
    private static NetworkInterface multicastIface() throws SocketException {
        var ifaces = NetworkInterface.getNetworkInterfaces();
        while (ifaces.hasMoreElements()) {
            var ni = ifaces.nextElement();
            if (!ni.isUp() || ni.isLoopback() || !ni.supportsMulticast()) {
                continue;
            }
            var addresses = ni.getInetAddresses();
            while (addresses.hasMoreElements()) {
                if (addresses.nextElement() instanceof Inet4Address i4
                        && !i4.isLoopbackAddress()) {
                    return ni;
                }
            }
        }
        return null;
    }
}
