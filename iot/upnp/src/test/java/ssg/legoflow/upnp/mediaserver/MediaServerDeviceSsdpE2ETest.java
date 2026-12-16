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
 * <p>D-38/D-39 scale: the discovery and delivery latches run 90 s
 * (the 30 s scale flaked under the local 18-fork `mvn -T 1C` regime —
 * one discovery latch starved for the full 30 s although ~4 rescan
 * opportunities — M-SEARCH every 10 s plus the one-shot at start —
 * fired, and the sibling tests discovered in ~200 ms: a transient
 * anomaly window wider than one stall regime), with the 120 s class
 * backstop per D-39. Per-datagram multicast loss is the documented
 * flake source: the device re-advertises a few seconds after start
 * (early refresh) and answers M-SEARCH (registered identities), and
 * the control point re-scans periodically — discovery no longer
 * depends on one datagram.
 */
@Timeout(120)
class MediaServerDeviceSsdpE2ETest {

    private final String id = UUID.randomUUID().toString().substring(0, 8);
    private static final byte[] PAYLOAD =
            "lego-flow upnp device wire E2E content".getBytes(StandardCharsets.UTF_8);

    private NetworkInterface iface;
    private SsdpService ssdp;
    private MediaServerDevice device;
    private ControlPoint controlPoint;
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
        // first loses the datagram (the device's early re-advertisement a
        // few seconds later is the in-window recovery for it).
        controlPoint = new ControlPoint(iface);
        controlPoint.start();

        device = new MediaServerDevice("E2E-Server-" + id);
        device.setHostAddress("127.0.0.1");
        device.setHttpPort(0);
        device.setSsdpService(ssdp);
        var item = new ContentItem("1", "0", "E2E Track", ContentItemType.AUDIO_ITEM);
        item.setProtocolInfo(DlnaProtocolInfo.httpGet("audio/mpeg", "MP3"));
        device.addContent(item, PAYLOAD);
        device.start();
    }

    @AfterEach
    void stopRig() {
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
        var latch = awaitUdn(device.getUdn());
        assertThat(latch.await(90, TimeUnit.SECONDS))
                .describedAs("SSDP NOTIFY → ControlPoint description fetch → proxy must land")
                .isTrue();

        var proxy = discoveredServer();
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
        var latch = awaitUdn(device.getUdn());
        assertThat(latch.await(90, TimeUnit.SECONDS)).isTrue();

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

    @Test
    void genaSubscribePublishNotifyRoundTrip() throws Exception {
        var latch = awaitUdn(device.getUdn());
        assertThat(latch.await(90, TimeUnit.SECONDS)).isTrue();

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

    @Test
    void deviceStopSendsByebyeAndControlPointForgetsIt() throws Exception {
        var added = awaitUdn(device.getUdn());
        assertThat(added.await(90, TimeUnit.SECONDS)).isTrue();
        assertThat(discoveredServer().getUdn()).isEqualTo(device.getUdn());

        var removed = awaitUdn(device.getUdn());
        device.stop();
        assertThat(removed.await(90, TimeUnit.SECONDS))
                .describedAs("SSDP BYE-BYE → ControlPoint must forget the device")
                .isTrue();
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
