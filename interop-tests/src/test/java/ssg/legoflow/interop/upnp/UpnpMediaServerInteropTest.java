package ssg.legoflow.interop.upnp;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Timeout;
import ssg.legoflow.upnp.mediaserver.ContentItem;
import ssg.legoflow.upnp.mediaserver.ContentItemType;
import ssg.legoflow.upnp.mediaserver.MediaServerDevice;
import ssg.legoflow.upnp.ssdp.SsdpService;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * UPnP interop — REVERSE cell: the reference control-point side
 * (python upnpclient 2.0.3, one-shot container) against the lego
 * {@code MediaServerDevice} (in-process in this JVM). The live-verified
 * reference shape (the golden evidence for every assertion below) is
 * recorded in the WIP.md §8.40 ledger entry.
 *
 * <p><b>Network reality</b>: the client container runs
 * {@code network_mode: host} — SSDP discovery is L2 multicast, so it must
 * share ONE network namespace with this JVM (CI ubuntu: a host-net
 * container IS the runner's netns). The client discovers the device and
 * writes its verdict to {@code interop-tests/results/} (a bind-mounted
 * volume — the host-side poll here is pure filesystem, no docker CLI).
 * The one-shot budget ladder (the client-outlasts-peer rule): the
 * client's 180 s discovery deadline starts at {@code compose up}
 * (BEFORE the gate finishes and this JVM starts) and must outlast gate
 * + JVM startup + class init; this test's 240 s verdict poll in turn
 * outlasts the client's deadline (a no-device failure arrives as the
 * client's FAIL verdict, not a test timeout).
 *
 * <p><b>The netns gate (measure or skip)</b>: the client writes a
 * {@code HOSTNAME=...} marker at start and rewrites it on every
 * discovery retry. {@link #setUp()} DELETES the marker (a stale verdict
 * from a previous run must not launder the test), waits for the
 * client's rewrite (proof the client is alive in THIS run), and
 * requires its hostname to equal this JVM's — false when this JVM is
 * NOT in the client's netns (local Colima: the client is in the VM's
 * netns, this JVM on the Mac) → SKIP, never fail.
 *
 * <p><b>Wire pins (WIP §8.40)</b>: the reference CP asserts, through
 * its SCPD-validated SOAP path, the ContentDirectory Browse pin
 * ({@code BrowseFlag=BrowseDirectChildren} — the ContentDirectory:1
 * spec value, UPnP-av-ContentDirectory v2-2006 §2.3.12 / v4-2015,
 * pinned in iot/upnp/doc/specs; the anacrolix/dms reference SCPD
 * carries the same values) — the reference faults on a flag value
 * outside the lego device's own SCPD allowedValues — the container
 * tree (root → interop container → the two items), the DIDL titles/ids,
 * the content delivery (the audio item's res URL serves its 128 KiB
 * payload byte-exact), and the ConnectionManager source protocol info.
 *
 * <p><b>Load-tolerance budgets</b> (D-38/D-39 scale): the 240 s verdict
 * poll outlasts the client's 180 s deadline; the class backstop
 * outlasts gate + poll.
 *
 * @since 0.1.0
 */
@Tag("interop-upnp")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(value = 300, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class UpnpMediaServerInteropTest {

    /** The canonical device identity (the client's --friendly argument). */
    private static final String FRIENDLY_NAME = "LegoFlow-Interop-MediaServer";
    /**
     * The reference CP's verdict file on the shared results volume —
     * relative to the test JVM's working directory, which Gradle sets to
     * the interop-tests project directory (the same convention as the
     * gRPC reverse cell's {@code results/client-result.txt}; the
     * compose file's {@code ./results:/results} mount is the same
     * directory). An in-VM JUnit-console run needs {@code -w} on the
     * interop-tests directory for this relative path.
     */
    private static final Path RESULTS_FILE =
            Path.of("results", "upnp-client-result.txt");
    /** Bounded wait for the client's marker rewrite (its retry cadence). */
    private static final long MARKER_BUDGET_MS = 60_000;
    /** Outlasts the client's 180 s discovery deadline (D-39 shape). */
    private static final long VERDICT_BUDGET_MS = 240_000;

    private NetworkInterface iface;
    private SsdpService ssdp;
    private MediaServerDevice device;
    private String clientHostname;

    /**
     * The netns's PRIMARY interface (en-/eth-/wlan-prefixed with an
     * IPv4 address — the module's findAllPhysicalInterfaces precedence);
     * {@code null} where none fits (SKIP).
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

    private static String localHostname() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return null;
        }
    }

    private static String markerHostname() throws Exception {
        if (!Files.exists(RESULTS_FILE)) {
            return null;
        }
        for (var line : Files.readAllLines(RESULTS_FILE)) {
            if (line.startsWith("HOSTNAME=")) {
                var h = line.substring("HOSTNAME=".length()).trim();
                if (!h.isBlank()) {
                    return h;
                }
            }
        }
        return null;
    }

    @BeforeAll
    void setUp() throws Exception {
        this.iface = pickMulticastInterface();
        assumeTrue(iface != null,
                "no physical (en*/eth*/wlan*) multicast interface with an IPv4 address");

        // Stale-verdict guard: drop any verdict from a previous run, then
        // wait for the client to REWRITE its marker (proof it is alive in
        // this run — the one-shot client rewrites on every discovery
        // retry, so the rewrite arrives within its retry cadence).
        try {
            Files.deleteIfExists(RESULTS_FILE);
        } catch (java.nio.file.AccessDeniedException e) {
            // A missing ./results at `docker compose up` time is created
            // by the DAEMON as root:root 0755 — this user cannot unlink
            // the marker inside it, and a marker that cannot be cleared
            // cannot be trusted as "rewritten in this run" either.
            throw new IllegalStateException(
                    "the results directory is not writable by this user ("
                            + e + ") — pre-create interop-tests/results "
                            + "BEFORE docker compose up (the CI gate does; "
                            + "a stale marker cannot be cleared, so the "
                            + "alive-check below would be unsound)", e);
        }
        var deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(MARKER_BUDGET_MS);
        while (System.nanoTime() < deadline) {
            this.clientHostname = markerHostname();
            if (clientHostname != null) {
                break;
            }
            Thread.sleep(2000);
        }
        assumeTrue(clientHostname != null,
                "no reference control point in this run — bring up the "
                        + "interop-upnp group (docker compose -f "
                        + "docker-compose.upnp.yml up -d); locally on macOS the "
                        + "client container runs in the Colima VM's netns, not "
                        + "the Mac's, so the reverse cell runs on CI ubuntu "
                        + "(where a host-net container IS the runner's netns)");

        var local = localHostname();
        assumeTrue(local != null && local.equals(clientHostname),
                "the reference CP runs in a DIFFERENT network namespace "
                        + "(client hostname=" + clientHostname
                        + ", this JVM=" + local + ") — locally on macOS the "
                        + "client is in the Colima VM's netns while this JVM is "
                        + "on the Mac; the cross-stack leg runs on CI ubuntu, "
                        + "where both share the runner's netns");

        ssdp = new SsdpService(iface);
        ssdp.start();

        // The canonical interop content (mirrored in the reference CP's
        // pins: the container 100 under the root 0, the two items 200/201).
        device = new MediaServerDevice(FRIENDLY_NAME);
        device.addContent(new ContentItem(
                "100", "0", "LegoFlow Interop Container", ContentItemType.CONTAINER));
        var audioData = new byte[128 * 1024];
        Arrays.fill(audioData, (byte) 0xAB);
        device.addContent(new ContentItem(
                "200", "100", "LegoFlow Interop Audio", ContentItemType.AUDIO_ITEM), audioData);
        var videoData = new byte[64 * 1024];
        Arrays.fill(videoData, (byte) 0xCD);
        device.addContent(new ContentItem(
                "201", "100", "LegoFlow Interop Video", ContentItemType.VIDEO_ITEM), videoData);

        device.setSsdpService(ssdp);
        // 127.0.0.1 is enough: the reference CP is CO-LOCATED in this
        // netns (host-net container = the runner's netns), so the
        // description URL the device advertises stays on the shared
        // loopback — the same way miniupnpd's 200 OK LOCATION reaches
        // the forward-cell CP from the netns LAN IP.
        device.setHostAddress("127.0.0.1");
        device.start();
    }

    @AfterAll
    void tearDown() throws Exception {
        if (device != null) {
            device.stop();
        }
        if (ssdp != null) {
            ssdp.close();
        }
    }

    /**
     * The full reverse cell: the reference CP discovers the lego device
     * over SSDP, fetches the description through ITS parser, invokes
     * Browse (the spec flag, SCPD-validated by the reference), asserts
     * the content tree + the content delivery + the protocol info, and
     * writes its verdict. The assertion here is on the VERDICT (the
     * reference's own checks are the wire proof) plus the cross-checks
     * only the host side can make (the UDN the reference found is THIS
     * device's UDN — not some other MediaServer in the netns).
     */
    @Test
    void testReferenceControlPointDiscoversAndBrowses() throws Exception {
        var deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(VERDICT_BUDGET_MS);
        var verdict = "";
        while (System.nanoTime() < deadline) {
            if (Files.exists(RESULTS_FILE)) {
                var text = Files.readString(RESULTS_FILE);
                if (text.startsWith("OK") || text.startsWith("FAIL")) {
                    verdict = text;
                    break;
                }
            }
            Thread.sleep(2000);
        }
        assertThat(verdict)
                .as("the reference CP's verdict within 240 s (its 180 s "
                        + "discovery deadline starts at compose up)")
                .isNotEmpty();
        assertThat(verdict)
                .as("the reference CP's verdict (the full file is the "
                        + "diagnostic — its SCPD-validated pins are the "
                        + "wire proof)")
                .startsWith("OK");
        // Cross-check: the reference found THIS device (not another
        // MediaServer in the netns) — the UDN matches the in-process
        // device exactly.
        assertThat(verdict).contains("UDN=" + device.getUdn());
        assertThat(verdict).contains("LOCATION=http://127.0.0.1:");
        assertThat(verdict).contains("CONTAINER_ITEMS=2");
        assertThat(verdict).contains("LegoFlow Interop Audio");
        assertThat(verdict).contains("LegoFlow Interop Video");
        assertThat(verdict).contains("MEDIA_BYTES=131072");
        assertThat(verdict).contains("PROTOCOL_INFO=http-get");
    }
}
