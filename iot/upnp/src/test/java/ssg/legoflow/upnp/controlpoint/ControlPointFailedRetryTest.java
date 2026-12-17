package ssg.legoflow.upnp.controlpoint;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import ssg.legoflow.upnp.ssdp.SsdpEvent;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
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
 * <p>Drives {@link ControlPoint#handleSsdpEvent} directly (the
 * package-private test-injection seam — no real multicast needed); the
 * description fetch runs over loopback HTTP against a dead port (failure)
 * or a self-started {@link HttpServer} (success).
 */
@Timeout(60)
class ControlPointFailedRetryTest {

    private final String id = UUID.randomUUID().toString();
    private final String udn = "uuid:failed-retry-" + id;
    private final String usn = udn + "::urn:schemas-upnp-org:device:MediaServer:1";

    private ControlPoint cp;
    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (cp != null) {
            cp.close();
            cp = null;
        }
        if (server != null) {
            server.stop(0);
            server = null;
        }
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
        this.server = server;
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/description.xml";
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
