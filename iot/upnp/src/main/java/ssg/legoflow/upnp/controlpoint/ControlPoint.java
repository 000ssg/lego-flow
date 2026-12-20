package ssg.legoflow.upnp.controlpoint;

import ssg.legoflow.upnp.device.DeviceDescription;
import ssg.legoflow.upnp.mediarenderer.MediaRendererDevice;
import ssg.legoflow.upnp.mediaserver.MediaServerDevice;
import ssg.legoflow.upnp.ssdp.MultiInterfaceSsdpService;
import ssg.legoflow.upnp.ssdp.SsdpEvent;
import ssg.legoflow.upnp.ssdp.SsdpMessage;
import ssg.legoflow.upnp.ssdp.SsdpService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.net.NetworkInterface;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
/**
 * UPnP Control Point for discovering and controlling devices on the local network.
 *
 * <p>Integrates with {@link SsdpService} to perform real network device discovery
 * via SSDP multicast M-SEARCH and NOTIFY messages. When a device is discovered,
 * the control point fetches its description XML over HTTP, parses it with
 * {@link DeviceDescription#parseXml(String)}, classifies the device by its type URN,
 * and creates the appropriate proxy object ({@link MediaServerProxy},
 * {@link MediaRendererProxy}, or {@link DeviceProxy}).
 *
 * <p>Backward compatibility is preserved: in-process devices registered via
 * {@link #registerLocalServer(MediaServerDevice)} and
 * {@link #registerLocalRenderer(MediaRendererDevice)} continue to work alongside
 * network-discovered devices.
 *
 * <p>Device description fetches run on virtual threads so that the SSDP listener
 * callback is never blocked by HTTP I/O.
 *
 * <p>This class implements {@link AutoCloseable}; calling {@link #close()} stops
 * the control point and releases all resources including the underlying
 * {@link SsdpService} and {@link HttpClient}.
 *
 * @since 0.1.0
 */
public class ControlPoint implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(ControlPoint.class);

    /**
     * Timeout for HTTP GET requests when fetching device description XML.
     */
    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(5);

    private final Map<String, DeviceProxy> deviceCache = new ConcurrentHashMap<>();
    private final Map<String, MediaServerProxy> serverCache = new ConcurrentHashMap<>();
    private final Map<String, MediaRendererProxy> rendererCache = new ConcurrentHashMap<>();
    private final Map<String, FailedDevice> failedDeviceCache = new ConcurrentHashMap<>();
    /**
     * In-flight description-fetch claims: UDN → claim timestamp (epoch ms).
     * The timestamp bounds the claim's lifetime ({@link #pendingStaleAfter()})
     * so a fetch stalled beyond it cannot park the UDN behind a dead claim —
     * the marker is cleared only in the fetch's finally, and a stalled fetch
     * outlives every event cadence by then (CI 136301938294).
     */
    private final Map<String, Long> pendingFetches = new ConcurrentHashMap<>();
    private final List<DeviceListener> listeners = new CopyOnWriteArrayList<>();

    private final List<NetworkInterface> networkInterfaces;
    private final HttpClient httpClient;
    private final UpnpMessageLog messageLog = new UpnpMessageLog();

    private volatile SsdpService ssdpService;
    private volatile MultiInterfaceSsdpService multiSsdpService;
    private volatile boolean running;

    /**
     * Re-scan period. The one-shot M-SEARCH at start and the device's
     * one-shot NOTIFY can each be lost (per-datagram multicast loss is
     * normal) — without a retry on either side, a single lost datagram
     * leaves the device undiscoverable.
     * @since 0.2.0
     */
    static final long RESCAN_PERIOD_SECONDS = 10;

    /**
     * Backoff before a UDN whose description fetch FAILED may be fetched
     * again from a subsequent SSDP event (NOTIFY alive / M-SEARCH 200 OK).
     * The negative cache (failedDeviceCache) must suppress a re-fetch
     * storm against a genuinely dead device — every 5 s re-announce and
     * 10 s re-scan would otherwise burn a fetch attempt — but it must not
     * hold a UDN unregistrable for the whole run: the periodic re-scan is
     * deliberately a pure searchAll (a full refresh() would race in-flight
     * fetches) and never clears the cache, so pre-D-38 one transient
     * failure (a whole-machine stall outlasting the 5 s fetch timeout)
     * parked the UDN forever — CI 135085157416: the 90 s discovery latch
     * starved with BOTH transport legs demonstrably alive (NOTIFYs
     * received, M-SEARCH answers logged) yet the device never registered.
     * 30 s (the D-38 scale) bounds the retry storm while self-healing
     * within the E2E 90 s discovery latch.
     * @since 0.2.0
     */
    static final Duration FAILED_RETRY_AFTER = Duration.ofSeconds(30);

    /**
     * Staleness window for an in-flight description-fetch claim
     * (pendingFetches): a claim older than this belongs to a fetch that
     * outlived its expected duration (the 5 s HTTP_TIMEOUT stretched by a
     * whole-machine stall) and the next SSDP event reclaims the UDN.
     * 30 s (the D-38 scale) must outlast a legitimate fetch plus stall
     * headroom, yet stay inside the E2E 90 s discovery latch so a stalled
     * fetch self-heals within the run. CI 136301938294: the unbounded
     * pre-fix marker (a Set, cleared only in the fetch's finally) held the
     * UDN at the guard after one stalled fetch — every re-announce and
     * re-scan event early-returned until the 90 s latch starved with both
     * transport legs alive. The in-flight sibling of the 135085157416
     * negative-cache fix: that bounded the FAILED state, this bounds the
     * IN-FLIGHT state.
     * @since 0.2.0
     */
    static final Duration PENDING_STALE_AFTER = Duration.ofSeconds(30);
    private volatile ScheduledExecutorService rescanScheduler;
    private volatile ScheduledFuture<?> rescanTask;

    /**
     * Creates a new control point without a specific network interface.
     *
     * <p>SSDP discovery will not be available until a network interface is provided
     * via the {@link #ControlPoint(NetworkInterface)} constructor. In-process device
     * registration via {@link #registerLocalServer(MediaServerDevice)} and
     * {@link #registerLocalRenderer(MediaRendererDevice)} still works.
     *
     * @since 0.1.0
     */
    public ControlPoint() {
        this.networkInterfaces = List.of();
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(HTTP_TIMEOUT)
                .executor(Runnable::run)
                .build();
    }

    /**
     * Creates a new control point bound to the specified network interface.
     *
     * <p>On {@link #start()}, an {@link SsdpService} will be created on this
     * interface to discover UPnP devices via multicast SSDP.
     *
     * @param networkInterface the network interface for SSDP multicast communication
     * @throws NullPointerException if {@code networkInterface} is {@code null}
     * @since 0.1.0
     */
    public ControlPoint(NetworkInterface networkInterface) {
        Objects.requireNonNull(networkInterface, "networkInterface must not be null");
        this.networkInterfaces = List.of(networkInterface);
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(HTTP_TIMEOUT)
                .executor(Runnable::run)
                .build();
    }

    /**
     * Creates a new control point that discovers devices on all specified
     * network interfaces simultaneously.
     *
     * <p>On {@link #start()}, an {@link SsdpService} is created per interface.
     * Interfaces that fail to bind (e.g. because a VPN captured the multicast
     * route) are logged and skipped; discovery continues on the remaining ones.
     *
     * @param networkInterfaces the network interfaces for SSDP multicast
     * @throws NullPointerException if {@code networkInterfaces} is {@code null}
     * @since 0.1.0
     */
    public ControlPoint(List<NetworkInterface> networkInterfaces) {
        Objects.requireNonNull(networkInterfaces, "networkInterfaces must not be null");
        this.networkInterfaces = List.copyOf(networkInterfaces);
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(HTTP_TIMEOUT)
                .executor(Runnable::run)
                .build();
    }

    /**
     * Starts the control point: creates and starts the SSDP service (if a network
     * interface was provided), registers the internal SSDP listener, and triggers
     * an initial {@code ssdp:all} M-SEARCH scan.
     *
     * <p>If no network interface was configured, the control point starts in
     * local-only mode where only in-process registered devices are available.
     * If the SSDP service fails to start (e.g., due to network issues), the
     * error is logged and the control point continues in local-only mode.
     *
     * @since 0.1.0
     */
    public void start() {
        if (running) {
            LOG.debug("Control point already running");
            return;
        }
        running = true;

        if (networkInterfaces.isEmpty()) {
            LOG.info("Control point started in local-only mode (no network interface)");
            return;
        }

        if (networkInterfaces.size() == 1) {
            // Single interface — use lightweight SsdpService directly
            var iface = networkInterfaces.getFirst();
            try {
                ssdpService = new SsdpService(iface);
                ssdpService.addListener(this::handleSsdpEvent);
                ssdpService.start();
                ssdpService.searchAll();
                startRescan();
                LOG.info("Control point started with SSDP on interface {}", iface.getName());
            } catch (IOException e) {
                LOG.error("Failed to start SSDP service on interface {}: {}. "
                        + "Network device discovery will not be available. "
                        + "If a VPN is active, multicast may be blocked — "
                        + "try: sudo route add -net 224.0.0.0/4 -interface {}",
                        iface.getName(), e.getMessage(), iface.getName());
                LOG.debug("SSDP service start failure details", e);
            }
        } else {
            // Multiple interfaces — use MultiInterfaceSsdpService
            var multi = new MultiInterfaceSsdpService();
            multi.addListener(this::handleSsdpEvent);
            int added = 0;
            for (var iface : networkInterfaces) {
                try {
                    multi.addInterface(iface);
                    added++;
                    LOG.info("SSDP enabled on interface {}", iface.getName());
                } catch (IOException e) {
                    LOG.warn("Skipping interface {} for SSDP: {}", iface.getName(), e.getMessage());
                }
            }
            if (added > 0) {
                multi.start();
                multi.searchAll();
                multiSsdpService = multi;
                startRescan();
                LOG.info("Control point started with SSDP on {} of {} interfaces",
                        added, networkInterfaces.size());
            } else {
                LOG.error("Failed to start SSDP on any interface. "
                        + "Network device discovery will not be available.");
            }
        }
    }

    /**
     * Stops the control point, closing the SSDP service and clearing all caches.
     *
     * <p>All previously discovered device proxies become stale after this call.
     * Registered {@link DeviceListener}s are retained and will receive events
     * if the control point is restarted.
     *
     * @since 0.1.0
     */
    public void stop() {
        running = false;
        stopRescan();
        closeSsdpService();
        pendingFetches.clear();
        deviceCache.clear();
        serverCache.clear();
        rendererCache.clear();
        failedDeviceCache.clear();
        LOG.info("Control point stopped");
    }

    /**
     * Closes this control point, releasing all resources.
     *
     * <p>Equivalent to calling {@link #stop()}.
     *
     * @since 0.1.0
     */
    @Override
    public void close() {
        stop();
    }

    /**
     * Returns whether the control point is currently running.
     *
     * @return {@code true} if the control point is running
     * @since 0.1.0
     */
    public boolean isRunning() {
        return running;
    }

    /**
     * Triggers a fresh discovery scan by sending an {@code ssdp:all} M-SEARCH
     * request via the underlying SSDP service.
     *
     * <p>For in-process devices, no action is needed as they are already registered.
     * If the SSDP service is not available (no network interface), this method
     * is a no-op.
     *
     * @since 0.1.0
     */
    public void refresh() {
        // Clear failed and pending devices on refresh so they get retried
        failedDeviceCache.clear();
        pendingFetches.clear();
        var service = ssdpService;
        if (service != null && service.isRunning()) {
            service.searchAll();
            LOG.debug("Triggered M-SEARCH refresh");
        }
        var multi = multiSsdpService;
        if (multi != null && multi.isRunning()) {
            multi.searchAll();
            LOG.debug("Triggered M-SEARCH refresh (multi-interface)");
        }
    }

    /**
     * Explicitly re-drives the description fetch for a UDN that has not
     * registered — the user-facing retry for the Unrecognized category
     * ({@link FailedDevice}), and the deterministic rescue for a background
     * fetch parked under load (CI 136766760707: both transport legs alive —
     * 40 rig SSDP events — one fetch attempt, no registration, the 90 s
     * discovery latch starved behind the parked background fetch vthread;
     * no event cadence outwaits a parked chain, an explicit drive is the
     * recovery).
     *
     * <p>Synchronous on the calling thread — the 5 s HTTP_TIMEOUT bounds it
     * (a stalled device host fails fast instead of parking the caller).
     * Refused while the UDN is already registered. A held in-flight claim —
     * fresh or stale — is re-stamped: an explicit action outranks a possibly
     * stalled background fetch AND the failed-fetch backoff (the per-UDN
     * form of {@link #refresh()}'s backoff lift), and the stamp protocol
     * ({@code remove(udn, stamp)}) keeps the old fetch's finally from
     * removing this claim; a double registration is deduped by the device
     * cache.
     *
     * @param udn      the device UDN to fetch ({@code null} = no-op)
     * @param location the LOCATION URL of the device description XML
     *                 ({@code null} = no-op)
     */
    public void refetchDevice(String udn, String location) {
        if (udn == null || location == null || deviceCache.containsKey(udn)) {
            return;
        }
        var now = System.currentTimeMillis();
        var replaced = new boolean[1];
        var stamp = pendingFetches.compute(udn, (k, old) -> {
            replaced[0] = old != null;
            return now;
        });
        if (replaced[0]) {
            messageLog.logIncoming("SSDP", "Fetch claim (explicit, re-stamped): " + udn, null);
        }
        fetchAndRegisterDevice(udn, location, stamp);
    }

    /**
     * Starts the periodic M-SEARCH re-scan. A pure {@code searchAll} on
     * schedule — deliberately NOT {@link #refresh()}, whose cache-clearing
     * would race in-flight description fetches (clearing their pending
     * markers).
     * @since 0.2.0
     */
    private void startRescan() {
        var task = rescanTask;
        if (task != null) {
            task.cancel(false);
        }
        var scheduler = rescanScheduler;
        if (scheduler == null) {
            scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                var t = Thread.ofVirtual().unstarted(r);
                t.setName("controlpoint-rescan");
                return t;
            });
            rescanScheduler = scheduler;
        }
        rescanTask = scheduler.scheduleAtFixedRate(() -> {
            var service = ssdpService;
            if (service != null && service.isRunning()) {
                service.searchAll();
            }
            var multi = multiSsdpService;
            if (multi != null && multi.isRunning()) {
                multi.searchAll();
            }
        }, RESCAN_PERIOD_SECONDS, RESCAN_PERIOD_SECONDS, TimeUnit.SECONDS);
    }

    /** Cancels the periodic re-scan and releases its scheduler. */
    private void stopRescan() {
        var task = rescanTask;
        if (task != null) {
            task.cancel(false);
            rescanTask = null;
        }
        var scheduler = rescanScheduler;
        if (scheduler != null) {
            scheduler.shutdown();
            rescanScheduler = null;
        }
    }

    /**
     * Registers a local media server device for in-process discovery.
     *
     * <p>The device is immediately available via {@link #discoverMediaServers()}
     * and listeners are notified.
     *
     * @param device the media server device to register
     * @throws NullPointerException if {@code device} is {@code null}
     * @since 0.1.0
     */
    public void registerLocalServer(MediaServerDevice device) {
        Objects.requireNonNull(device, "device must not be null");
        var proxy = new MediaServerProxy(device);
        proxy.setMessageLog(messageLog);
        deviceCache.put(device.getUdn(), proxy);
        serverCache.put(device.getUdn(), proxy);
        notifyDeviceAdded(proxy);
    }

    /**
     * Registers a local media renderer device for in-process discovery.
     *
     * <p>The device is immediately available via {@link #discoverMediaRenderers()}
     * and listeners are notified.
     *
     * @param device the media renderer device to register
     * @throws NullPointerException if {@code device} is {@code null}
     * @since 0.1.0
     */
    public void registerLocalRenderer(MediaRendererDevice device) {
        Objects.requireNonNull(device, "device must not be null");
        var proxy = new MediaRendererProxy(device);
        proxy.setMessageLog(messageLog);
        deviceCache.put(device.getUdn(), proxy);
        rendererCache.put(device.getUdn(), proxy);
        notifyDeviceAdded(proxy);
    }

    /**
     * Returns all discovered media servers, including both network-discovered
     * and locally registered devices.
     *
     * @return an unmodifiable list of media server proxies
     * @since 0.1.0
     */
    public List<MediaServerProxy> discoverMediaServers() {
        return Collections.unmodifiableList(new ArrayList<>(serverCache.values()));
    }

    /**
     * Returns all discovered media renderers, including both network-discovered
     * and locally registered devices.
     *
     * @return an unmodifiable list of media renderer proxies
     * @since 0.1.0
     */
    public List<MediaRendererProxy> discoverMediaRenderers() {
        return Collections.unmodifiableList(new ArrayList<>(rendererCache.values()));
    }

    /**
     * Returns all discovered devices of any type, including media servers,
     * media renderers, and generic UPnP devices.
     *
     * @return an unmodifiable list of device proxies
     * @since 0.1.0
     */
    public List<DeviceProxy> getDevices() {
        // Deduplicate: the same proxy may be registered under multiple UDN variants
        // (SSDP-extracted UDN vs description XML UDN)
        var unique = new java.util.LinkedHashSet<>(deviceCache.values());
        return Collections.unmodifiableList(new ArrayList<>(unique));
    }

    /**
     * Returns all devices that failed during discovery or description parsing.
     *
     * <p>These are devices whose SSDP advertisement was received but whose
     * description XML could not be fetched, parsed, or whose registration
     * threw an exception. Each entry contains the error details and, when
     * available, the raw response text for diagnostic purposes.
     *
     * @return an unmodifiable list of failed device records
     * @since 0.1.0
     */
    public List<FailedDevice> getFailedDevices() {
        return Collections.unmodifiableList(new ArrayList<>(failedDeviceCache.values()));
    }

    /**
     * Returns the UPnP message log for diagnostic purposes.
     *
     * <p>The log is disabled by default. Call {@code getMessageLog().setEnabled(true)}
     * to start capturing SSDP, SOAP, and HTTP description messages.
     *
     * @return the message log
     * @since 0.1.0
     */
    public UpnpMessageLog getMessageLog() {
        return messageLog;
    }

    /**
     * A record representing a device that failed during discovery or registration.
     *
     * @param udn          the extracted UDN (may be approximate if parsing failed)
     * @param location     the SSDP LOCATION URL
     * @param errorMessage a human-readable error description
     * @param responseText the raw HTTP response body (description XML), or {@code null}
     *                     if the HTTP fetch itself failed
     * @param timestamp    when the failure occurred (epoch millis)
     * @since 0.1.0
     */
    public record FailedDevice(String udn, String location, String errorMessage,
                                String responseText, long timestamp) {
    }

    /**
     * Adds a device discovery listener that will be notified when devices
     * are added or removed.
     *
     * @param listener the listener to add
     * @throws NullPointerException if {@code listener} is {@code null}
     * @since 0.1.0
     */
    public void addDeviceListener(DeviceListener listener) {
        Objects.requireNonNull(listener, "listener must not be null");
        listeners.add(listener);
    }

    /**
     * Removes a previously added device discovery listener.
     *
     * @param listener the listener to remove
     * @since 0.1.0
     */
    public void removeDeviceListener(DeviceListener listener) {
        listeners.remove(listener);
    }

    /**
     * Removes a device from all caches by its UDN and notifies listeners.
     *
     * <p>Used internally when an SSDP bye-bye is received or a device's cache
     * entry expires. Can also be called externally to force-remove a device.
     *
     * @param udn the Unique Device Name of the device to remove
     * @since 0.1.0
     */
    public void removeDevice(String udn) {
        var removed = deviceCache.remove(udn);
        serverCache.remove(udn);
        rendererCache.remove(udn);
        if (removed != null) {
            // Also remove any alias entries pointing to the same proxy object.
            // This handles the case where SSDP-extracted UDN differs from description UDN
            // and the proxy was registered under both keys.
            deviceCache.entrySet().removeIf(e -> e.getValue() == removed);
            serverCache.entrySet().removeIf(e -> e.getValue() == removed);
            rendererCache.entrySet().removeIf(e -> e.getValue() == removed);
            notifyDeviceRemoved(removed);
        }
    }

    // -----------------------------------------------------------------------
    // SSDP event handling
    // -----------------------------------------------------------------------

    /**
     * Handles an SSDP event from the underlying {@link SsdpService}.
     *
     * <p>Device description fetches are dispatched to virtual threads so that
     * this callback returns immediately without blocking the SSDP receiver.
     *
     * <p>Package-private: the unit tests drive the event pipeline directly
     * (test-injection seam; the E2E suites exercise the real multicast path).
     *
     * @param event the SSDP event to process
     */
    void handleSsdpEvent(SsdpEvent event) {
        switch (event) {
            case SsdpEvent.DeviceDiscovered discovered -> {
                messageLog.logIncoming("SSDP", "NOTIFY alive: " + discovered.usn(),
                        "USN: " + discovered.usn() + "\nLOCATION: " + discovered.location());
                Thread.ofVirtual()
                        .name("cp-fetch-", 0)
                        .start(() -> handleDeviceDiscovered(
                                discovered.usn(), discovered.location()));
            }

            case SsdpEvent.DeviceLost lost -> {
                messageLog.logIncoming("SSDP", "NOTIFY byebye: " + lost.usn(), null);
                handleDeviceLost(lost.usn());
            }

            case SsdpEvent.SearchResponse response -> {
                var msg = response.message();
                messageLog.logIncoming("SSDP", "M-SEARCH response: "
                        + msg.usn().orElse("?") + " @ " + msg.location().orElse("?"), null);
                handleSearchResponse(msg);
            }

            case SsdpEvent.SearchReceived received -> {
                // Another control point is searching — a control point is
                // not a device, so there is nothing to answer (a core with
                // registered device identities would already have answered
                // in processMessage before this event was fired).
                messageLog.logIncoming("SSDP", "M-SEARCH (ST="
                        + received.message().searchTarget().orElse("?")
                        + ") from " + received.message().source(), null);
            }
        }
    }

    /**
     * Handles an SSDP DeviceDiscovered event by fetching the device description
     * and creating the appropriate proxy.
     *
     * @param usn      the unique service name from the SSDP message
     * @param location the LOCATION URL pointing to the device description XML
     */
    private void handleDeviceDiscovered(String usn, String location) {
        var udn = extractUdn(usn);
        if (udn == null) {
            LOG.debug("Could not extract UDN from USN: {}", usn);
            return;
        }

        // Claim the UDN for a fetch — refused when cached, inside the
        // failed-fetch backoff, or behind a fresh in-flight claim (see claimFetch)
        var stamp = claimFetch(udn);
        if (stamp == null) {
            LOG.trace("Device already cached or fetch in progress: UDN={}", udn);
            return;
        }

        fetchAndRegisterDevice(udn, location, stamp);
    }

    /**
     * Handles an SSDP SearchResponse by extracting USN/location from the message
     * and fetching the device description on a virtual thread.
     *
     * @param message the SSDP search response message
     */
    private void handleSearchResponse(SsdpMessage message) {
        var usn = message.usn().orElse(null);
        var location = message.location().orElse(null);
        if (usn == null || location == null) {
            return;
        }

        var udn = extractUdn(usn);
        if (udn == null) {
            return;
        }

        // Claim the UDN for a fetch — refused when cached, inside the
        // failed-fetch backoff, or behind a fresh in-flight claim (see claimFetch)
        var stamp = claimFetch(udn);
        if (stamp == null) {
            return;
        }

        Thread.ofVirtual()
                .name("cp-fetch-sr-", 0)
                .start(() -> fetchAndRegisterDevice(udn, location, stamp));
    }

    /**
     * Handles an SSDP DeviceLost event by removing the device from all caches
     * and notifying listeners.
     *
     * @param usn the unique service name of the departed device
     */
    private void handleDeviceLost(String usn) {
        var udn = extractUdn(usn);
        if (udn != null) {
            removeDevice(udn);
            LOG.debug("Device lost: UDN={}", udn);
        }
    }

    /**
     * True while the UDN's last FAILED description fetch is inside the
     * retry backoff ({@link #FAILED_RETRY_AFTER}): the negative cache
     * suppresses a re-fetch storm against a dead device, but a transient
     * failure must not hold the UDN unregistrable for the whole run (CI
     * 135085157416 — see the constant's javadoc). A manual
     * {@link #refresh()} lifts the backoff immediately (it clears the
     * whole cache).
     *
     * @param udn the extracted UDN
     * @return true if a retry of the failed fetch would be suppressed now
     */
    private boolean isFetchCoolingDown(String udn) {
        var failed = failedDeviceCache.get(udn);
        if (failed == null) {
            return false;
        }
        return System.currentTimeMillis() - failed.timestamp()
                < failedRetryAfter().toMillis();
    }

    /**
     * The failed-fetch retry backoff; the package-private override is
     * the unit-test seam (a test rig shrinks it to zero).
     */
    Duration failedRetryAfter() {
        return FAILED_RETRY_AFTER;
    }

    /**
     * The pending-claim staleness window; the package-private override is
     * the unit-test seam (a test rig shrinks it so a held fetch can outlive
     * the window deterministically).
     */
    Duration pendingStaleAfter() {
        return PENDING_STALE_AFTER;
    }

    /**
     * Claims the UDN for a description fetch.
     *
     * <p>A claim is refused (null) when a fetch must not start: the device
     * is already cached, the last failed fetch is still inside its retry
     * backoff ({@link #isFetchCoolingDown}), or an in-flight fetch's claim
     * is still fresh. A claim older than {@link #pendingStaleAfter()}
     * belongs to a stalled fetch and is RECLAIMED (re-stamped) — the UDN
     * must not be parked behind a dead claim.
     *
     * @param udn the extracted UDN
     * @return the claim's timestamp stamp on success — the fetch's finally
     *         removes exactly this stamp, so a concurrent reclaim in flight
     *         is never removed by the old fetch — or null when the event
     *         must be a no-op
     */
    private Long claimFetch(String udn) {
        if (deviceCache.containsKey(udn) || isFetchCoolingDown(udn)) {
            return null;
        }
        var now = System.currentTimeMillis();
        Long[] claimed = new Long[1];
        var reclaimed = new boolean[1];
        // A reclaim is ≥ the staleness window newer than the stamp it
        // replaces, so every claim stamp is unique per in-flight fetch.
        pendingFetches.compute(udn, (k, stamp) -> {
            if (stamp == null) {
                claimed[0] = now;
                return now;
            }
            if (now - stamp >= pendingStaleAfter().toMillis()) {
                // a stale claim belongs to a stalled fetch — reclaim it
                claimed[0] = now;
                reclaimed[0] = true;
                return now;
            }
            return stamp;
        });
        if (claimed[0] != null) {
            // checkpoint trail: the starve diagnostic localizes a parked
            // pipeline at the claim stage (CI 136766760707)
            messageLog.logIncoming("SSDP",
                    (reclaimed[0] ? "Fetch stale-reclaim: " : "Fetch claim: ") + udn, null);
        }
        return claimed[0];
    }

    // -----------------------------------------------------------------------
    // Device description fetching and classification
    // -----------------------------------------------------------------------

    /**
     * Fetches the device description XML from the given location URL, parses it,
     * classifies the device, creates the appropriate proxy, and registers it
     * in the caches.
     *
     * @param udn      the extracted UDN for cache keying
     * @param location the HTTP URL to the device description XML
     * @param stamp    the pending-claim timestamp this fetch holds — the
     *                 finally removes exactly this stamp (a concurrent
     *                 stale-reclaim in flight is never removed by this fetch)
     */
    private void fetchAndRegisterDevice(String udn, String location, long stamp) {
        String responseXml = null;
        try {
            // UDN-scoped (the pre-fix location-only summary made the E2E
            // starve diagnostic's fetch count LAN-wide — CI 136766760707)
            messageLog.logOutgoing("HTTP", "GET description: " + udn + " @ " + location, null);
            responseXml = fetchDescriptionXml(location);
            messageLog.logIncoming("HTTP", "Description XML for " + udn + " (" + responseXml.length() + " chars)", responseXml);
            var description = DeviceDescription.parseXml(responseXml);
            var baseUrl = deriveBaseUrl(location);
            var deviceType = description.deviceType();
            var friendlyName = description.friendlyName();

            // Use UDN from the description XML if available, fall back to the SSDP-extracted one
            var resolvedUdn = description.udn() != null ? description.udn() : udn;

            var proxy = classifyAndCreateProxy(
                    resolvedUdn, friendlyName, deviceType, baseUrl, responseXml);

            // Add to the device cache; also to type-specific caches
            deviceCache.put(resolvedUdn, proxy);

            // If the SSDP-extracted UDN differs from the description UDN,
            // also register under the SSDP UDN so future SSDP events are deduped
            if (!udn.equals(resolvedUdn)) {
                deviceCache.put(udn, proxy);
            }

            if (proxy instanceof MediaServerProxy serverProxy) {
                serverCache.put(resolvedUdn, serverProxy);
            } else if (proxy instanceof MediaRendererProxy rendererProxy) {
                rendererCache.put(resolvedUdn, rendererProxy);
            }

            // Check for multi-service devices (e.g., smart TVs with both server and renderer)
            // Protected: exceptions here must not prevent the primary device from being notified
            try {
                registerAdditionalServices(resolvedUdn, friendlyName, baseUrl, responseXml, description, proxy);
            } catch (Exception e) {
                LOG.warn("Error registering additional services for device {}: {}", resolvedUdn, e.getMessage());
                LOG.debug("Additional services registration error details", e);
            }

            // Also register embedded devices — protected similarly
            try {
                registerEmbeddedDevices(resolvedUdn, baseUrl, responseXml, description);
            } catch (Exception e) {
                LOG.warn("Error registering embedded devices for device {}: {}", resolvedUdn, e.getMessage());
                LOG.debug("Embedded devices registration error details", e);
            }

            // Remove from failed cache if a retry succeeded (both UDN variants)
            failedDeviceCache.remove(resolvedUdn);
            failedDeviceCache.remove(udn);

            // checkpoint trail: a fetch that completed but never registered
            // parks at the classify/notify stage, not the fetch stage
            messageLog.logIncoming("STATE", "Device registered: " + udn, null);
            notifyDeviceAdded(proxy);
            LOG.info("Registered device: UDN={}, name='{}', type='{}'",
                    resolvedUdn, friendlyName, deviceType);

        } catch (Exception e) {
            LOG.warn("Failed to fetch/parse device description from {}: {}",
                    location, e.getMessage());
            LOG.debug("Device description fetch error details", e);
            messageLog.logOutgoing("STATE", "Fetch failed: " + udn + " — "
                    + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()), null);

            // Track the failure for the "Unrecognized" UI category. The JDK
            // HttpClient throws ConnectException WITHOUT a message for a
            // refused connection, so fall back to the class name — the
            // failure record must be human-readable. Refused when a
            // concurrent explicit refetch registered the UDN meanwhile —
            // the rescue interleaving leaves the superseded fetch's failure
            // landing after the registration, and a stale record for a
            // registered device is a phantom in the Unrecognized category.
            if (!deviceCache.containsKey(udn)) {
                failedDeviceCache.put(udn, new FailedDevice(
                        udn, location,
                        e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName(),
                        responseXml, System.currentTimeMillis()));
            }
        } finally {
            // Always release this fetch's claim (remove(udn, stamp) is
            // conditional — a stale-reclaim that re-stamped the UDN in
            // flight keeps ITS claim, so a retry is still possible)
            pendingFetches.remove(udn, stamp);
        }
    }

    private void registerAdditionalServices(String udn, String friendlyName, URL baseUrl,
                                             String xml, DeviceDescription description,
                                             DeviceProxy primaryProxy) {
        var services = description.services();
        boolean hasContentDirectory = services.stream()
                .anyMatch(s -> s.serviceType().contains("ContentDirectory"));
        boolean hasAvTransport = services.stream()
                .anyMatch(s -> s.serviceType().contains("AVTransport"));

        if (primaryProxy instanceof MediaRendererProxy && hasContentDirectory) {
            var serverProxy = new MediaServerProxy(udn, friendlyName + " (Server)", baseUrl, xml);
            serverProxy.setMessageLog(messageLog);
            serverCache.put(udn, serverProxy);
            LOG.info("Multi-service device: also registered as MediaServer: UDN={}", udn);
        }

        if (primaryProxy instanceof MediaServerProxy && hasAvTransport) {
            var rendererProxy = new MediaRendererProxy(udn, friendlyName + " (Renderer)", baseUrl, xml);
            rendererProxy.setMessageLog(messageLog);
            rendererCache.put(udn, rendererProxy);
            LOG.info("Multi-service device: also registered as MediaRenderer: UDN={}", udn);
        }

        if (!(primaryProxy instanceof MediaServerProxy) && !(primaryProxy instanceof MediaRendererProxy)) {
            if (hasContentDirectory) {
                var serverProxy = new MediaServerProxy(udn, friendlyName, baseUrl, xml);
                serverProxy.setMessageLog(messageLog);
                serverCache.put(udn, serverProxy);
                deviceCache.put(udn, serverProxy);
                LOG.info("Generic device with ContentDirectory: registered as MediaServer: UDN={}", udn);
            }
            if (hasAvTransport) {
                var rendererProxy = new MediaRendererProxy(udn, friendlyName, baseUrl, xml);
                rendererProxy.setMessageLog(messageLog);
                rendererCache.put(udn, rendererProxy);
                if (!hasContentDirectory) {
                    deviceCache.put(udn, rendererProxy);
                }
                LOG.info("Generic device with AVTransport: registered as MediaRenderer: UDN={}", udn);
            }
        }
    }

    private void registerEmbeddedDevices(String parentUdn, URL baseUrl, String xml,
                                          DeviceDescription description) {
        for (var embedded : description.embeddedDevices()) {
            var embeddedUdn = embedded.udn();
            if (embeddedUdn == null || embeddedUdn.isEmpty()) {
                embeddedUdn = parentUdn + "::" + embedded.deviceType();
            }
            if (deviceCache.containsKey(embeddedUdn)) {
                continue;
            }

            var proxy = classifyAndCreateProxy(
                    embeddedUdn, embedded.friendlyName(), embedded.deviceType(), baseUrl, xml);
            deviceCache.put(embeddedUdn, proxy);

            if (proxy instanceof MediaServerProxy serverProxy) {
                serverCache.put(embeddedUdn, serverProxy);
            } else if (proxy instanceof MediaRendererProxy rendererProxy) {
                rendererCache.put(embeddedUdn, rendererProxy);
            }

            notifyDeviceAdded(proxy);
            LOG.info("Registered embedded device: UDN={}, name='{}', type='{}'",
                    embeddedUdn, embedded.friendlyName(), embedded.deviceType());
        }
    }

    /**
     * Fetches device description XML from the given LOCATION URL using
     * {@link HttpClient} with a timeout.
     *
     * @param location the HTTP URL to fetch
     * @return the response body as a string
     * @throws IOException          if the HTTP request fails
     * @throws InterruptedException if the request is interrupted
     */
    private String fetchDescriptionXml(String location)
            throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder()
                .uri(URI.create(location))
                .timeout(HTTP_TIMEOUT)
                .GET()
                .build();
        var response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        if (response.statusCode() != 200) {
            throw new IOException("HTTP " + response.statusCode()
                    + " fetching device description from " + location);
        }
        return response.body();
    }

    /**
     * Classifies a discovered device by its device type URN and creates the
     * appropriate proxy type.
     *
     * <p>Media servers and renderers get their own specialized proxy classes;
     * all other device types (routers, WAPs, printers, IoT gateways, etc.)
     * receive a generic {@link DeviceProxy}.
     *
     * @param udn            the Unique Device Name
     * @param friendlyName   the human-readable device name
     * @param deviceType     the UPnP device type URN
     * @param baseUrl        the base URL derived from the LOCATION header
     * @param descriptionXml the raw device description XML
     * @return the classified device proxy
     */
    /**
     * Classifies a discovered device by its device type URN and creates the
     * appropriate proxy type.
     *
     * <p>Device type matching is version-agnostic: both {@code MediaServer:1}
     * and {@code MediaServer:2} (or higher) are recognized. This handles
     * real-world devices like LG TVs that may advertise as version 2 or 3.
     *
     * @param udn            the Unique Device Name
     * @param friendlyName   the human-readable device name
     * @param deviceType     the UPnP device type URN
     * @param baseUrl        the base URL derived from the LOCATION header
     * @param descriptionXml the raw device description XML
     * @return the classified device proxy
     */
    private DeviceProxy classifyAndCreateProxy(String udn, String friendlyName,
                                               String deviceType, URL baseUrl,
                                               String descriptionXml) {
        DeviceProxy proxy;
        if (isMediaServer(deviceType)) {
            proxy = new MediaServerProxy(udn, friendlyName, baseUrl, descriptionXml);
        } else if (isMediaRenderer(deviceType)) {
            proxy = new MediaRendererProxy(udn, friendlyName, baseUrl, descriptionXml);
        } else {
            proxy = new DeviceProxy(udn, friendlyName, deviceType, baseUrl, descriptionXml);
        }
        proxy.setMessageLog(messageLog);
        return proxy;
    }

    /**
     * Checks if a device type URN identifies a media server (any version).
     */
    private static boolean isMediaServer(String deviceType) {
        return deviceType != null
                && deviceType.startsWith("urn:schemas-upnp-org:device:MediaServer:");
    }

    /**
     * Checks if a device type URN identifies a media renderer (any version).
     */
    private static boolean isMediaRenderer(String deviceType) {
        return deviceType != null
                && deviceType.startsWith("urn:schemas-upnp-org:device:MediaRenderer:");
    }

    // -----------------------------------------------------------------------
    // Utility methods
    // -----------------------------------------------------------------------

    /**
     * Extracts the UDN (UUID) from a USN (Unique Service Name) string.
     *
     * <p>SSDP USN format is typically {@code uuid:XXXXXXXX-...::urn:schemas-...}
     * or just {@code uuid:XXXXXXXX-...}. This method extracts the {@code uuid:...}
     * part before the first {@code ::} separator.
     *
     * @param usn the USN string from the SSDP message
     * @return the extracted UDN, or {@code null} if the USN cannot be parsed
     * @since 0.1.0
     */
    static String extractUdn(String usn) {
        if (usn == null || usn.isEmpty()) {
            return null;
        }
        // USN format: "uuid:xxx::urn:..." or just "uuid:xxx"
        var separatorIndex = usn.indexOf("::");
        return separatorIndex > 0 ? usn.substring(0, separatorIndex) : usn;
    }

    /**
     * Derives the base URL from a device description LOCATION URL.
     *
     * <p>For example, given {@code http://192.168.1.10:8080/desc.xml},
     * the base URL is {@code http://192.168.1.10:8080/}.
     *
     * @param location the full LOCATION URL
     * @return the base URL
     */
    private static URL deriveBaseUrl(String location) {
        try {
            var uri = URI.create(location);
            var baseUri = new URI(uri.getScheme(), null, uri.getHost(), uri.getPort(),
                    "/", null, null);
            return baseUri.toURL();
        } catch (Exception e) {
            throw new IllegalArgumentException(
                    "Cannot derive base URL from location: " + location, e);
        }
    }

    /**
     * Closes the SSDP service if it is currently active.
     */
    private void closeSsdpService() {
        var service = ssdpService;
        if (service != null) {
            try {
                service.close();
            } catch (IOException e) {
                LOG.warn("Error closing SSDP service: {}", e.getMessage());
            }
            ssdpService = null;
        }
        var multi = multiSsdpService;
        if (multi != null) {
            try {
                multi.close();
            } catch (IOException e) {
                LOG.warn("Error closing multi-interface SSDP service: {}", e.getMessage());
            }
            multiSsdpService = null;
        }
    }

    /**
     * Notifies all registered listeners that a device was added.
     *
     * @param device the device proxy that was added
     */
    private void notifyDeviceAdded(DeviceProxy device) {
        for (var listener : listeners) {
            try {
                listener.onDeviceAdded(device);
            } catch (Exception e) {
                LOG.warn("DeviceListener.onDeviceAdded threw exception", e);
            }
        }
    }

    /**
     * Notifies all registered listeners that a device was removed.
     *
     * @param device the device proxy that was removed
     */
    private void notifyDeviceRemoved(DeviceProxy device) {
        for (var listener : listeners) {
            try {
                listener.onDeviceRemoved(device);
            } catch (Exception e) {
                LOG.warn("DeviceListener.onDeviceRemoved threw exception", e);
            }
        }
    }
}
