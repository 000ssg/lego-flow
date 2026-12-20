package ssg.legoflow.upnp.mediaserver;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Assumptions;
import ssg.legoflow.upnp.controlpoint.ControlPoint;
import ssg.legoflow.upnp.controlpoint.DeviceListener;
import ssg.legoflow.upnp.controlpoint.DeviceProxy;
import ssg.legoflow.upnp.controlpoint.MediaServerProxy;
import ssg.legoflow.upnp.dlna.DlnaProtocolInfo;
import ssg.legoflow.upnp.gena.GenaSubscriber;
import ssg.legoflow.upnp.ssdp.SsdpMulticastEnv;
import ssg.legoflow.upnp.ssdp.SsdpService;
import java.net.Inet4Address;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;

/**
 * L3 wire test: a {@link MediaServerDevice} on this host (its own HTTP
 * host + real SSDP NOTIFY advertising over multicast) discovered by a real
 * {@link ControlPoint}, then driven end to end — Browse over the proxy's
 * SOAP client, the content bytes fetched from the DIDL {@code <res>} URL
 * over the device's HTTP host, and a GENA subscribe → publish → NOTIFY
 * round trip through the device's event endpoint.
 *
 * <p>Skipped where the environment cannot run real multicast (no
 * multicast-capable IPv4 interface, or a :1900 bind refusal) — the same
 * gate as {@code ControlPointSsdpE2ETest}. The device UDN is unique per
 * run so a LAN's real UPnP stack cannot answer for it.
 *
 * <p><b>The discovery wait is split at the wire</b> (CI 136766760707):
 * the L3's unique claim is that REAL MULTICAST delivers the rig's UDN to
 * the control point — a 90 s wire latch on the CP's message log
 * ({@link #awaitWireSeen}). The fetch → classify → register half runs on
 * background fetch vthreads, and a parked vthread (the documented 5–15 s
 * dispatch regime, a 3 min whole-machine stall worst case) parks the
 * WHOLE chain: run 136766760707 starved the single 90 s latch with both
 * transport legs alive (4 NOTIFY + 36 M-SEARCH answers for the rig) and
 * one fetch attempt that never completed — no event cadence outwaits a
 * parked chain, and the pre-fix aggregate counts could not even say
 * whether that one attempt was the rig's (the "GET description" entry
 * carried no UDN). So the registration is now DRIVEN and asserted on
 * the REGISTRY, not on a listener event:
 * {@link #driveRegistration} calls the CP's explicit
 * {@code refetchDevice} (synchronous on the test thread, the 5 s HTTP
 * timeout bounds it) until the rig registers — idempotent against the
 * background fetch, which wins the race and makes the drive a no-op —
 * and its {@code discoverMediaServers} membership read IS the
 * registration assertion. A one-shot event latch cannot be: the device
 * announces in {@code startRig}, BEFORE the first statement of the test
 * method, so the background fetch can complete the whole
 * NOTIFY → fetch → register chain while the test worker is descheduled
 * — a local {@code --parallel} run demonstrated exactly this (the fetch
 * registered in the gap and a listener added afterwards never fired,
 * the event is in the past) — and the registry read sees a registration
 * regardless of when it landed. The {@code awaitUdn} listener latch
 * stays for the byebye phase only, where the event is forward in time
 * (the listener is in place before {@code device.stop()} sends the
 * byebye). A starved wire latch says the environment multicast is dead
 * (the driven recovery below never runs); a starved drive says the
 * device host is unreachable or the fetch/classify/notify stage parked
 * — the diagnostic is the rig-scoped CHECKPOINT TRAIL (wire events,
 * claims, stale reclaims, fetch attempts, descriptions received,
 * registrations, the FailedDevice record).
 *
 * <p>Window recovery of the WIRE leg is driven, not left to luck: the
 * test re-advertises the device every 5 s ({@code
 * MediaServerDevice.reAdvertise()} — a normal UPnP action, a real device
 * re-announces periodically), so the wire latch is fed by the RELIABLE
 * group-delivery NOTIFY leg. The other in-window leg is the control
 * point's M-SEARCH re-scan — and its 200 OK answer lands
 * DETERMINISTICALLY: {@code SsdpService.search()} sends with an
 * EPHEMERAL source port and receives the answers on the transient socket
 * bound to that port (previously the same-host unicast to (hostIp, 1900)
 * was delivered by the kernel to ONE of the co-located :1900 sockets,
 * and on a machine whose SO_REUSEPORT hash picked the wrong socket the
 * search leg was dead for the whole run — CI 134593700627 /
 * 134701147783). The timeouts ride the D-38/D-39 scale per LADDER: each
 * 90 s stage outlasts a single documented stall regime, and each method's
 * backstop outlasts the SUM of its stages (wire 90 + drive 90, plus 90
 * where a delivery latch follows — the per-method {@code @Timeout}).
 */
@Timeout(200)
class MediaServerDeviceSsdpE2ETest {

    private final String id = UUID.randomUUID().toString().substring(0, 8);
    private static final byte[] PAYLOAD =
            "lego-flow upnp device wire E2E content".getBytes(StandardCharsets.UTF_8);

    private NetworkInterface iface;
    private SsdpService ssdp;
    private MediaServerDevice device;
    private ControlPoint controlPoint;
    private ScheduledExecutorService announcer;
    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    @BeforeEach
    void startRig() throws Exception {
        var iface = multicastIface();
        Assumptions.assumeTrue(iface != null,
                "no multicast-capable IPv4 interface (e.g. Windows) — UPnP device E2E skipped");
        Assumptions.assumeTrue(SsdpMulticastEnv.reusePortSupported(),
                "SO_REUSEPORT unsupported (e.g. Windows JDK) — UPnP device E2E skipped");
        SsdpMulticastEnv.assumeMulticastEgress(iface);
        // Probe :1900 + group join before wiring anything: the host's own
        // UPnP stack (ControlCenter & co.) can hold the port, and a
        // restricted namespace can refuse the join.
        try {
            var probe = new SsdpService(iface);
            probe.start();
            probe.close();
        } catch (Exception e) {
            Assumptions.assumeTrue(false, "UPnP device E2E unavailable — " + e);
        }
        this.iface = iface;

        ssdp = new SsdpService(iface);
        ssdp.start();

        // The control point must join the multicast group BEFORE the device
        // announces: the initial NOTIFY is fire-and-forget, so announcing
        // first loses the datagram.
        controlPoint = new ControlPoint(iface);
        controlPoint.getMessageLog().setEnabled(true); // starve diagnostics
        controlPoint.start();

        device = new MediaServerDevice("E2E-Server-" + id);
        device.setHostAddress("127.0.0.1");
        device.setHttpPort(0);
        device.setSsdpService(ssdp);
        var item = new ContentItem("1", "0", "E2E Track", ContentItemType.AUDIO_ITEM);
        item.setProtocolInfo(DlnaProtocolInfo.httpGet("audio/mpeg", "MP3"));
        device.addContent(item, PAYLOAD);
        device.start();

        // Window recovery, driven by the device (see the class javadoc):
        // the reliable group-delivery NOTIFY leg every 5 s, so discovery
        // does not depend on the start-time NOTIFYs surviving or on the
        // same-host M-SEARCH 200-OK unicast landing on this socket.
        announcer = Executors.newSingleThreadScheduledExecutor(r -> {
            var t = new Thread(r, "e2e-upnp-announcer");
            t.setDaemon(true);
            return t;
        });
        announcer.scheduleAtFixedRate(device::reAdvertise, 5, 5, TimeUnit.SECONDS);
    }

    @AfterEach
    void stopRig() {
        if (announcer != null) {
            announcer.shutdownNow();
            announcer = null;
        }
        if (controlPoint != null) {
            try {
                controlPoint.close();
            } catch (Exception ignored) {
            }
        }
        if (device != null) {
            try {
                device.stop();
            } catch (Exception ignored) {
            }
        }
        if (ssdp != null) {
            try {
                ssdp.close();
            } catch (Exception ignored) {
            }
        }
    }

    /**
     * A listener latch for a FORWARD event — one that fires after this
     * returns. Must NOT be used to assert a registration: the device
     * announces in {@code startRig}, before the test method's first
     * statement, so the background fetch can register the device before
     * this listener exists, and a one-shot event that fired in the past
     * never re-fires (assert registration on the registry via
     * {@link #driveRegistration} instead). Here it latches the byebye
     * removal, which is forward in time: the listener is in place
     * before {@code device.stop()} sends the byebye.
     */
    private CountDownLatch awaitUdn(String udn) {
        var latch = new CountDownLatch(1);
        controlPoint.addDeviceListener(new DeviceListener() {
            @Override
            public void onDeviceAdded(DeviceProxy udnMatch) {
                if (udnMatch.getUdn().equals(udn)) {
                    latch.countDown();
                }
            }

            @Override
            public void onDeviceRemoved(DeviceProxy udnMatch) {
                if (udnMatch.getUdn().equals(udn)) {
                    latch.countDown();
                }
            }
        });
        return latch;
    }

    /**
     * The WIRE half of the discovery wait: awaits the CP receiving a rig
     * SSDP event over real multicast (a "NOTIFY alive" or "M-SEARCH
     * response" entry for the rig UDN in the CP's message log) on the 90 s
     * scale. This is the L3's unique claim — everything downstream of the
     * wire is driven deterministically ({@link #driveRegistration}). On
     * starvation the diagnostic is the rig's wire-leg state (the driven
     * 5 s re-announce / 10 s re-scan fired throughout the window, so zero
     * rig events means the environment multicast is dead or the rig's
     * egress starved — run 134701147783); the LAN-wide counts stay as
     * context (CI 135085157416: whole-log counts alone proved nothing
     * about the rig).
     */
    private void awaitWireSeen(String udn) throws InterruptedException {
        var latch = new CountDownLatch(1);
        controlPoint.getMessageLog().addListener(entry -> {
            var s = entry.summary();
            if ((s.startsWith("NOTIFY alive: ") || s.startsWith("M-SEARCH response: "))
                    && s.contains(udn)) {
                latch.countDown();
            }
        });
        if (latch.await(90, TimeUnit.SECONDS)) {
            return;
        }
        var entries = controlPoint.getMessageLog().getEntries();
        long rigNotifies = entries.stream()
                .filter(e -> e.summary().startsWith("NOTIFY alive: ") && e.summary().contains(udn))
                .count();
        long rigSearchResponses = entries.stream()
                .filter(e -> e.summary().startsWith("M-SEARCH response: ") && e.summary().contains(udn))
                .count();
        long allNotifies = entries.stream()
                .filter(e -> e.summary().startsWith("NOTIFY alive: ")).count();
        long allSearches = entries.stream()
                .filter(e -> e.summary().contains("M-SEARCH")).count();
        throw new AssertionError("the 90 s wire latch starved; rig UDN " + udn + ": "
                + rigNotifies + " NOTIFY alive(s), " + rigSearchResponses
                + " M-SEARCH response(s) — neither transport leg delivered the RIG to the CP "
                + "(environment multicast dead or the rig's egress starved — the 5 s re-announce "
                + "/ 10 s re-scan fired throughout the window)"
                + " (LAN-wide: " + allNotifies + " NOTIFY alive(s), " + allSearches + " M-SEARCH arm(s))");
    }

    /**
     * The fetch → classify → register half, driven DETERMINISTICALLY:
     * calls the CP's explicit {@code refetchDevice} (synchronous on this
     * thread — a background fetch vthread parked under load must not be
     * the registration's fate, CI 136766760707) until the rig registers.
     * Idempotent: if the CP's own background fetch registered the device
     * first (the race), {@code refetchDevice} is a no-op (already cached)
     * and the loop exits on the next check. The returned registry
     * membership is the registration assertion itself — a listener
     * latch cannot be: a registration that lands before the listener is
     * added never notifies it (the {@code startRig} gap, class
     * javadoc). Each drive is bounded by
     * the 5 s HTTP_TIMEOUT; the loop rides the 90 s scale (it must outlast
     * a single documented stall regime of the test thread + device host).
     * On starvation the diagnostic is the rig-scoped CHECKPOINT TRAIL —
     * wire events, claims, stale reclaims, fetch attempts, descriptions
     * received, registrations, the FailedDevice record — which localizes
     * the parked stage (the pre-fix aggregate counts could not: the
     * "GET description" entry carried no UDN, so its count was
     * LAN-wide).
     */
    private MediaServerProxy driveRegistration(String udn) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
        for (;;) {
            var found = controlPoint.discoverMediaServers().stream()
                    .filter(s -> s.getUdn().equals(udn))
                    .findFirst();
            if (found.isPresent()) {
                return found.get();
            }
            if (System.nanoTime() > deadline) {
                throw driveStarve(udn);
            }
            controlPoint.refetchDevice(udn, device.getDescriptionUrl());
            Thread.sleep(5_000); // re-drive cadence — the re-announce cadence
        }
    }

    /**
     * The drive-starve diagnostic: the rig-scoped checkpoint trail, in
     * pipeline order, with the parked stage named.
     */
    private AssertionError driveStarve(String udn) {
        var entries = controlPoint.getMessageLog().getEntries();
        long wireEvents = entries.stream()
                .filter(e -> (e.summary().startsWith("NOTIFY alive: ") || e.summary().startsWith("M-SEARCH response: "))
                        && e.summary().contains(udn))
                .count();
        long claims = entries.stream()
                .filter(e -> (e.summary().startsWith("Fetch claim: ") || e.summary().startsWith("Fetch stale-reclaim: ")
                        || e.summary().startsWith("Fetch claim (explicit, re-stamped): "))
                        && e.summary().endsWith(udn))
                .count();
        long fetchAttempts = entries.stream()
                .filter(e -> e.summary().startsWith("GET description: " + udn))
                .count();
        long descriptions = entries.stream()
                .filter(e -> e.summary().startsWith("Description XML for " + udn))
                .count();
        long registered = entries.stream()
                .filter(e -> e.summary().startsWith("Device registered: " + udn))
                .count();
        var failed = controlPoint.getFailedDevices().stream()
                .filter(f -> f.udn().equals(udn))
                .findFirst().orElse(null);

        String stage;
        if (wireEvents == 0) {
            stage = "no rig wire event reached the CP (the wire latch should have caught this first)";
        } else if (fetchAttempts == 0) {
            stage = failed != null
                    ? "the rig's fetch never started — inside the failed-fetch backoff: \"" + failed.errorMessage()
                            + "\" @ " + failed.location() + " (CI 135085157416; the explicit drive lifts it, so this says the DRIVE itself never ran)"
                    : "the wire delivered the rig but no fetch attempt — " + claims + " claim(s) logged (a guard blocked the pipeline)";
        } else if (descriptions == 0) {
            stage = "the fetch STARTED (" + fetchAttempts + " attempt(s)) but never completed — parked in the HTTP send or a parked fetch vthread";
        } else if (registered == 0) {
            stage = "the description was RECEIVED but the device never registered — the classify/notify stage parked";
        } else {
            stage = "the trail shows registration yet the registry check missed it — cache/listener inconsistency";
        }
        var failedText = failed != null
                ? " | FailedDevice: \"" + failed.errorMessage() + "\" @ " + failed.location()
                : " | no FailedDevice record";
        return new AssertionError("the 90 s drive budget starved; rig UDN " + udn
                + " — checkpoint trail: " + wireEvents + " wire event(s), " + claims + " claim(s), "
                + fetchAttempts + " fetch attempt(s), " + descriptions + " description(s) received, "
                + registered + " registration(s) — parked at: " + stage + failedText);
    }

    /**
     * Awaits the byebye/removal latch on the 90 s scale and, on
     * starvation, fails with the rig-specific CP message-log state: a
     * starved removal latch on an already-registered device means the
     * byebye NOTIFY never reached the CP (group egress dead or the byebye
     * datagram dropped — the same environment class as a discovery
     * starve), or reached it but the removal path did not fire.
     */
    private void expectByebyeLatch(CountDownLatch latch, String what, String announcedUdn)
            throws InterruptedException {
        if (latch.await(90, TimeUnit.SECONDS)) {
            return;
        }
        var entries = controlPoint.getMessageLog().getEntries();
        long rigByeByes = entries.stream()
                .filter(e -> e.summary().startsWith("NOTIFY byebye") && e.summary().contains(announcedUdn))
                .count();
        long allByeByes = entries.stream()
                .filter(e -> e.summary().startsWith("NOTIFY byebye")).count();
        var leg = rigByeByes == 0
                ? "the rig's byebye NOTIFY never reached the CP (group egress dead or the byebye datagram dropped — the device was registered before this window)"
                : "the rig's byebye NOTIFY reached the CP but the device was not removed (removal path)";
        throw new AssertionError(what + " — the 90 s latch starved; rig UDN " + announcedUdn + ": "
                + rigByeByes + " NOTIFY byebye(s) — " + leg
                + " (LAN-wide: " + allByeByes + " NOTIFY byebye(s))");
    }

    private MediaServerProxy discoveredServer() throws InterruptedException {
        var servers = controlPoint.discoverMediaServers();
        return servers.stream()
                .filter(s -> s.getUdn().equals(device.getUdn()))
                .findFirst()
                .orElseThrow(() -> new AssertionError(
                        "device not discovered: " + servers));
    }

    @Test
    void discoveryBrowseAndContentBytesRoundTrip() throws Exception {
        awaitWireSeen(device.getUdn());
        // Registration asserted on the REGISTRY — the drive's membership
        // read — not on a listener event: the background fetch can
        // register in the startRig gap, before any listener exists
        // (class javadoc), and a past event never re-fires.
        var proxy = driveRegistration(device.getUdn());

        assertThat(proxy.getFriendlyName()).isEqualTo("E2E-Server-" + id);
        assertThat(proxy.getDeviceType()).isEqualTo(MediaServerDevice.DEVICE_TYPE);

        // Browse over the proxy's SOAP client → device's SOAP endpoint
        var items = proxy.browseRoot();
        assertThat(items).hasSize(1);
        var item = items.getFirst();
        assertThat(item.getId()).isEqualTo("1");
        assertThat(item.getTitle()).isEqualTo("E2E Track");
        assertThat(item.getResourceUrl()).isNotNull();
        assertThat(item.getResourceUrl().toString())
                .isEqualTo(device.getBaseUrl() + "/media/1");
        assertThat(item.getProtocolInfo().contentFormat()).isEqualTo("audio/mpeg");

        // The DIDL <res> URL must serve the exact content bytes
        var response = client.send(
                HttpRequest.newBuilder(item.getResourceUrl().toURI()).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).containsExactly(PAYLOAD);
    }

    @Test
    void scpddocumentServedOverTheDeviceHost() throws Exception {
        awaitWireSeen(device.getUdn());
        driveRegistration(device.getUdn());

        var scpdUrl = URI.create(device.getBaseUrl() + "/contentDirectory/scpd.xml");
        var response = client.send(HttpRequest.newBuilder(scpdUrl).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(response.statusCode()).isEqualTo(200);
        // An SCPD carries the action/state-variable surface, not the
        // service's serviceType URN (that lives in the description document)
        assertThat(response.body()).contains("Browse");
        assertThat(response.body()).contains("GetSystemUpdateID");
        assertThat(response.body()).contains("urn:schemas-upnp-org:service-1-0");
    }

    // 300 s backstop: the wire (90) + drive (90) ladder, then the GENA
    // delivery latch (90) — the D-39 sum rule
    @Test
    @Timeout(300)
    void genaSubscribePublishNotifyRoundTrip() throws Exception {
        awaitWireSeen(device.getUdn());
        driveRegistration(device.getUdn());

        // The event URL comes from the description the ControlPoint fetched
        var eventUrl = extractEventSubUrl();
        assertThat(eventUrl).isNotNull();

        var subscriber = new GenaSubscriber("127.0.0.1", 0);
        subscriber.start();
        try {
            var eventLatch = new CountDownLatch(1);
            subscriber.addListener(event -> {
                if (event.changedVariables().containsKey("SystemUpdateID")) {
                    eventLatch.countDown();
                }
            });
            var subscription = subscriber.subscribe(
                    URI.create(eventUrl), ContentDirectory.SERVICE_ID,
                    Duration.ofSeconds(300));
            assertThat(subscription.sid()).isNotBlank();

            // A library change on the device must arrive as a NOTIFY
            var item = new ContentItem("2", "0", "Second Track", ContentItemType.AUDIO_ITEM);
            device.addContent(item, "second".getBytes(StandardCharsets.UTF_8));
            assertThat(eventLatch.await(90, TimeUnit.SECONDS))
                    .describedAs("device GENA publish → subscriber NOTIFY must arrive")
                    .isTrue();

            var renewed = subscriber.renew(subscription);
            assertThat(renewed.sid()).isEqualTo(subscription.sid());
            subscriber.unsubscribe(subscription);
        } finally {
            subscriber.close();
        }
    }

    // 300 s backstop: the wire (90) + drive (90) ladder, then the byebye
    // latch (90) — the D-39 sum rule
    @Test
    @Timeout(300)
    void deviceStopSendsByebyeAndControlPointForgetsIt() throws Exception {
        awaitWireSeen(device.getUdn());
        driveRegistration(device.getUdn());
        // Registration asserted on the REGISTRY (class javadoc — a
        // listener latch races the startRig-gap registration)
        assertThat(discoveredServer().getUdn()).isEqualTo(device.getUdn());

        // The byebye removal is a FORWARD event — the listener is in
        // place before device.stop() sends the byebye — so a latch is
        // sound here
        var removed = awaitUdn(device.getUdn());
        device.stop();
        expectByebyeLatch(removed, "SSDP BYE-BYE → ControlPoint must forget the device", device.getUdn());
        assertThat(device.isRunning()).isFalse();
    }

    private String extractEventSubUrl() {
        // The description XML carries the event subscription URL; pull it
        // out of the fetched description (the client's view of the device).
        var servers = controlPoint.discoverMediaServers();
        var xml = servers.stream()
                .filter(s -> s.getUdn().equals(device.getUdn()))
                .findFirst()
                .map(s -> s.getDescriptionXml())
                .orElse(null);
        if (xml == null) {
            return null;
        }
        var match = java.util.regex.Pattern
                .compile("<eventSubURL>([^<]+)</eventSubURL>")
                .matcher(xml);
        if (!match.find()) {
            return null;
        }
        // First service in the description is ContentDirectory
        var relative = match.group(1);
        return relative.startsWith("http") ? relative
                : device.getBaseUrl() + relative;
    }

    /**
     * A multicast-capable, up, non-loopback interface with an IPv4
     * address — the same environment gate as
     * {@code ControlPointSsdpE2ETest}.
     */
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
