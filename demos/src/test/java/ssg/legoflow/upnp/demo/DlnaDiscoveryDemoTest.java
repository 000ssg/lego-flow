package ssg.legoflow.upnp.demo;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import ssg.legoflow.upnp.ssdp.SsdpConstants;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.StandardProtocolFamily;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.charset.StandardCharsets;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests for {@link DlnaDiscoveryDemo} — the UPnP composite over the
 * production wire path (ServiceGroup-hosted SSDP + real multicast
 * discovery + the devices' own HTTP hosts for description/SOAP/GENA +
 * content bytes + byebye departure).
 *
 * <p>Environment gate (mirrors the upnp module's L3 E2E suites,
 * {@code SsdpServiceBranchE2ETest} / {@code ControlPointSsdpE2ETest}, and
 * their {@code SsdpMulticastEnv} helper): the test is SKIPPED — not failed —
 * where the machine has no multicast-capable IPv4 interface (e.g. Windows),
 * where the JDK does not expose {@code SO_REUSEPORT} (the Windows JDK — the
 * demo runs two or more co-located :1900 services), or where the interface
 * has no multicast route (a one-datagram egress probe — the macOS CI agent
 * of run 134111499609 exposed an interface but had no route, so the first
 * SEND threw NoRouteToHostException). A missing capability is an environment
 * fact, and the skip is asserted explicitly (the assumption message states it).
 *
 * <p>Budgets per the D-38 30 s policy scale: the demo's discovery/event/
 * removal latches run 30 s, and the class backstop ({@link Timeout}) outlasts
 * a single stall regime (120 s minimum for a class with 30 s latches).
 *
 * @since 0.2.0
 */
@Timeout(120)
class DlnaDiscoveryDemoTest {

    @Test
    void testAllFeatures() throws Exception {
        // Given: an environment that can run real multicast SSDP — otherwise
        // an explicit skip (a missing interface is an environment fact, not
        // a hidden failure).
        Assumptions.assumeTrue(DlnaDiscoveryDemo.isMulticastAvailable(),
                "no multicast-capable IPv4 interface (e.g. Windows) — SSDP discovery demo skipped");
        Assumptions.assumeTrue(reusePortSupported(),
                "SO_REUSEPORT unsupported (e.g. Windows JDK) — SSDP discovery demo skipped");
        assumeMulticastEgress();

        // When: the full composite runs — ServiceGroup-hosted SSDP, real
        // NOTIFY alive discovery, HTTP description fetch, SOAP browse/play,
        // content bytes from the DIDL res URL, GENA events over the wire,
        // then NOTIFY ssdp:byebye.
        var results = DlnaDiscoveryDemo.runAll();

        // Then: discovery over real multicast
        assertThat(results.devicesDiscovered())
                .as("control point devices (demo devices + any real LAN devices present)")
                .isGreaterThanOrEqualTo(2);
        assertThat(results.demoDevicesDiscovered())
                .as("the demo media server and renderer must both register on the control point")
                .isEqualTo(2);
        assertThat(results.serversDiscovered())
                .as("the demo media server must be classified as a server")
                .isEqualTo(1);
        assertThat(results.renderersDiscovered())
                .as("the demo renderer must be classified as a renderer")
                .isEqualTo(1);

        // Then: remote SOAP browsing of the small content library
        assertThat(results.rootItemsBrowsed())
                .as("the root container holds the Music container")
                .isEqualTo(1);
        assertThat(results.musicItemsBrowsed())
                .as("the Music container holds the two demo tracks")
                .isEqualTo(2);

        // Then: the DIDL res URL serves the exact content bytes the demo stored
        assertThat(results.contentBytesFetched())
                .as("the res URL must serve the stored track payload")
                .isEqualTo("lego-flow dlna demo track 1".length());
        assertThat(results.contentBytesMatch())
                .as("the fetched bytes must equal the stored payload")
                .isTrue();

        // Then: playback through the wire, with the events coming back
        // over GENA (subscribe → Play/SetVolume → NOTIFY)
        assertThat(results.playedItemId()).as("the first audio track is played").isEqualTo("100");
        assertThat(results.playedItemTitle()).isEqualTo("Track1.mp3");
        assertThat(results.transportEventReceived())
                .as("the wire-driven Play must arrive back as a GENA PlayStarted")
                .isTrue();
        assertThat(results.volumeEventReceived())
                .as("the wire-driven SetVolume must arrive back as a GENA VolumeChanged")
                .isTrue();

        // Then: departure
        assertThat(results.devicesRemoved())
                .as("the byebye must remove both demo devices from the control point")
                .isTrue();
    }

    /**
     * The demo runs the device-side SSDP, a ControlPoint, and the devices'
     * hosts — two or more co-located :1900 services, which need
     * SO_REUSEPORT; the Windows JDK does not expose the option
     * (run 134111499609).
     */
    private static boolean reusePortSupported() {
        try (var channel = DatagramChannel.open(StandardProtocolFamily.INET)) {
            channel.setOption(StandardSocketOptions.SO_REUSEPORT, true);
            return true;
        } catch (UnsupportedOperationException unsupported) {
            return false;
        } catch (IOException e) {
            return true; // an open failure is not a support verdict — the bind below is
        }
    }

    /**
     * One probe datagram to the SSDP group: a route-less multicast
     * environment (a VPN-captured route) skips, it does not fail
     * (NoRouteToHostException on the macOS CI agent, run 134111499609).
     */
    private static void assumeMulticastEgress() {
        var iface = DlnaDiscoveryDemo.findMulticastInterface();
        try (var probe = DatagramChannel.open(StandardProtocolFamily.INET)
                .setOption(StandardSocketOptions.SO_REUSEADDR, true)
                .setOption(StandardSocketOptions.IP_MULTICAST_TTL, 4)
                .setOption(StandardSocketOptions.IP_MULTICAST_LOOP, true)
                .setOption(StandardSocketOptions.IP_MULTICAST_IF, iface)) {
            try {
                probe.setOption(StandardSocketOptions.SO_REUSEPORT, true);
            } catch (UnsupportedOperationException unsupported) {
                // SO_REUSEPORT unavailable (e.g. the Windows JDK) — SO_REUSEADDR only.
            }
            probe.bind(new InetSocketAddress(SsdpConstants.MULTICAST_PORT));
            probe.send(ByteBuffer.wrap("legoflow-ssdp-demo-probe".getBytes(StandardCharsets.US_ASCII)),
                    SsdpConstants.getMulticastSocketAddress());
        } catch (Exception e) {
            Assumptions.assumeTrue(false, "SSDP discovery demo unavailable (multicast egress) — " + e);
        }
    }
}
