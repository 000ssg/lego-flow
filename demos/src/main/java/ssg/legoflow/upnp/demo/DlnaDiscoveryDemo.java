package ssg.legoflow.upnp.demo;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ssg.legoflow.service.manager.ServiceGroup;
import ssg.legoflow.upnp.controlpoint.ControlPoint;
import ssg.legoflow.upnp.controlpoint.DeviceListener;
import ssg.legoflow.upnp.controlpoint.DeviceProxy;
import ssg.legoflow.upnp.controlpoint.MediaRendererProxy;
import ssg.legoflow.upnp.controlpoint.MediaServerProxy;
import ssg.legoflow.upnp.dlna.DlnaMediaFormat;
import ssg.legoflow.upnp.mediaserver.ContentContainer;
import ssg.legoflow.upnp.mediaserver.ContentItem;
import ssg.legoflow.upnp.mediaserver.ContentItemType;
import ssg.legoflow.upnp.mediaserver.MediaServerDevice;
import ssg.legoflow.upnp.mediarenderer.MediaRendererDevice;
import ssg.legoflow.upnp.mediarenderer.PlaybackEvent;
import ssg.legoflow.upnp.mediarenderer.PlaybackListener;
import ssg.legoflow.upnp.ssdp.SsdpService;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * UPnP composite demo — the full handler set configured and used over the
 * PRODUCTION wire path, with the SSDP endpoint driven by a single
 * {@link ServiceGroup}.
 *
 * <p>The composite runs every protocol layer of the module on the wire:
 * <ol>
 *   <li><b>SSDP (service branch, group-driven)</b> — one
 *       {@link ServiceGroup} hosts the device-side {@link SsdpService}
 *       (the {@code SsdpService(NetworkInterface, ServiceGroup)}
 *       constructor: the multicast channel's receives are dispatched by the
 *       group's selector; the core keeps its own channel for the send
 *       sink). Fixed SSDP port 1900, SO_REUSEADDR + SO_REUSEPORT — the
 *       control point's own SSDP co-locates on the same port.</li>
 *   <li><b>HTTP device host</b> — each {@link MediaServerDevice} /
 *       {@link MediaRendererDevice} starts its own {@code UpnpDeviceHttpServer}:
 *       description XML, SCPD documents, the media content bytes, the SOAP
 *       control endpoints (with UPnP fault mapping), and the GENA event
 *       endpoints.</li>
 *   <li><b>SSDP advertising</b> — the devices advertise rootdevice +
 *       device type + each service USN (real NOTIFY alive on
 *       239.255.255.250:1900); the {@link ControlPoint} discovers them via
 *       real multicast and fetches the descriptions over HTTP.</li>
 *   <li><b>SOAP</b> — Browse (root + Music container) and
 *       SetAVTransportURI/Play/SetVolume through the REMOTE proxies
 *       (no local-device shortcut).</li>
 *   <li><b>Content bytes</b> — the DIDL {@code <res>} URL from the Browse
 *       result is fetched over the wire and verified against the payload
 *       the demo put into the library.</li>
 *   <li><b>GENA, both directions</b> — {@code subscribeTransportEvents} on
 *       the remote renderer proxy hosts a real {@code GenaSubscriber},
 *       SUBSCRIBEs to the device's AVTransport + RenderingControl event
 *       endpoints, and the wire-driven Play / SetVolume arrive back as
 *       {@code PlayStarted} / {@code VolumeChanged} NOTIFYs.</li>
 *   <li><b>Departure</b> — {@code device.stop()} sends NOTIFY ssdp:byebye
 *       for every advertised USN and both devices leave the control point.</li>
 * </ol>
 *
 * <p><b>Environment:</b> requires a multicast-capable, up, non-loopback IPv4
 * interface — the same gate as the upnp module's L3 E2E suites. On an
 * active LAN real devices also answer the control point's M-SEARCH —
 * {@link Results#demoDevicesDiscovered()} therefore counts only THIS
 * demo's UDNs.
 *
 * @since 0.2.0
 */
public final class DlnaDiscoveryDemo {

    private static final Logger LOG = LoggerFactory.getLogger(DlnaDiscoveryDemo.class);

    /** D-38 30 s policy scale — positive-path receive latch (multicast discovery). */
    private static final Duration DISCOVERY_BUDGET = Duration.ofSeconds(30);

    /** D-38 30 s policy scale — wire Play → GENA PlayStarted latch. */
    private static final Duration EVENT_BUDGET = Duration.ofSeconds(30);

    /** D-38 30 s policy scale — byebye → control-point removal latch. */
    private static final Duration REMOVAL_BUDGET = Duration.ofSeconds(30);

    /** The media payload the demo puts into the library (verified after the wire fetch). */
    private static final byte[] TRACK1_PAYLOAD =
            "lego-flow dlna demo track 1".getBytes(StandardCharsets.UTF_8);
    private static final byte[] TRACK2_PAYLOAD =
            "lego-flow dlna demo track 2".getBytes(StandardCharsets.UTF_8);

    private final NetworkInterface networkInterface;
    private final ServiceGroup serviceGroup;
    private final SsdpService ssdp;
    private final MediaServerDevice server;
    private final MediaRendererDevice renderer;
    private final ControlPoint controlPoint;
    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    private final AtomicReference<MediaServerProxy> serverProxy = new AtomicReference<>();
    private final AtomicReference<MediaRendererProxy> rendererProxy = new AtomicReference<>();
    private PlaybackListener transportListener;

    /**
     * Results of the composite wire-path run.
     *
     * @param devicesDiscovered        all devices registered on the control point at
     *                                 discovery time (demo devices + any real LAN devices)
     * @param demoDevicesDiscovered    demo devices registered (the media server and the renderer)
     * @param serversDiscovered        demo media server proxies on the control point
     * @param renderersDiscovered      demo media renderer proxies on the control point
     * @param rootItemsBrowsed         children returned by the remote Browse of the root container
     * @param musicItemsBrowsed        children returned by the remote Browse of the Music container
     * @param contentBytesFetched      bytes fetched from the DIDL res URL of the played track
     * @param contentBytesMatch        the fetched bytes equal the payload the demo stored
     * @param playedItemId             object ID of the item played through the renderer
     * @param playedItemTitle          title of the item that was played
     * @param transportEventReceived   the wire-driven Play arrived back as a GENA PlayStarted
     * @param volumeEventReceived      the wire-driven SetVolume arrived back as a GENA VolumeChanged
     * @param devicesRemoved           both demo UDNs are gone from the control point after byebye
     * @since 0.2.0
     */
    public record Results(
            int devicesDiscovered,
            int demoDevicesDiscovered,
            int serversDiscovered,
            int renderersDiscovered,
            int rootItemsBrowsed,
            int musicItemsBrowsed,
            int contentBytesFetched,
            boolean contentBytesMatch,
            String playedItemId,
            String playedItemTitle,
            boolean transportEventReceived,
            boolean volumeEventReceived,
            boolean devicesRemoved) {
    }

    /**
     * Creates the composite: ServiceGroup + SSDP + both devices (with their
     * own HTTP hosts) + control point, all wired for the wire path.
     *
     * @param networkInterface the multicast-capable interface for SSDP
     * @throws IOException if the SSDP channel cannot be bound
     * @since 0.2.0
     */
    private DlnaDiscoveryDemo(NetworkInterface networkInterface) throws IOException {
        this.networkInterface = networkInterface;

        // One ServiceGroup drives the device-side SSDP multicast channel
        // (selector → onDatagram → SsdpChannelHandler → processMessage) —
        // the service branch of the module's dual-branch SSDP design.
        this.serviceGroup = ServiceGroup.builder("dlna-discovery-demo")
                .dataSelectorCount(1)
                .selectTimeoutMs(50)
                .build();
        this.serviceGroup.start();

        // Device-side SSDP — the group dispatches receives; the core keeps
        // its own channel for the send sink (fixed :1900, REUSEADDR+REUSEPORT).
        this.ssdp = new SsdpService(networkInterface, serviceGroup);

        // The devices host their own HTTP endpoints (description, SCPD,
        // content bytes, SOAP control, GENA event) and advertise over the
        // injected SSDP service in start(); stop() sends the BYE-BYEs.
        this.server = new MediaServerDevice("Lego Flow DLNA Demo Server");
        this.renderer = new MediaRendererDevice("Lego Flow DLNA Demo Renderer");
        server.setSsdpService(ssdp);
        renderer.setSsdpService(ssdp);
        server.setHostAddress("127.0.0.1");
        server.setHttpPort(0);
        renderer.setHostAddress("127.0.0.1");
        renderer.setHttpPort(0);

        buildLibrary();

        // The control point runs its own (socket-branch) SSDP on the same
        // interface — it must join the multicast group BEFORE the devices
        // announce: the initial NOTIFY is fire-and-forget.
        this.controlPoint = new ControlPoint(networkInterface);
        controlPoint.getMessageLog().setEnabled(true);
    }

    /**
     * Runs the full composite: discover over real multicast, browse and
     * fetch the content bytes, subscribe to transport events over GENA,
     * play and set the volume over SOAP, then depart with NOTIFY
     * ssdp:byebye.
     *
     * @return the results of the wire-path run
     * @throws Exception if any phase fails or times out (budgets per D-38)
     * @since 0.2.0
     */
    public Results run() throws Exception {
        var added = new CountDownLatch(2);
        var removed = new CountDownLatch(2);
        var addedUdns = ConcurrentHashMap.newKeySet();
        controlPoint.addDeviceListener(new DeviceListener() {
            @Override
            public void onDeviceAdded(DeviceProxy device) {
                if (demoUdns().contains(device.getUdn()) && addedUdns.add(device.getUdn())) {
                    added.countDown();
                }
            }

            @Override
            public void onDeviceRemoved(DeviceProxy device) {
                if (demoUdns().contains(device.getUdn())) {
                    removed.countDown();
                }
            }
        });

        // Start the control point (real M-SEARCH) FIRST, then let the
        // devices announce on SSDP (their start() advertises every USN).
        controlPoint.start();
        server.start();
        renderer.start();

        if (!added.await(DISCOVERY_BUDGET.toSeconds(), TimeUnit.SECONDS)) {
            throw new IllegalStateException(
                    "Control point did not discover the demo devices via SSDP within "
                            + DISCOVERY_BUDGET + " — control point devices: "
                            + controlPoint.getDevices());
        }
        LOG.info("Discovered demo devices on the control point");

        var servers = controlPoint.discoverMediaServers().stream()
                .filter(proxy -> proxy.getUdn().equals(server.getUdn()))
                .toList();
        var renderers = controlPoint.discoverMediaRenderers().stream()
                .filter(proxy -> proxy.getUdn().equals(renderer.getUdn()))
                .toList();
        if (servers.isEmpty() || renderers.isEmpty()) {
            throw new IllegalStateException(
                    "Discovered demo devices are incomplete: servers=" + servers.size()
                            + ", renderers=" + renderers.size());
        }
        serverProxy.set(servers.getFirst());
        rendererProxy.set(renderers.getFirst());

        var totalDevices = controlPoint.getDevices().size();
        var demoDevices = (int) controlPoint.getDevices().stream()
                .filter(device -> demoUdns().contains(device.getUdn()))
                .count();

        // Browse the library through the REMOTE proxy (SOAP over the wire)
        var rootItems = serverProxy.get().browseRoot();
        var musicItems = serverProxy.get().browse("1");
        var track = musicItems.stream()
                .filter(item -> item.getType() == ContentItemType.AUDIO_ITEM)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(
                        "No audio item in the Music container: " + musicItems));
        LOG.info("Browsed {} root items, {} music items over SOAP; playing '{}'",
                rootItems.size(), musicItems.size(), track.getTitle());

        // The DIDL <res> URL must serve the exact content bytes over the wire
        var fetched = fetchContent(track);

        // GENA first (subscribe), then the wire actions that trigger events
        var transportEvent = new CountDownLatch(1);
        var volumeEvent = new CountDownLatch(1);
        transportListener = event -> {
            if (event instanceof PlaybackEvent.PlayStarted) {
                transportEvent.countDown();
            }
            if (event instanceof PlaybackEvent.VolumeChanged) {
                volumeEvent.countDown();
            }
        };
        rendererProxy.get().subscribeTransportEvents(transportListener);

        // Play through the REMOTE renderer proxy (SetAVTransportURI + Play
        // over the wire) and listen for it coming back over GENA
        rendererProxy.get().playItem(track);
        var transportReceived = transportEvent.await(EVENT_BUDGET.toSeconds(), TimeUnit.SECONDS);
        LOG.info("Wire-driven Play → GENA PlayStarted received={}", transportReceived);

        rendererProxy.get().setVolume(42);
        var volumeReceived = volumeEvent.await(EVENT_BUDGET.toSeconds(), TimeUnit.SECONDS);
        LOG.info("Wire-driven SetVolume → GENA VolumeChanged received={}", volumeReceived);

        // Departure: each device sends BYE-BYE for every advertised USN
        server.stop();
        renderer.stop();
        var removedLatch = removed.await(REMOVAL_BUDGET.toSeconds(), TimeUnit.SECONDS);
        var oursGone = controlPoint.getDevices().stream()
                .noneMatch(device -> demoUdns().contains(device.getUdn()));
        var devicesRemoved = removedLatch && oursGone;
        LOG.info("Demo devices removed from the control point={}", devicesRemoved);

        return new Results(
                totalDevices, demoDevices, servers.size(), renderers.size(),
                rootItems.size(), musicItems.size(),
                fetched.length, java.util.Arrays.equals(fetched, TRACK1_PAYLOAD),
                track.getId(), track.getTitle(),
                transportReceived, volumeReceived, devicesRemoved);
    }

    /**
     * Fetches the content bytes at the DIDL res URL of the given item.
     *
     * @param item the content item whose res URL is fetched
     * @return the fetched bytes
     * @throws Exception if the fetch fails
     * @since 0.2.0
     */
    private byte[] fetchContent(ContentItem item) throws Exception {
        var response = client.send(
                HttpRequest.newBuilder(item.getResourceUrl().toURI()).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() != 200) {
            throw new IllegalStateException(
                    "Content fetch from " + item.getResourceUrl() + " failed: HTTP "
                            + response.statusCode());
        }
        return response.body();
    }

    /**
     * Returns the UDNs of the demo devices (server + renderer).
     *
     * @since 0.2.0
     */
    private Set<String> demoUdns() {
        return Set.of(server.getUdn(), renderer.getUdn());
    }

    /**
     * Builds the demo content library: a Music container with two tracks
     * and their byte payloads (served by the device's own HTTP host).
     *
     * @since 0.2.0
     */
    private void buildLibrary() {
        var music = new ContentContainer("1", "0", "Music", true);
        server.addContainer(music);

        var track1 = new ContentItem("100", "1", "Track1.mp3", ContentItemType.AUDIO_ITEM);
        track1.setCreator("Demo Artist")
                .setGenre("Rock")
                .setDuration(Duration.ofMinutes(3).plusSeconds(45))
                .setProtocolInfo(DlnaMediaFormat.MP3.toProtocolInfo());
        server.addContent(track1, TRACK1_PAYLOAD);

        var track2 = new ContentItem("101", "1", "Track2.mp3", ContentItemType.AUDIO_ITEM);
        track2.setCreator("Demo Artist")
                .setGenre("Rock")
                .setDuration(Duration.ofMinutes(4).plusSeconds(20))
                .setProtocolInfo(DlnaMediaFormat.MP3.toProtocolInfo());
        server.addContent(track2, TRACK2_PAYLOAD);
    }

    /**
     * Stops all components in teardown order: the GENA listener, the control
     * point, the SSDP service, then the ServiceGroup (its registered
     * channels are closed with the group).
     *
     * @since 0.2.0
     */
    public void stop() {
        var proxy = rendererProxy.get();
        if (proxy != null && transportListener != null) {
            try {
                proxy.unsubscribeTransportEvents(transportListener);
            } catch (Exception ignored) {
                // teardown — failures are already surfaced by run()
            }
        }
        if (controlPoint != null) {
            try {
                controlPoint.close();
            } catch (Exception ignored) {
                // teardown
            }
        }
        if (ssdp != null) {
            try {
                ssdp.close();
            } catch (IOException ignored) {
                // teardown
            }
        }
        if (serviceGroup != null) {
            serviceGroup.close();
        }
    }

    /**
     * Returns a multicast-capable, up, non-loopback interface with a
     * non-loopback IPv4 address, or {@code null} if the environment has none
     * (e.g. Windows in some configurations) — the same selection the upnp
     * module's L3 E2E suites use.
     *
     * @return the interface, or null
     * @since 0.2.0
     */
    public static NetworkInterface findMulticastInterface() {
        try {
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
        } catch (SocketException e) {
            LOG.error("Failed to enumerate network interfaces: {}", e.getMessage(), e);
            return null;
        }
    }

    /**
     * Returns whether the environment can run the demo (a multicast-capable
     * IPv4 interface is present).
     *
     * @return true if the demo can run on this machine
     * @since 0.2.0
     */
    public static boolean isMulticastAvailable() {
        return findMulticastInterface() != null;
    }

    /**
     * Runs the full composite and returns the results.
     *
     * @return the results of the wire-path run
     * @throws IllegalStateException if no multicast-capable IPv4 interface exists
     * @throws Exception if any phase fails or times out
     * @since 0.2.0
     */
    public static Results runAll() throws Exception {
        var iface = findMulticastInterface();
        if (iface == null) {
            throw new IllegalStateException(
                    "No multicast-capable IPv4 interface — SSDP discovery requires one "
                            + "(a missing interface is an environment fact; skip, do not fake)");
        }
        var demo = new DlnaDiscoveryDemo(iface);
        try {
            return demo.run();
        } finally {
            demo.stop();
        }
    }

    /**
     * Main entry point for running the demo standalone.
     *
     * @param args command-line arguments (unused)
     * @since 0.2.0
     */
    public static void main(String[] args) {
        try {
            var results = runAll();
            System.out.println("=== UPnP Composite (wire path) Results ===");
            System.out.println("Devices discovered (control point): " + results.devicesDiscovered());
            System.out.println("Demo devices discovered:            " + results.demoDevicesDiscovered());
            System.out.println("Media servers discovered:           " + results.serversDiscovered());
            System.out.println("Media renderers discovered:         " + results.renderersDiscovered());
            System.out.println("Root items browsed:                 " + results.rootItemsBrowsed());
            System.out.println("Music items browsed:                " + results.musicItemsBrowsed());
            System.out.println("Content bytes fetched:              " + results.contentBytesFetched()
                    + " (match=" + results.contentBytesMatch() + ")");
            System.out.println("Played item:                        "
                    + results.playedItemId() + " (" + results.playedItemTitle() + ")");
            System.out.println("GENA PlayStarted received:          " + results.transportEventReceived());
            System.out.println("GENA VolumeChanged received:        " + results.volumeEventReceived());
            System.out.println("Demo devices removed:               " + results.devicesRemoved());
        } catch (Exception e) {
            System.err.println("DlnaDiscoveryDemo failed: " + e.getMessage());
            System.exit(1);
        }
    }
}
