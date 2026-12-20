package ssg.legoflow.upnp.controlpoint;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import ssg.legoflow.upnp.ssdp.SsdpEvent;
import ssg.legoflow.upnp.ssdp.SsdpMessage;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit coverage of the failed-device negative-cache retry backoff
 * (CI 135085157416): a transient description-fetch failure must NOT park
 * the UDN in the negative cache for the whole run — the periodic re-scan
 * is a pure searchAll and never clears the cache, so one failure (a
 * whole-machine stall outlasting the 5 s fetch timeout) used to make the
 * device unregistrable forever. The backoff suppresses a re-fetch storm
 * against a genuinely dead device (every 5 s re-announce / 10 s re-scan),
 * then the next SSDP event retries and registers; a manual
 * {@link ControlPoint#refresh()} lifts the backoff immediately.
 *
 * <p>Sibling guard: the IN-FLIGHT fetch claim (CI 136301938294) — the
 * pre-fix claim was an unbounded marker (a Set, cleared only in the
 * fetch's finally), so one description fetch stalled in
 * {@code httpClient.send} held the UDN at the guard for the whole run:
 * every re-announce and re-scan event early-returned and the 90 s
 * discovery latch starved with both transport legs alive. A FRESH claim
 * must still suppress the duplicate event (no fetch storm); a claim OLDER
 * than the staleness window belongs to a stalled fetch and must be
 * reclaimed — both arms are pinned below.
 *
 * <p>Sibling guard: the EXPLICIT drive seam (CI 136766760707) — the L3 E2E
 * starved with both transport legs alive (40 rig SSDP events, one fetch
 * attempt, no registration) behind a background fetch parked under load;
 * no event cadence outwaits a parked chain. {@code refetchDevice} is the
 * recovery (the UI retry for the Unrecognized category): it re-stamps over
 * a HELD in-flight claim — fresh or stale — and fetches synchronously on
 * the calling thread; the stamp protocol keeps the superseded fetch's
 * finally from removing the new claim, and a late failure of the
 * superseded fetch must not leave a stale Unrecognized record for a
 * registered device. Pinned below.
 *
 * <p>Drives {@link ControlPoint#handleSsdpEvent} directly (the
 * package-private test-injection seam — no real multicast needed); the
 * description fetch runs over loopback HTTP against a dead port (failure),
 * a self-started {@link HttpServer} (success), or a holding {@link HttpServer}
 * (a controlled in-flight window for the claim pins).
 */
@Timeout(60)
class ControlPointFailedRetryTest {

    private final String id = UUID.randomUUID().toString();
    private final String udn = "uuid:failed-retry-" + id;
    private final String usn = udn + "::urn:schemas-upnp-org:device:MediaServer:1";

    private ControlPoint cp;
    private final List<HttpServer> servers = new ArrayList<>();

    @AfterEach
    void tearDown() {
        if (cp != null) {
            cp.close();
            cp = null;
        }
        for (var s : servers) {
            s.stop(0);
        }
        servers.clear();
    }

    /** A ControlPoint whose failed-fetch retry backoff is the given value. */
    private static ControlPoint cpWithBackoff(Duration backoff) {
        return new ControlPoint() {
            @Override
            Duration failedRetryAfter() {
                return backoff;
            }
        };
    }

    /**
     * A ControlPoint whose pending-claim staleness window and failed-fetch
     * retry backoff are the given values (the backoff zeroed, so the
     * claim pins cannot be confounded with the cooling-down guard).
     */
    private static ControlPoint cpWithSeams(Duration staleWindow, Duration backoff) {
        return new ControlPoint() {
            @Override
            Duration pendingStaleAfter() {
                return staleWindow;
            }

            @Override
            Duration failedRetryAfter() {
                return backoff;
            }
        };
    }

    @Test
    void failedFetchIsNotRetriedDuringBackoff() throws Exception {
        cp = cpWithBackoff(Duration.ofSeconds(60));
        cp.getMessageLog().setEnabled(true);
        var dead = deadLocation();

        cp.handleSsdpEvent(new SsdpEvent.DeviceDiscovered(null, usn, dead));
        awaitFailedRecord();
        assertThat(cp.getFailedDevices()).hasSize(1);

        // The re-announce cadence: the same USN arrives again and again —
        // inside the backoff every one of them must be a no-op (no second
        // fetch attempt against the dead port).
        cp.handleSsdpEvent(new SsdpEvent.DeviceDiscovered(null, usn, dead));
        cp.handleSsdpEvent(new SsdpEvent.DeviceDiscovered(null, usn, dead));
        assertThat(fetchAttempts())
                .as("inside the backoff the negative cache must suppress the re-fetch")
                .isEqualTo(1);
        assertThat(cp.getFailedDevices())
                .as("the failure record stays (the UI's Unrecognized category)")
                .hasSize(1);
    }

    @Test
    void afterBackoffElapsesTheNextEventRetriesAndRegisters() throws Exception {
        cp = cpWithBackoff(Duration.ZERO); // backoff already elapsed
        cp.getMessageLog().setEnabled(true);

        cp.handleSsdpEvent(new SsdpEvent.DeviceDiscovered(null, usn, deadLocation()));
        awaitFailedRecord();
        assertThat(fetchAttempts()).isEqualTo(1);

        // The device is back (the stall window passed): the next event for
        // the same UDN must retry the fetch and register it.
        var live = startDescriptionServer();
        cp.handleSsdpEvent(new SsdpEvent.DeviceDiscovered(null, usn, live));
        awaitRegistered();
        assertThat(fetchAttempts()).isEqualTo(2);
        assertThat(cp.getFailedDevices())
                .as("a successful retry clears the failure record")
                .isEmpty();
    }

    @Test
    void refreshLiftsTheBackoffImmediately() throws Exception {
        cp = cpWithBackoff(Duration.ofSeconds(60));
        cp.getMessageLog().setEnabled(true);

        cp.handleSsdpEvent(new SsdpEvent.DeviceDiscovered(null, usn, deadLocation()));
        awaitFailedRecord();

        cp.refresh(); // clears failed + pending (no interface: no M-SEARCH leg)
        assertThat(cp.getFailedDevices()).isEmpty();

        var live = startDescriptionServer();
        cp.handleSsdpEvent(new SsdpEvent.DeviceDiscovered(null, usn, live));
        awaitRegistered();
        assertThat(fetchAttempts()).isEqualTo(2);
    }

    /**
     * CI 136301938294 — the fresh arm: a description fetch still in flight
     * (its claim inside the staleness window) must suppress a duplicate
     * SSDP event for the same UDN — no second fetch while the first is
     * live. The claim is set synchronously by the SearchResponse dispatch
     * (unlike DeviceDiscovered, which claims on a virtual thread), so the
     * moment {@code handleSsdpEvent} returns the claim is held and the
     * suppression decision is made on this thread.
     */
    @Test
    void freshPendingClaimSuppressesConcurrentEvents() throws Exception {
        cp = cpWithSeams(Duration.ofSeconds(10), Duration.ZERO);
        cp.getMessageLog().setEnabled(true);
        var slow = startHoldingServer(Duration.ofSeconds(2));

        cp.handleSsdpEvent(searchResponse(slow));
        awaitAttempts(1); // fetch A in flight (its 2 s hold, inside the 5 s HTTP_TIMEOUT)

        // The claim is fresh (10 s window) — the duplicate must be a no-op.
        cp.handleSsdpEvent(searchResponse(slow));
        assertThat(fetchAttempts())
                .as("a fresh in-flight claim must suppress the duplicate event")
                .isEqualTo(1);

        // Fetch A fails (500) and its finally releases the claim — the next
        // event fetches again.
        awaitFailedRecord();
        cp.handleSsdpEvent(searchResponse(slow));
        awaitAttempts(2);
    }

    /**
     * CI 136301938294 — the stale arm (the pre-fix bug): a claim OLDER than
     * the staleness window belongs to a fetch stalled beyond its expected
     * duration — the next SSDP event must RECLAIM the UDN (start a new
     * fetch) instead of being parked behind the dead claim for the whole
     * run. The holding server keeps fetch A in flight (2 s) while the
     * shrunken 300 ms window elapses, so the reclaim is observable
     * deterministically without waiting for a real stall; the guaranteed
     * elapse budget is a lower-bound sleep that only favors the staleness
     * condition (overshoot makes the claim older, never younger).
     */
    @Test
    void stalePendingClaimIsReclaimedByTheNextEvent() throws Exception {
        cp = cpWithSeams(Duration.ofMillis(300), Duration.ZERO);
        cp.getMessageLog().setEnabled(true);
        var slow = startHoldingServer(Duration.ofSeconds(2));

        cp.handleSsdpEvent(searchResponse(slow));
        awaitAttempts(1);

        // A guaranteed elapse beyond the 300 ms window — fetch A is still
        // in flight (its 2 s hold), so only the reclaim can start fetch B.
        sleepQuietly(500);

        cp.handleSsdpEvent(searchResponse(slow));
        awaitAttempts(2);
        assertThat(fetchAttempts())
                .as("a stale claim must be reclaimed — the duplicate event starts a fetch")
                .isEqualTo(2);
    }

    /**
     * CI 136766760707 — the drive seam: a background fetch parked in
     * flight (its claim FRESH — the 10 s window — so an SSDP event is
     * SUPPRESSED at the guard and the event path cannot rescue) must not
     * hold the UDN when an explicit action drives the fetch:
     * {@code refetchDevice} re-stamps over the held claim and registers
     * synchronously on the calling thread against the live host. The
     * superseded fetch (fetch A) answers 500 after its hold; its finally
     * removes only its own stamp, so the registration stands.
     */
    @Test
    void explicitRefetchRescuesAParkedInFlightFetch() throws Exception {
        cp = cpWithSeams(Duration.ofSeconds(10), Duration.ZERO);
        cp.getMessageLog().setEnabled(true);
        var stalled = startHoldingServer(Duration.ofSeconds(2));

        cp.handleSsdpEvent(searchResponse(stalled));
        awaitAttempts(1); // fetch A in flight, its claim FRESH (10 s window)

        // The duplicate SSDP event is suppressed at the fresh claim — the
        // event path alone cannot rescue (the parking the L3 starved on).
        cp.handleSsdpEvent(searchResponse(stalled));
        assertThat(fetchAttempts())
                .as("a fresh in-flight claim must suppress the duplicate event")
                .isEqualTo(1);

        // The explicit drive re-stamps over the held claim and fetches
        // synchronously against the now-live host.
        var live = startDescriptionServer();
        cp.refetchDevice(udn, live);

        awaitRegistered();
        assertThat(fetchAttempts())
                .as("the explicit drive started its own fetch")
                .isEqualTo(2);
        assertThat(cp.getMessageLog().getEntries().stream()
                .anyMatch(e -> e.summary().equals("Fetch claim (explicit, re-stamped): " + udn)))
                .as("the re-stamp checkpoint landed in the trail")
                .isTrue();
    }

    /**
     * The rescue interleaving's tail: the superseded background fetch's
     * failure (500 after the hold) lands AFTER the explicit refetch
     * registered the UDN — it must not leave a stale Unrecognized record
     * for a registered device. The "Fetch failed" trail entry marks the
     * superseded fetch's completion (it lands unconditionally); the
     * record itself is refused once the UDN is cached.
     */
    @Test
    void lateFailureOfASupersededFetchDoesNotRecordAfterRegistration() throws Exception {
        cp = cpWithSeams(Duration.ofSeconds(10), Duration.ZERO);
        cp.getMessageLog().setEnabled(true);
        var stalled = startHoldingServer(Duration.ofSeconds(2));

        cp.handleSsdpEvent(searchResponse(stalled));
        awaitAttempts(1); // fetch A held for 2 s, then 500

        var live = startDescriptionServer();
        cp.refetchDevice(udn, live); // registers at ~100 ms
        awaitRegistered();

        // Fetch A's failure lands ~2 s in (after the registration) — wait
        // for its trail entry, then assert the record was refused.
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (cp.getMessageLog().getEntries().stream()
                .noneMatch(e -> e.summary().startsWith("Fetch failed: " + udn))) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("the superseded fetch's failure never landed");
            }
            sleepQuietly(25);
        }
        assertThat(cp.getFailedDevices())
                .as("a late failure must not record a registered UDN")
                .isEmpty();
        awaitRegistered(); // still registered after the late failure
    }

    /**
     * The checkpoint trail the L3 starve diagnostic reads: a successful
     * fetch driven through the event seam leaves the UDN-scoped
     * claim → GET → registered checkpoints in the message log, in order
     * (the pre-fix "GET description" summary was location-only — the
     * E2E's fetch count was LAN-wide and could not be attributed to the
     * rig, CI 136766760707).
     */
    @Test
    void checkpointTrailLandsInMessageLog() throws Exception {
        cp = cpWithBackoff(Duration.ZERO);
        cp.getMessageLog().setEnabled(true);
        var live = startDescriptionServer();

        cp.handleSsdpEvent(new SsdpEvent.DeviceDiscovered(null, usn, live));
        awaitRegistered();

        var summaries = cp.getMessageLog().getEntries().stream()
                .map(UpnpMessageLog.LogEntry::summary)
                .toList();
        var claim = summaries.indexOf("Fetch claim: " + udn);
        var get = summaries.indexOf("GET description: " + udn + " @ " + live);
        var registered = summaries.indexOf("Device registered: " + udn);
        assertThat(claim).as("the claim checkpoint (UDN-scoped)").isNotNegative();
        assertThat(get).as("the fetch checkpoint is UDN-scoped (the blind-spot fix)").isNotNegative();
        assertThat(registered).as("the registration checkpoint").isNotNegative();
        assertThat(claim).as("trail order: claim → fetch → registered")
                .isLessThan(get).isLessThan(registered);
    }

    /**
     * A loopback location whose port is closed (the probe is closed
     * immediately — the same dead-port pattern as
     * {@code ControlPointSsdpE2ETest.fetchFailureIsRecordedAndRefreshClearsIt}):
     * the fetch fails fast, whatever lands in the negative cache.
     */
    private String deadLocation() {
        try (var probe = new ServerSocket(0)) {
            return "http://127.0.0.1:" + probe.getLocalPort() + "/description.xml";
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private String startDescriptionServer() throws IOException {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            var bytes = description().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/xml; charset=\"UTF-8\"");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
        servers.add(server);
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/description.xml";
    }

    /**
     * A self-started description server that HOLDS each request for the
     * given duration before answering 500 — the description fetch stays
     * in flight for a controlled window (always inside the 5 s
     * HTTP_TIMEOUT), so a test can observe the pending-claim guard's
     * lifecycle deterministically (fresh → suppress, stale → reclaim).
     */
    private String startHoldingServer(Duration hold) throws IOException {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            sleepQuietly(hold.toMillis());
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
        });
        server.start();
        servers.add(server);
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/description.xml";
    }

    /** An M-SEARCH 200 OK response for the rig USN @ the given location. */
    private SsdpEvent.SearchResponse searchResponse(String location) {
        var msg = SsdpMessage.searchResponse(location, "upnp:rootdevice", usn,
                "Rig/1.0 UPnP/1.0", 1801);
        return new SsdpEvent.SearchResponse(msg);
    }

    private String description() {
        return """
                <?xml version="1.0"?>
                <root xmlns="urn:schemas-upnp-org:device-1-0">
                <specVersion><major>1</major><minor>0</minor></specVersion>
                <device>
                <deviceType>urn:schemas-upnp-org:device:MediaServer:1</deviceType>
                <friendlyName>Rig Server</friendlyName>
                <manufacturer>Rig</manufacturer>
                <modelName>Rig</modelName>
                <UDN>%s</UDN>
                <serviceList>
                <service>
                <serviceType>urn:schemas-upnp-org:service:ContentDirectory:1</serviceType>
                <serviceId>urn:upnp-org:serviceId:ContentDirectory</serviceId>
                <SCPDURL>/s.xml</SCPDURL>
                <controlURL>cd/control</controlURL>
                <eventSubURL>cd/event</eventSubURL>
                </service>
                </serviceList>
                </device>
                </root>
                """.formatted(udn);
    }

    /** The description fetches the CP attempted (its outgoing HTTP log). */
    private long fetchAttempts() {
        return cp.getMessageLog().getEntries().stream()
                .filter(e -> e.summary().startsWith("GET description"))
                .count();
    }

    private void awaitAttempts(long n) {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (fetchAttempts() < n) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("the " + n + "th description fetch did not start (attempts: "
                        + fetchAttempts() + ")");
            }
            sleepQuietly(25);
        }
    }

    private void awaitFailedRecord() {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (cp.getFailedDevices().isEmpty()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("the failed-device record did not appear");
            }
            sleepQuietly(25);
        }
    }

    private void awaitRegistered() {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (cp.getDevices().stream().noneMatch(d -> d.getUdn().equals(udn))) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("the device did not register: " + cp.getDevices());
            }
            sleepQuietly(25);
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted while waiting", e);
        }
    }
}
