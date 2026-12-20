package ssg.legoflow.upnp.mediaserver;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ssg.legoflow.upnp.device.UpnpDeviceHttpServer;
import ssg.legoflow.upnp.dlna.DlnaMediaFormat;
import ssg.legoflow.upnp.dlna.DlnaProfile;
import ssg.legoflow.upnp.dlna.DlnaProtocolInfo;
import ssg.legoflow.upnp.gena.GenaEventServer;
import ssg.legoflow.upnp.ssdp.SsdpService;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
/**
 * Complete UPnP Media Server device implementation.
 *
 * <p>Hosts ContentDirectory and ConnectionManager services, provides device
 * description XML and SCPD documents, registers with SSDP for network
 * discovery, and serves content via HTTP.
 *
 * <p>On {@link #start()} the device brings up its own HTTP host
 * (description, SCPD, SOAP control endpoints, GENA event endpoints, and
 * the content bytes) and advertises the rootdevice, the device type, and
 * each service over SSDP; {@link #stop()} sends the matching BYE-BYEs.
 * An {@link SsdpService} must be injected via {@link #setSsdpService}
 * before start — discovery is a precondition, not an option.
 *
 * @since 0.1.0
 */
public class MediaServerDevice {

    private static final Logger LOG = LoggerFactory.getLogger(MediaServerDevice.class);
    private static final int SSDP_MAX_AGE = 1800;
    private static final String SSDP_SERVER_ID = "Lego Flow UPnP/1.0 (lego-flow)";

    /** UPnP device type for MediaServer:1. */
    public static final String DEVICE_TYPE = "urn:schemas-upnp-org:device:MediaServer:1";

    private final String udn;
    private final String friendlyName;
    private final ContentDirectory contentDirectory;
    private final ConnectionManagerService connectionManager;
    private final DlnaProfile profile = DlnaProfile.DIGITAL_MEDIA_SERVER;
    private final Map<String, byte[]> contentStore = new ConcurrentHashMap<>();

    private String manufacturer = "Lego Flow";
    private String modelName = "Lego Flow Media Server";
    private String modelNumber = "1.0";
    private int httpPort = 8200;
    private String hostAddress = "127.0.0.1";
    private volatile boolean running;
    private SsdpService ssdpService;
    private UpnpDeviceHttpServer httpServer;
    private GenaEventServer contentGena;
    private GenaEventServer connectionManagerGena;
    private List<String[]> advertised = List.of();

    /**
     * Creates a new media server device.
     *
     * @param friendlyName the human-readable device name
     * @since 0.1.0
     */
    public MediaServerDevice(String friendlyName) {
        this.friendlyName = Objects.requireNonNull(friendlyName, "friendlyName must not be null");
        this.udn = "uuid:" + UUID.randomUUID();
        this.contentDirectory = new ContentDirectory();
        this.connectionManager = new ConnectionManagerService();

        // Register default source protocols
        for (DlnaMediaFormat format : DlnaMediaFormat.values()) {
            connectionManager.addSourceProtocol(format.toProtocolInfo());
        }
    }

    /**
     * Injects the SSDP service used for discovery advertising.
     *
     * @param ssdpService the SSDP service to advertise through
     * @since 0.1.0
     */
    public void setSsdpService(SsdpService ssdpService) {
        this.ssdpService = Objects.requireNonNull(ssdpService, "ssdpService must not be null");
    }

    /**
     * Starts the media server: brings up the device HTTP host (description,
     * SCPD, SOAP control, GENA event endpoints, and content bytes) and
     * advertises the rootdevice, the device type, and each service over SSDP
     * when an {@link SsdpService} was injected via {@link #setSsdpService}.
     *
     * <p>Without an SsdpService the device runs in local mode: the HTTP host
     * serves everything, but the device is not discoverable over the network
     * (a warning is logged — discovery is an explicit capability, not a
     * hidden default).
     *
     * @throws IllegalStateException if already running
     * @throws UncheckedIOException  if the HTTP host cannot bind
     * @since 0.1.0
     */
    public void start() {
        if (running) {
            throw new IllegalStateException("Media server already running");
        }
        try {
            var host = new UpnpDeviceHttpServer(hostAddress, httpPort, hostAddress);
            host.start();
            httpServer = host;
            httpPort = host.getPort(); // resolve the ephemeral port, if any

            // Register the served documents and endpoints
            host.addResource("/description.xml", "text/xml; charset=\"utf-8\"",
                    generateDeviceDescription().getBytes(StandardCharsets.UTF_8));
            host.addResource("/contentDirectory/scpd.xml", "text/xml; charset=\"utf-8\"",
                    contentDirectory.generateScpd().getBytes(StandardCharsets.UTF_8));
            host.addResource("/connectionManager/scpd.xml", "text/xml; charset=\"utf-8\"",
                    connectionManager.generateScpd().getBytes(StandardCharsets.UTF_8));
            host.addControlEndpoint("/contentDirectory/control",
                    (action, args) -> handleAction(ContentDirectory.SERVICE_ID, action, args));
            host.addControlEndpoint("/connectionManager/control",
                    (action, args) -> handleAction(ConnectionManagerService.SERVICE_ID, action, args));
            contentGena = new GenaEventServer();
            connectionManagerGena = new GenaEventServer();
            host.addEventEndpoint("/contentDirectory/event", contentGena);
            host.addEventEndpoint("/connectionManager/event", connectionManagerGena);

            // Content added before start gets its media URL + GET resource now
            contentStore.forEach((id, bytes) -> {
                var item = contentDirectory.getItem(id);
                if (item != null && item.getResourceUrl() == null) {
                    item.setResourceUrl(mediaUrl(id));
                }
                host.addResource("/media/" + id, mimeType(item), bytes);
            });

            running = true;

            // Advertise rootdevice + device type + services (UDA section 9.9)
            if (ssdpService != null) {
                var location = getDescriptionUrl();
                advertised = List.of(
                        new String[]{"upnp:rootdevice", udn},
                        new String[]{DEVICE_TYPE, udn + "::" + DEVICE_TYPE},
                        new String[]{ContentDirectory.SERVICE_TYPE,
                                udn + "::" + ContentDirectory.SERVICE_ID},
                        new String[]{ConnectionManagerService.SERVICE_TYPE,
                                udn + "::" + ConnectionManagerService.SERVICE_ID});
                for (var identity : advertised) {
                    ssdpService.advertise(location, identity[0], identity[1],
                            SSDP_SERVER_ID, SSDP_MAX_AGE);
                    // Also register the identity so this core ANSWERS matching
                    // M-SEARCHes (UDA §1.5.2) — the initial NOTIFY is
                    // fire-and-forget, so discovery must not depend on a
                    // single datagram. Registration also schedules the
                    // periodic re-advertisement (RFC 6331 §3.2).
                    ssdpService.registerDevice(new SsdpService.DeviceIdentity(
                            location, identity[0], identity[1],
                            SSDP_SERVER_ID, SSDP_MAX_AGE));
                }
            } else {
                LOG.warn("Media server '{}' started in local mode: no SsdpService "
                        + "injected — the device will not be discoverable over SSDP",
                        friendlyName);
            }
            LOG.info("Media server '{}' started at {} ({} content items)",
                    friendlyName, getBaseUrl(), contentStore.size());
        } catch (IOException e) {
            running = false;
            var host = httpServer;
            httpServer = null;
            if (host != null) {
                host.stop();
            }
            contentGena = null;
            connectionManagerGena = null;
            advertised = List.of();
            throw new UncheckedIOException("Failed to start media server device", e);
        }
    }

    /**
     * Stops the media server: sends SSDP BYE-BYEs for every advertised
     * identity and shuts down the device HTTP host.
     *
     * @since 0.1.0
     */
    public void stop() {
        if (!running && httpServer == null) {
            return; // idempotent
        }
        running = false;
        if (ssdpService != null) {
            for (var identity : advertised) {
                try {
                    ssdpService.sendByebye(identity[0], identity[1]);
                } catch (IOException e) {
                    LOG.debug("SSDP BYE-BYE failed for {}: {}", identity[1], e.getMessage());
                }
                ssdpService.unregisterDevice(identity[1]);
            }
            advertised = List.of();
        }
        var host = httpServer;
        httpServer = null;
        if (host != null) {
            host.stop();
        }
        if (contentGena != null) {
            contentGena.close();
            contentGena = null;
        }
        if (connectionManagerGena != null) {
            connectionManagerGena.close();
            connectionManagerGena = null;
        }
        LOG.info("Media server '{}' stopped", friendlyName);
    }

    /**
     * Re-sends the NOTIFY ssdp:alive for every advertised identity.
     *
     * <p>The refresh scheduled by {@code SsdpService.registerDevice} runs
     * at half the max-age (900 s at the 1800 s max-age here), so a
     * discovery window that missed the start-time NOTIFYs has no
     * group-delivered recovery for 15 minutes — only the control point's
     * own M-SEARCH re-scan, whose 200 OK answers are an unsolicited
     * unicast to (hostIp, 1900) that the kernel may deliver to a
     * different co-located :1900 socket on the same host. This seam
     * sends the reliable group-delivery leg on demand, for environments
     * that need a tighter re-announcement cadence (a network change, a
     * test discovery window); the identities stay registered for
     * M-SEARCH answers (UDA §1.5.2).
     *
     * <p>Idempotent; a no-op while stopped or without an injected
     * {@link SsdpService}.
     *
     * @since 0.2.0
     */
    public void reAdvertise() {
        if (!running || ssdpService == null || advertised.isEmpty()) {
            return;
        }
        var location = getDescriptionUrl();
        for (var identity : advertised) {
            try {
                ssdpService.advertise(location, identity[0], identity[1],
                        SSDP_SERVER_ID, SSDP_MAX_AGE);
            } catch (IOException e) {
                LOG.debug("SSDP re-advertisement failed for {}: {}", identity[1],
                        e.getMessage());
            }
        }
    }

    /**
     * Returns whether the server is running.
     *
     * @return true if running
     * @since 0.1.0
     */
    public boolean isRunning() {
        return running;
    }

    /**
     * Adds a content item to the server library.
     *
     * @param item the content item to add
     * @since 0.1.0
     */
    public void addContent(ContentItem item) {
        contentDirectory.addContent(item);
        publishContentUpdate();
    }

    /**
     * Adds a content item with its byte payload to the server library.
     *
     * <p>The item is served over HTTP at {@code /media/<id>} (the DIDL
     * {@code <res>} URL is set to that address when the item has none).
     * When the device is running, the resource is registered on the live
     * host and a GENA update is published to subscribers.
     *
     * @param item the content item to add
     * @param data the content bytes to serve
     * @since 0.1.0
     */
    public void addContent(ContentItem item, byte[] data) {
        Objects.requireNonNull(data, "data must not be null");
        contentStore.put(item.getId(), data.clone());
        if (item.getSize() <= 0) {
            item.setSize(data.length);
        }
        contentDirectory.addContent(item);
        if (running) {
            if (item.getResourceUrl() == null) {
                item.setResourceUrl(mediaUrl(item.getId()));
            }
            httpServer.addResource("/media/" + item.getId(), mimeType(item), data.clone());
            publishContentUpdate();
        }
    }

    /**
     * Removes a content item from the server library.
     *
     * @param id the ID of the item to remove
     * @return true if removed
     * @since 0.1.0
     */
    public boolean removeContent(String id) {
        contentStore.remove(id);
        var removed = contentDirectory.removeContent(id);
        if (removed && running) {
            httpServer.removeResource("/media/" + id);
            publishContentUpdate();
        }
        return removed;
    }

    /**
     * Returns the stored bytes for a content item.
     *
     * @param id the content item ID
     * @return the content bytes, or null if the item has no stored payload
     * @since 0.1.0
     */
    public byte[] getContentData(String id) {
        return contentStore.get(id);
    }

    /**
     * Returns the device HTTP host (available after start).
     *
     * @return the HTTP host, or null before start
     * @since 0.1.0
     */
    public UpnpDeviceHttpServer getHttpServer() {
        return httpServer;
    }

    /**
     * Returns the GENA event server for the ContentDirectory service
     * (available after start).
     *
     * @return the GENA server, or null before start
     * @since 0.1.0
     */
    public GenaEventServer getContentGenaServer() {
        return contentGena;
    }

    /**
     * Returns the GENA event server for the ConnectionManager service
     * (available after start).
     *
     * @return the GENA server, or null before start
     * @since 0.1.0
     */
    public GenaEventServer getConnectionManagerGenaServer() {
        return connectionManagerGena;
    }

    /**
     * Sets the entire content library.
     *
     * @param rootContainer the root container of the library
     * @since 0.1.0
     */
    public void setLibrary(ContentContainer rootContainer) {
        contentDirectory.setLibrary(rootContainer);
    }

    /**
     * Adds a container to the library.
     *
     * @param container the container to add
     * @since 0.1.0
     */
    public void addContainer(ContentContainer container) {
        contentDirectory.addContainer(container);
    }

    /**
     * Returns the content directory service.
     *
     * @return the content directory
     * @since 0.1.0
     */
    public ContentDirectory getContentDirectory() {
        return contentDirectory;
    }

    /**
     * Returns the connection manager service.
     *
     * @return the connection manager
     * @since 0.1.0
     */
    public ConnectionManagerService getConnectionManager() {
        return connectionManager;
    }

    /**
     * Returns the UPnP Unique Device Name.
     *
     * @return the UDN
     * @since 0.1.0
     */
    public String getUdn() {
        return udn;
    }

    /**
     * Returns the friendly name.
     *
     * @return the friendly name
     * @since 0.1.0
     */
    public String getFriendlyName() {
        return friendlyName;
    }

    /**
     * Returns the DLNA profile for this device.
     *
     * @return the DLNA profile
     * @since 0.1.0
     */
    public DlnaProfile getProfile() {
        return profile;
    }

    /**
     * Sets the HTTP port for serving content and descriptions.
     *
     * @param port the HTTP port
     * @return this device for chaining
     * @since 0.1.0
     */
    public MediaServerDevice setHttpPort(int port) {
        this.httpPort = port;
        return this;
    }

    /**
     * Returns the HTTP port.
     *
     * @return the port number
     * @since 0.1.0
     */
    public int getHttpPort() {
        return httpPort;
    }

    /**
     * Sets the host address for this device.
     *
     * @param hostAddress the host address
     * @return this device for chaining
     * @since 0.1.0
     */
    public MediaServerDevice setHostAddress(String hostAddress) {
        this.hostAddress = hostAddress;
        return this;
    }

    /**
     * Returns the base URL for this device.
     *
     * @return the base URL string
     * @since 0.1.0
     */
    public String getBaseUrl() {
        return "http://" + hostAddress + ":" + httpPort;
    }

    /**
     * Returns the device description URL.
     *
     * @return the description URL
     * @since 0.1.0
     */
    public String getDescriptionUrl() {
        return getBaseUrl() + "/description.xml";
    }

    /**
     * Generates the UPnP device description XML.
     *
     * @return the device description XML string
     * @since 0.1.0
     */
    public String generateDeviceDescription() {
        return """
                <?xml version="1.0"?>
                <root xmlns="urn:schemas-upnp-org:device-1-0">
                  <specVersion><major>1</major><minor>0</minor></specVersion>
                  <device>
                    <deviceType>%s</deviceType>
                    <friendlyName>%s</friendlyName>
                    <manufacturer>%s</manufacturer>
                    <modelName>%s</modelName>
                    <modelNumber>%s</modelNumber>
                    <UDN>%s</UDN>
                    <dlna:X_DLNADOC xmlns:dlna="urn:schemas-dlna-org:device-1-0">%s</dlna:X_DLNADOC>
                    <serviceList>
                      <service>
                        <serviceType>%s</serviceType>
                        <serviceId>%s</serviceId>
                        <controlURL>/contentDirectory/control</controlURL>
                        <eventSubURL>/contentDirectory/event</eventSubURL>
                        <SCPDURL>/contentDirectory/scpd.xml</SCPDURL>
                      </service>
                      <service>
                        <serviceType>%s</serviceType>
                        <serviceId>%s</serviceId>
                        <controlURL>/connectionManager/control</controlURL>
                        <eventSubURL>/connectionManager/event</eventSubURL>
                        <SCPDURL>/connectionManager/scpd.xml</SCPDURL>
                      </service>
                    </serviceList>
                  </device>
                </root>
                """.formatted(
                DEVICE_TYPE, friendlyName, manufacturer, modelName, modelNumber, udn,
                profile.code(),
                ContentDirectory.SERVICE_TYPE, ContentDirectory.SERVICE_ID,
                ConnectionManagerService.SERVICE_TYPE, ConnectionManagerService.SERVICE_ID
        );
    }

    /**
     * Handles a SOAP action invocation on this device's services.
     *
     * @param serviceId  the target service ID
     * @param actionName the action to invoke
     * @param args       the action arguments
     * @return the result arguments
     * @since 0.1.0
     */
    public Map<String, String> handleAction(String serviceId, String actionName,
                                            Map<String, String> args) {
        if (ContentDirectory.SERVICE_ID.equals(serviceId)) {
            return handleContentDirectoryAction(actionName, args);
        } else if (ConnectionManagerService.SERVICE_ID.equals(serviceId)) {
            return handleConnectionManagerAction(actionName, args);
        }
        throw new IllegalArgumentException("Unknown service: " + serviceId);
    }

    private Map<String, String> handleContentDirectoryAction(String actionName,
                                                              Map<String, String> args) {
        return switch (actionName) {
            case "Browse" -> {
                var result = contentDirectory.browse(
                        args.getOrDefault("ObjectID", "0"),
                        ContentDirectory.BrowseFlag.fromValue(
                                args.getOrDefault("BrowseFlag", "BrowseDirectChildren")),
                        args.getOrDefault("Filter", "*"),
                        Integer.parseInt(args.getOrDefault("StartingIndex", "0")),
                        Integer.parseInt(args.getOrDefault("RequestedCount", "0")),
                        args.getOrDefault("SortCriteria", "")
                );
                yield Map.of(
                        "Result", result.didlXml(),
                        "NumberReturned", String.valueOf(result.numberReturned()),
                        "TotalMatches", String.valueOf(result.totalMatches()),
                        "UpdateID", String.valueOf(result.updateId())
                );
            }
            case "Search" -> {
                var result = contentDirectory.search(
                        args.getOrDefault("ContainerID", "0"),
                        args.getOrDefault("SearchCriteria", ""),
                        args.getOrDefault("Filter", "*"),
                        Integer.parseInt(args.getOrDefault("StartingIndex", "0")),
                        Integer.parseInt(args.getOrDefault("RequestedCount", "0")),
                        args.getOrDefault("SortCriteria", "")
                );
                yield Map.of(
                        "Result", result.didlXml(),
                        "NumberReturned", String.valueOf(result.numberReturned()),
                        "TotalMatches", String.valueOf(result.totalMatches()),
                        "UpdateID", String.valueOf(result.updateId())
                );
            }
            case "GetSearchCapabilities" ->
                    Map.of("SearchCaps", contentDirectory.getSearchCapabilities());
            case "GetSortCapabilities" ->
                    Map.of("SortCaps", contentDirectory.getSortCapabilities());
            case "GetSystemUpdateID" ->
                    Map.of("Id", String.valueOf(contentDirectory.getSystemUpdateId()));
            default -> throw new IllegalArgumentException("Unknown action: " + actionName);
        };
    }

    private Map<String, String> handleConnectionManagerAction(String actionName,
                                                               Map<String, String> args) {
        return switch (actionName) {
            case "GetProtocolInfo" -> {
                String[] info = connectionManager.getProtocolInfo();
                yield Map.of("Source", info[0], "Sink", info[1]);
            }
            case "GetCurrentConnectionIDs" ->
                    Map.of("ConnectionIDs", connectionManager.getCurrentConnectionIDs());
            case "GetCurrentConnectionInfo" -> {
                int connId = Integer.parseInt(args.getOrDefault("ConnectionID", "0"));
                var info = connectionManager.getCurrentConnectionInfo(connId);
                yield Map.of(
                        "RcsID", String.valueOf(info.rcsId()),
                        "AVTransportID", String.valueOf(info.avTransportId()),
                        "ProtocolInfo", info.protocolInfo() != null ? info.protocolInfo().toString() : "",
                        "PeerConnectionManager", info.peerConnectionManager(),
                        "PeerConnectionID", String.valueOf(info.peerConnectionId()),
                        "Direction", info.direction(),
                        "Status", info.status()
                );
            }
            case "PrepareForConnection" -> {
                var remoteProto = ssg.legoflow.upnp.dlna.DlnaProtocolInfo.parse(
                        args.getOrDefault("RemoteProtocolInfo", "http-get:*:*:*"));
                var peerMgr = args.getOrDefault("PeerConnectionManager", "");
                int peerId = Integer.parseInt(args.getOrDefault("PeerConnectionID", "-1"));
                var direction = args.getOrDefault("Direction", "Output");
                var connInfo = connectionManager.prepareForConnection(remoteProto, peerMgr, peerId, direction);
                yield Map.of(
                        "ConnectionID", String.valueOf(connInfo.connectionId()),
                        "AVTransportID", String.valueOf(connInfo.avTransportId()),
                        "RcsID", String.valueOf(connInfo.rcsId())
                );
            }
            case "ConnectionComplete" -> {
                int connId = Integer.parseInt(args.getOrDefault("ConnectionID", "0"));
                connectionManager.connectionComplete(connId);
                yield Map.of();
            }
            default -> throw new IllegalArgumentException("Unknown action: " + actionName);
        };
    }

    /** The HTTP address at which the media bytes of an item are served. */
    private java.net.URL mediaUrl(String id) {
        try {
            return URI.create(getBaseUrl() + "/media/" + id).toURL();
        } catch (java.net.MalformedURLException e) {
            throw new IllegalStateException("Invalid media URL: " + getBaseUrl() + "/media/" + id, e);
        }
    }

    private static String mimeType(ContentItem item) {
        return item.getProtocolInfo() != null
                ? item.getProtocolInfo().contentFormat()
                : "application/octet-stream";
    }

    private void publishContentUpdate() {
        var gena = contentGena;
        if (running && gena != null) {
            gena.publish(Map.of("SystemUpdateID",
                    String.valueOf(contentDirectory.getSystemUpdateId())));
        }
    }
}
