package ssg.legoflow.upnp.demo;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests for {@link DlnaDiscoveryDemo} — the UPnP composite over the
 * production wire path (ServiceGroup-hosted SSDP + real multicast
 * discovery + the devices' own HTTP hosts for description/SOAP/GENA +
 * content bytes + byebye departure).
 *
 * <p>Environment gate (mirrors the upnp module's L3 E2E suites,
 * {@code SsdpServiceBranchE2ETest} / {@code ControlPointSsdpE2ETest}): the
 * test is SKIPPED — not failed — where the machine has no multicast-capable
 * IPv4 interface (e.g. Windows). A missing interface is an environment fact,
 * and the skip is asserted explicitly (the assumption message states it).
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
}
