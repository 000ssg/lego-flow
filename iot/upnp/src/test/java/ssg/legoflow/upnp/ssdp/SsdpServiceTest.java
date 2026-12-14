package ssg.legoflow.upnp.ssdp;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;
class SsdpServiceTest {

    private SsdpService service;

    @BeforeEach
    void setUp() throws Exception {
        var networkInterface = java.net.NetworkInterface.getByIndex(1);
        if (networkInterface == null) {
            var interfaces = java.net.NetworkInterface.getNetworkInterfaces();
            while (interfaces.hasMoreElements()) {
                var ni = interfaces.nextElement();
                if (ni.isUp() && ni.supportsMulticast() && !ni.isLoopback()) {
                    networkInterface = ni;
                    break;
                }
            }
        }
        if (networkInterface == null) {
            networkInterface = java.net.NetworkInterface.getByIndex(1);
        }
        // Use the package-private constructor to avoid binding to the real multicast port
        var channel = java.nio.channels.DatagramChannel.open(java.net.StandardProtocolFamily.INET);
        channel.setOption(java.net.StandardSocketOptions.SO_REUSEADDR, true);
        channel.bind(new InetSocketAddress(0));
        service = new SsdpService(channel, networkInterface);
    }

    @AfterEach
    void tearDown() throws Exception {
        service.close();
    }

    @Test
    void shouldStartAndStop() {
        // Given: a fresh service

        // When: starting
        service.start();

        // Then: service is running
        assertThat(service.isRunning()).isTrue();

        // When: stopping
        service.stop();

        // Then: service is stopped
        assertThat(service.isRunning()).isFalse();
    }

    @Test
    void shouldNotifyListenerOnAliveMessage() throws Exception {
        // Given: a listener is registered
        var events = Collections.synchronizedList(new ArrayList<SsdpEvent>());
        var latch = new CountDownLatch(1);
        service.addListener(event -> {
            events.add(event);
            latch.countDown();
        });

        // When: processing an alive message
        var message = SsdpMessage.alive(
                "http://192.168.1.100:8080/desc.xml",
                "upnp:rootdevice",
                "uuid:device-1::upnp:rootdevice",
                "Server/1.0", 1800
        );
        service.processMessage(message);

        // Then: listener receives a DeviceDiscovered event
        assertThat(latch.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(events).hasSize(1);
        assertThat(events.getFirst()).isInstanceOf(SsdpEvent.DeviceDiscovered.class);
        var discovered = (SsdpEvent.DeviceDiscovered) events.getFirst();
        assertThat(discovered.usn()).isEqualTo("uuid:device-1::upnp:rootdevice");
        assertThat(discovered.location()).isEqualTo("http://192.168.1.100:8080/desc.xml");
    }

    @Test
    void shouldNotifyListenerOnByebyeMessage() throws Exception {
        // Given: a device is cached and a listener is registered
        var aliveMsg = SsdpMessage.alive(
                "http://192.168.1.100:8080/desc.xml", "upnp:rootdevice",
                "uuid:device-1::upnp:rootdevice", "Server/1.0", 1800
        );
        service.processMessage(aliveMsg);

        var events = Collections.synchronizedList(new ArrayList<SsdpEvent>());
        var latch = new CountDownLatch(1);
        service.addListener(event -> {
            if (event instanceof SsdpEvent.DeviceLost) {
                events.add(event);
                latch.countDown();
            }
        });

        // When: processing a byebye message
        var byebye = SsdpMessage.byebye("upnp:rootdevice", "uuid:device-1::upnp:rootdevice");
        service.processMessage(byebye);

        // Then: listener receives a DeviceLost event
        assertThat(latch.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(events).hasSize(1);
        var lost = (SsdpEvent.DeviceLost) events.getFirst();
        assertThat(lost.usn()).isEqualTo("uuid:device-1::upnp:rootdevice");
    }

    @Test
    void shouldCacheDeviceOnAlive() {
        // Given: no devices in cache

        // When: processing an alive message
        var message = SsdpMessage.alive(
                "http://192.168.1.100:8080/desc.xml", "upnp:rootdevice",
                "uuid:device-1::upnp:rootdevice", "Server/1.0", 1800
        );
        service.processMessage(message);

        // Then: device is in the cache
        var cache = service.getDeviceCache();
        assertThat(cache).containsKey("uuid:device-1::upnp:rootdevice");
        assertThat(cache.get("uuid:device-1::upnp:rootdevice").location())
                .isEqualTo("http://192.168.1.100:8080/desc.xml");
    }

    @Test
    void shouldRemoveDeviceFromCacheOnByebye() {
        // Given: a device is in the cache
        var message = SsdpMessage.alive(
                "http://192.168.1.100:8080/desc.xml", "upnp:rootdevice",
                "uuid:device-1::upnp:rootdevice", "Server/1.0", 1800
        );
        service.processMessage(message);
        assertThat(service.getDeviceCache()).isNotEmpty();

        // When: processing byebye
        var byebye = SsdpMessage.byebye("upnp:rootdevice", "uuid:device-1::upnp:rootdevice");
        service.processMessage(byebye);

        // Then: device is removed from cache
        assertThat(service.getDeviceCache()).doesNotContainKey("uuid:device-1::upnp:rootdevice");
    }

    @Test
    void shouldCacheDeviceWithCorrectExpiry() {
        // Given/When: processing an alive with max-age=60
        var message = SsdpMessage.alive(
                "http://host/desc.xml", "upnp:rootdevice",
                "uuid:dev-1::upnp:rootdevice", "Server/1.0", 60
        );
        service.processMessage(message);

        // Then: expiry is approximately 60 seconds from now
        var cached = service.getDeviceCache().get("uuid:dev-1::upnp:rootdevice");
        assertThat(cached).isNotNull();
        assertThat(cached.expiresAt()).isAfter(Instant.now().plusSeconds(50));
        assertThat(cached.expiresAt()).isBefore(Instant.now().plusSeconds(70));
    }

    @Test
    void shouldHandleSearchResponse() throws Exception {
        // Given: a listener registered
        var events = Collections.synchronizedList(new ArrayList<SsdpEvent>());
        var latch = new CountDownLatch(1);
        service.addListener(event -> {
            events.add(event);
            latch.countDown();
        });

        // When: processing a search response
        var response = SsdpMessage.searchResponse(
                "http://192.168.1.50:9000/desc.xml", "upnp:rootdevice",
                "uuid:dev-2::upnp:rootdevice", "Server/1.0", 900
        );
        service.processMessage(response);

        // Then: listener receives SearchResponse event
        assertThat(latch.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(events.getFirst()).isInstanceOf(SsdpEvent.SearchResponse.class);
    }

    @Test
    void shouldNotDuplicateEventOnRefresh() {
        // Given: a device already in cache
        var events = Collections.synchronizedList(new ArrayList<SsdpEvent>());
        service.addListener(events::add);

        var message = SsdpMessage.alive(
                "http://host/desc.xml", "upnp:rootdevice",
                "uuid:dev-1::upnp:rootdevice", "Server/1.0", 1800
        );
        service.processMessage(message);
        assertThat(events).hasSize(1);

        // When: processing a second alive for the same device
        service.processMessage(message);

        // Then: no additional DeviceDiscovered event
        assertThat(events).hasSize(1);
    }

    @Test
    void shouldRemoveListenerSuccessfully() throws Exception {
        // Given: a listener
        var events = Collections.synchronizedList(new ArrayList<SsdpEvent>());
        SsdpListener listener = events::add;
        service.addListener(listener);

        // When: removing the listener and processing a message
        service.removeListener(listener);
        var message = SsdpMessage.alive(
                "http://host/desc.xml", "upnp:rootdevice",
                "uuid:dev-1::upnp:rootdevice", "Server/1.0", 1800
        );
        service.processMessage(message);

        // Then: listener receives no events
        Thread.sleep(100);
        assertThat(events).isEmpty();
    }

    @Test
    void shouldHandleMultipleDevicesInCache() {
        // Given/When: processing alive messages for three devices
        for (int i = 1; i <= 3; i++) {
            var message = SsdpMessage.alive(
                    "http://host" + i + "/desc.xml", "upnp:rootdevice",
                    "uuid:dev-" + i + "::upnp:rootdevice", "Server/1.0", 1800
            );
            service.processMessage(message);
        }

        // Then: all three devices are in cache
        assertThat(service.getDeviceCache()).hasSize(3);
        assertThat(service.getDeviceCache()).containsKeys(
                "uuid:dev-1::upnp:rootdevice",
                "uuid:dev-2::upnp:rootdevice",
                "uuid:dev-3::upnp:rootdevice"
        );
    }

    /**
     * The managed (service-branch) core (enforce_dpdf Phase 15): no
     * self-owned channel — the branch drives the datagrams; the core
     * exposes the sink seam, the maintenance half of start(), and the
     * M-SEARCH 200 OK response (UDA §1.5.2).
     */
    @org.junit.jupiter.api.Nested
    class ManagedCore {

        private static java.net.NetworkInterface iface() throws java.net.SocketException {
            var ni = java.net.NetworkInterface.getByIndex(1);
            assertThat(ni).as("default interface").isNotNull();
            return ni;
        }

        private SsdpService newCore() throws java.net.SocketException {
            return SsdpService.forManagedChannel(iface());
        }

        private record Sent(String payload, java.net.SocketAddress to) {}

        private java.util.List<Sent> captureSink(SsdpService core) {
            var sends = Collections.synchronizedList(new ArrayList<Sent>());
            core.setSendSink((data, to) -> sends.add(new Sent(
                    java.nio.charset.StandardCharsets.UTF_8.decode(data).toString(), to)));
            return sends;
        }

        private SsdpMessage searchFrom(String st, InetSocketAddress from) {
            return SsdpMessage.parse(SsdpMessage.search(st, 1).serialize(), from);
        }

        private SsdpService.DeviceIdentity identity(String nt, String usn) {
            return new SsdpService.DeviceIdentity(
                    "http://192.168.1.50:8080/desc.xml", nt, usn, "LegoFlow/0.2", 1800);
        }

        @Test
        void managedStartIsRefused() throws Exception {
            var core = newCore();
            assertThatThrownBy(core::start)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("service-branch");
            core.close();
        }

        @Test
        void startMaintenanceIsTheManagedHalfOfStart() throws Exception {
            var core = newCore();
            assertThat(core.isRunning()).isFalse();
            core.startMaintenance();
            assertThat(core.isRunning()).isTrue();
            // The CAS makes a second call a no-op.
            core.startMaintenance();
            assertThat(core.isRunning()).isTrue();
            core.close();
            assertThat(core.isRunning()).isFalse();
        }

        @Test
        void setSendSinkRequiresNonNull() throws Exception {
            var core = newCore();
            assertThatThrownBy(() -> core.setSendSink(null))
                    .isInstanceOf(NullPointerException.class);
            core.close();
        }

        @Test
        void sendMessageBeforeSinkIsRefused() throws Exception {
            var core = newCore();
            assertThatThrownBy(() -> core.sendMessage(
                    SsdpMessage.alive("http://h/desc.xml", "upnp:rootdevice", "u", "s", 10),
                    SsdpConstants.getMulticastSocketAddress()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("sink");
            core.close();
        }

        @Test
        void searchGets200OkToRequestSource() throws Exception {
            var core = newCore();
            var sends = captureSink(core);
            core.registerDevice(identity("upnp:rootdevice", "uuid:e2e::upnp:rootdevice"));

            var from = new InetSocketAddress("192.168.5.7", 54321);
            core.processMessage(searchFrom("upnp:rootdevice", from));

            assertThat(sends).hasSize(1);
            assertThat(sends.getFirst().to()).isEqualTo(from);
            assertThat(sends.getFirst().payload()).contains("200 OK");
            assertThat(sends.getFirst().payload()).contains("uuid:e2e::upnp:rootdevice");
            core.close();
        }

        @Test
        void registeredIdentityReadvertisesEarly() throws Exception {
            // The initial advertise is fire-and-forget: a registered
            // identity must re-advertise within the first seconds (per-
            // datagram multicast loss is normal — one dropped datagram
            // must not leave the device undiscoverable), then settle into
            // the max-age/2 cadence. Poll the recording sink on the 30 s
            // scale (the tick itself is 5 s; the budget outlasts stalls).
            var core = newCore();
            var sends = captureSink(core);
            core.registerDevice(identity("upnp:rootdevice", "uuid:refresh::upnp:rootdevice"));

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (sends.isEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(50);
            }
            assertThat(sends)
                    .as("an early re-advertisement within the first seconds")
                    .extracting(Sent::payload)
                    .anySatisfy(payload -> {
                        assertThat(payload).contains("NOTIFY");
                        assertThat(payload).contains("uuid:refresh::upnp:rootdevice");
                    });
            core.close();
        }

        @Test
        @Timeout(90)
        void reRegisteringAnIdentityReplacesTheRefreshTask() throws Exception {
            // Re-registering the same USN must REPLACE the refresh timer
            // (the predecessor is cancelled) and start a fresh early
            // re-advertisement cycle — not stack a second timer on top.
            // The second registration carries a shorter max-age so the
            // replacement is observable: its early tick arrives a few
            // seconds after the re-registration.
            var core = newCore();
            var sends = captureSink(core);
            var usn = "uuid:replace::upnp:rootdevice";
            core.registerDevice(new SsdpService.DeviceIdentity(
                    "http://192.168.1.50:8080/desc.xml", "upnp:rootdevice", usn,
                    "LegoFlow/0.2", 1800));

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (sends.isEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(50);
            }
            assertThat(sends)
                    .as("first registration's early re-advertisement")
                    .isNotEmpty();
            int afterFirst = sends.size();

            core.registerDevice(new SsdpService.DeviceIdentity(
                    "http://192.168.1.50:8080/desc.xml", "upnp:rootdevice", usn,
                    "LegoFlow/0.2", 60));

            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (sends.size() <= afterFirst && System.nanoTime() < deadline) {
                Thread.sleep(50);
            }
            assertThat(sends)
                    .as("re-registration reschedules the refresh task")
                    .hasSizeGreaterThan(afterFirst);
            core.close();
        }

        @Test
        void ssdpAllMatchesRegisteredIdentity() throws Exception {
            var core = newCore();
            var sends = captureSink(core);
            core.registerDevice(identity("upnp:rootdevice", "uuid:e2e::upnp:rootdevice"));

            core.processMessage(searchFrom("ssdp:all", new InetSocketAddress("192.168.5.7", 54321)));

            assertThat(sends).hasSize(1);
            core.close();
        }

        @Test
        void usnMatchesRegisteredIdentity() throws Exception {
            var core = newCore();
            var sends = captureSink(core);
            core.registerDevice(identity("upnp:rootdevice", "uuid:e2e::upnp:rootdevice"));

            core.processMessage(searchFrom("uuid:e2e::upnp:rootdevice",
                    new InetSocketAddress("192.168.5.7", 54321)));

            assertThat(sends).hasSize(1);
            core.close();
        }

        @Test
        void unmatchedSearchGetsNoResponse() throws Exception {
            var core = newCore();
            var sends = captureSink(core);
            core.registerDevice(identity("upnp:rootdevice", "uuid:e2e::upnp:rootdevice"));

            core.processMessage(searchFrom("urn:schemas-upnp-org:device:MediaServer:1",
                    new InetSocketAddress("192.168.5.7", 54321)));

            assertThat(sends).isEmpty();
            core.close();
        }

        @Test
        void noRegisteredIdentitiesMeansNoResponse() throws Exception {
            var core = newCore();
            var sends = captureSink(core);

            core.processMessage(searchFrom("ssdp:all", new InetSocketAddress("192.168.5.7", 54321)));

            assertThat(sends).isEmpty();
            core.close();
        }

        @Test
        void closeClearsIdentitiesWithoutChannel() throws Exception {
            var core = newCore();
            core.registerDevice(identity("upnp:rootdevice", "uuid:e2e::upnp:rootdevice"));
            assertThat(core.registeredDevices()).hasSize(1);

            core.close();

            assertThat(core.registeredDevices()).isEmpty();
            assertThat(core.getDeviceCache()).isEmpty();
        }

        @Test
        void unregisterStopsResponses() throws Exception {
            var core = newCore();
            var sends = captureSink(core);
            core.registerDevice(identity("upnp:rootdevice", "uuid:e2e::upnp:rootdevice"));
            core.unregisterDevice("uuid:e2e::upnp:rootdevice");

            core.processMessage(searchFrom("upnp:rootdevice",
                    new InetSocketAddress("192.168.5.7", 54321)));

            assertThat(sends).isEmpty();
            core.close();
        }

        @Test
        void ttlAndInterfaceValidation() {
            assertThatThrownBy(() -> SsdpService.forManagedChannel(null, 4))
                    .isInstanceOf(NullPointerException.class);
            assertThatThrownBy(() -> SsdpService.forManagedChannel(iface(), 0))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> SsdpService.forManagedChannel(iface(), 256))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
