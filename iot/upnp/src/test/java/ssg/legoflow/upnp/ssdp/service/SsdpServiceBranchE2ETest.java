package ssg.legoflow.upnp.ssdp.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import ssg.legoflow.blocks.exceptions.StateTransitionException;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import ssg.legoflow.upnp.ssdp.SsdpConstants;
import ssg.legoflow.upnp.ssdp.SsdpEvent;
import ssg.legoflow.upnp.ssdp.SsdpMulticastEnv;
import ssg.legoflow.upnp.ssdp.SsdpService;
import java.net.Inet4Address;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * L3 E2E for the SSDP service branch (enforce_dpdf Phase 15): two
 * manager-driven {@link SsdpServiceService} endpoints on the SAME host
 * (SO_REUSEPORT — the SSDP two-services-per-host contract) exchanging
 * REAL multicast datagrams on 239.255.255.250:1900 through the
 * channel-manager selector — NOTIFY alive/byebye discovery, the UDA
 * §1.5.2 M-SEARCH 200 OK response, and the strict disconnect contract.
 *
 * <p>The identities are unique per test run (random NT/USN) so real UPnP
 * stacks on the network cannot answer for us — a device MUST NOT respond
 * to a non-matching ST (UDA). (On an active LAN the probe traffic also
 * picks up the router's own TP-LINK alive broadcasts — the parser is
 * exercised against real wire traffic for free.)
 *
 * <p>The M-SEARCH test asserts BOTH legs — request delivery (group
 * delivery reaches every joined :1900 socket, deterministic) and the
 * full same-host 200 OK response round trip. The round trip is
 * deterministic because {@code SsdpService.search()} sends the request
 * with an EPHEMERAL source port and receives the answers on that same
 * transient collector channel: the unsolicited unicast lands on
 * (hostIp, &lt;ephemeral&gt;) — the single socket bound to that port —
 * instead of (hostIp, 1900), where the kernel (SO_REUSEPORT
 * receive-side hashing on Linux; probed on macOS with a two-socket
 * REUSEPORT/REUSEADDR harness) delivers a local unicast to ONE of the
 * co-located :1900 sockets, and on a machine where the hash picks the
 * wrong socket the same-host search leg is dead for the whole run (CI
 * 134593700627 / 134701147783 — discovery starved the full latch budget
 * while the periodic re-scan fired). The 200 OK construction/matching
 * logic stays covered at L1 by {@code SsdpServiceTest.ManagedCore}
 * (recording sink).
 *
 * <p>Window recovery is driven, not left to luck: the discovery latches
 * run alongside a 5 s periodic re-announce ({@link #periodicAnnounce()}),
 * so they are fed by the RELIABLE group-delivery NOTIFY leg — the
 * three start-time datagrams plus a dropped early refresh would
 * otherwise leave the window without any group-delivered recovery until
 * the 900 s half-max-age refresh (this rig's receiver issues no
 * periodic M-SEARCH whose 200 OK could recover it). CI run
 * 134593700627 starved the 90 s latch this way in the sibling suite,
 * and the 30 s scale starved under the local 18-fork `mvn -T 1C`
 * regime. The 90 s latches / 120 s class backstop (D-38/D-39) then
 * bound a genuinely broken multicast environment.
 *
 * <p>Lifecycle mirrors the other service-branch E2E suites: one
 * manager-driven rig per test, endpoints torn down BEFORE the rig. Skipped
 * (not failed) where the environment cannot run it: no multicast-capable
 * IPv4 interface (e.g. Windows), or port 1900 held by the host's own
 * UPnP/Control-Center stack (the graceful pattern of
 * {@code SsdpServiceGroupTest}).
 */
@Timeout(120)
class SsdpServiceBranchE2ETest {

    private static final String SERVER_ID = "LegoFlow/0.2";
    private static final String LOCATION = "http://127.0.0.1:1900/e2e/desc.xml";

    /** Unique per test instance — no real device matches this NT/USN. */
    private final UUID id = UUID.randomUUID();
    private final String nt = "upnp:legoflow-e2e-" + id;
    private final String usn = "uuid:" + id + "::" + nt;

    private NetworkInterface iface;
    private DefaultServiceContext ctx;
    private SelectableChannelManager manager;
    private SsdpServiceService device;
    private SsdpServiceService receiver;
    private ScheduledExecutorService announcer;

    @BeforeEach
    void startRig() throws SocketException {
        var iface = multicastIface();
        Assumptions.assumeTrue(iface != null,
                "no multicast-capable IPv4 interface (e.g. Windows) — SSDP E2E skipped");
        Assumptions.assumeTrue(SsdpMulticastEnv.reusePortSupported(),
                "SO_REUSEPORT unsupported (e.g. Windows JDK) — SSDP E2E skipped");
        SsdpMulticastEnv.assumeMulticastEgress(iface);
        this.iface = iface;

        ctx = new DefaultServiceContext(ServiceUser.anonymous());
        manager = new SelectableChannelManager(ctx, 8192, 50);
        ctx.setAttribute("channelManager", manager);
        manager.startEventLoop();

        // Device side: the identity is registered BEFORE connect — the
        // unstarted managed core is available from build time.
        device = SsdpServiceService.builder(iface).name("e2e-ssdp-device").build();
        device.core().registerDevice(
                new SsdpService.DeviceIdentity(LOCATION, nt, usn, SERVER_ID, 1800));
        // Discovery side: the second service on this host (port 1900 shared).
        receiver = SsdpServiceService.builder(iface).name("e2e-ssdp-receiver").build();

        try {
            device.connect(ctx);
            receiver.connect(ctx);
        } catch (Exception e) {
            // Port 1900 may be held by the host's own UPnP stack, or the
            // group join may be refused in a restricted network namespace.
            Assumptions.assumeTrue(false, "SSDP E2E unavailable — " + e);
        }

        // Window recovery executor (see the class javadoc); the periodic
        // tasks are per-test — discovery latches start them explicitly.
        announcer = Executors.newSingleThreadScheduledExecutor(r -> {
            var t = new Thread(r, "e2e-ssdp-announcer");
            t.setDaemon(true);
            return t;
        });
    }

    /**
     * The window's group-delivery recovery: re-announces this test's
     * identity every 5 s while the device endpoint is connected. Cancel
     * the returned handle before any byebye/removal assertion so a late
     * re-announce cannot re-cache the device under the assertion.
     */
    private ScheduledFuture<?> periodicAnnounce() {
        return announcer.scheduleAtFixedRate(() -> {
            if (!device.isConnected()) {
                return;
            }
            try {
                device.core().advertise(LOCATION, nt, usn, SERVER_ID, 1800);
            } catch (Exception ignored) {
                // rig teardown — the latch outcome is already decided
            }
        }, 5, 5, TimeUnit.SECONDS);
    }

    @AfterEach
    void stopRig() {
        if (announcer != null) {
            announcer.shutdownNow();
            announcer = null;
        }
        // Endpoints before the rig: their disconnects unregister channels
        // on the still-running manager.
        if (device != null) {
            try { device.disconnect(ctx); } catch (Exception ignored) {}
        }
        if (receiver != null) {
            try { receiver.disconnect(ctx); } catch (Exception ignored) {}
        }
        if (manager != null) {
            manager.stopEventLoop();
            manager.close();
        }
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

    @Test
    void testBothServicesShareFixedPort() {
        // SSDP has no port-0 option: two services per host share 1900
        // through SO_REUSEADDR + SO_REUSEPORT.
        assertThat(device.localPort()).isEqualTo(SsdpConstants.MULTICAST_PORT);
        assertThat(receiver.localPort()).isEqualTo(SsdpConstants.MULTICAST_PORT);
    }

    @Test
    void testNotifyAliveReachesServiceBranchReceiver() throws Exception {
        var discovered = new CountDownLatch(1);
        var locationSeen = new AtomicReference<String>();
        receiver.core().addListener(e -> {
            if (e instanceof SsdpEvent.DeviceDiscovered d && d.usn().equals(usn)) {
                locationSeen.set(d.location());
                discovered.countDown();
            }
        });

        // UDA refresh semantics: three immediate advertises are three
        // distinct datagrams (no TCP-style coalescing) — per-datagram loss
        // is normal, the latch waits for the first that arrives. The 5 s
        // periodic keeps the window fed if the immediate ones drop.
        for (int i = 0; i < 3; i++) {
            device.core().advertise(LOCATION, nt, usn, SERVER_ID, 1800);
        }
        periodicAnnounce();

        assertThat(discovered.await(90, TimeUnit.SECONDS))
                .describedAs("NOTIFY ssdp:alive must reach the receiver through the manager")
                .isTrue();
        assertThat(locationSeen.get()).isEqualTo(LOCATION);
        assertThat(receiver.core().getDeviceCache()).containsKey(usn);
    }

    @Test
    void testMsearchRoundTripSameHost() throws Exception {
        // The M-SEARCH request leg: group delivery reaches the device's
        // manager-driven channel (deterministic). The device's registered
        // identity makes it answer with a 200 OK.
        var received = new CountDownLatch(1);
        var stSeen = new AtomicReference<String>();
        device.core().addListener(e -> {
            if (e instanceof SsdpEvent.SearchReceived sr
                    && nt.equals(sr.message().searchTarget().orElse(null))) {
                stSeen.set(sr.message().searchTarget().orElse(null));
                received.countDown();
            }
        });

        // The response leg: the 200 OK unicast lands on the receiver's
        // ephemeral response collector — deterministically, on this
        // co-located :1900 topology (see the class javadoc).
        var responses = receiver.core().search(nt, 2).get(15, TimeUnit.SECONDS);

        assertThat(received.await(90, TimeUnit.SECONDS))
                .describedAs("the M-SEARCH must reach the device through the manager datapath")
                .isTrue();
        assertThat(stSeen.get()).isEqualTo(nt);
        assertThat(responses)
                .describedAs("the 200 OK answer must round-trip same-host")
                .hasSize(1);
        assertThat(responses.getFirst().location().orElse(""))
                .describedAs("the answer must carry the registered identity's LOCATION")
                .isEqualTo(LOCATION);
        assertThat(responses.getFirst().usn().orElse("")).isEqualTo(usn);
    }

    @Test
    void testUnmatchedMsearchGetsNoResponse() throws Exception {
        var otherNt = "upnp:legoflow-e2e-none-" + UUID.randomUUID();
        var responses = receiver.core().search(otherNt, 2).get(15, TimeUnit.SECONDS);
        assertThat(responses)
                .as("a device must not answer a non-matching ST")
                .isEmpty();
    }

    @Test
    void testByebyeRemovesFromReceiverCache() throws Exception {
        var discovered = new CountDownLatch(1);
        receiver.core().addListener(e -> {
            if (e instanceof SsdpEvent.DeviceDiscovered d && d.usn().equals(usn)) {
                discovered.countDown();
            }
        });
        for (int i = 0; i < 3; i++) {
            device.core().advertise(LOCATION, nt, usn, SERVER_ID, 1800);
        }
        var announce = periodicAnnounce();
        assertThat(discovered.await(90, TimeUnit.SECONDS)).isTrue();

        var lost = new CountDownLatch(1);
        receiver.core().addListener(e -> {
            if (e instanceof SsdpEvent.DeviceLost l && l.usn().equals(usn)) {
                lost.countDown();
            }
        });
        // Stop the recovery before the byebye, then let an in-flight
        // re-announce (a datagram behind the cancel) land, so a late
        // alive cannot re-cache the device under the assertion below.
        announce.cancel(false);
        Thread.sleep(100);
        device.core().sendByebye(nt, usn);

        assertThat(lost.await(90, TimeUnit.SECONDS))
                .describedAs("NOTIFY ssdp:byebye must remove the cached device")
                .isTrue();
        assertThat(receiver.core().getDeviceCache()).doesNotContainKey(usn);
    }

    @Test
    void testDisconnectClearsStateAndIsStrict() {
        device.disconnect(ctx);
        assertThat(device.isConnected()).isFalse();
        assertThat(device.localPort()).isEqualTo(-1);
        // The branch-neutral teardown cleared the core's identity set.
        assertThat(device.core().registeredDevices()).isEmpty();

        // The state machine is strict: a second disconnect is an invalid
        // STOPPED → STOPPED transition — the same contract the CoAP/SMTP/
        // IMAP service branches share; the rig's teardown swallows it.
        assertThatThrownBy(() -> device.disconnect(ctx))
                .isInstanceOf(StateTransitionException.class)
                .hasMessageContaining("STOPPED");
    }
}
