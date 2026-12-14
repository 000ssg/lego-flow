package ssg.legoflow.upnp.mediarenderer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ssg.legoflow.upnp.device.UpnpDeviceHttpServer;
import ssg.legoflow.upnp.dlna.DlnaMediaFormat;
import ssg.legoflow.upnp.dlna.DlnaProfile;
import ssg.legoflow.upnp.gena.GenaEventServer;
import ssg.legoflow.upnp.mediaserver.ConnectionManagerService;
import ssg.legoflow.upnp.ssdp.SsdpService;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
/**
 * Complete UPnP Media Renderer device implementation.
 *
 * <p>Hosts AVTransport, RenderingControl, and ConnectionManager services.
 * Provides device description XML, SCPD documents for all services,
 * registers with SSDP for discovery, and manages a playback state machine.
 *
 * <p>On {@link #start()} the device brings up its own HTTP host
 * (description, SCPD, SOAP control endpoints, and GENA event endpoints) and
 * advertises the rootdevice, the device type, and each service over SSDP;
 * playback state changes are published to GENA subscribers, and
 * {@link #stop()} sends the matching BYE-BYEs. An {@link SsdpService} must
 * be injected via {@link #setSsdpService} before start.
 *
 * <p>State machine: NO_MEDIA -> STOPPED -> PLAYING <-> PAUSED
 *
 * @since 0.1.0
 */
public class MediaRendererDevice {

    private static final Logger LOG = LoggerFactory.getLogger(MediaRendererDevice.class);
    private static final int SSDP_MAX_AGE = 1800;
    private static final String SSDP_SERVER_ID = "Lego Flow UPnP/1.0 (lego-flow)";

    /** UPnP device type for MediaRenderer:1. */
    public static final String DEVICE_TYPE = "urn:schemas-upnp-org:device:MediaRenderer:1";

    private final String udn;
    private final String friendlyName;
    private final AvTransport avTransport;
    private final RenderingControl renderingControl;
    private final ConnectionManagerService connectionManager;
    private final DlnaProfile profile = DlnaProfile.DIGITAL_MEDIA_RENDERER;

    private String manufacturer = "Lego Flow";
    private String modelName = "Lego Flow Media Renderer";
    private String modelNumber = "1.0";
    private int httpPort = 8300;
    private String hostAddress = "127.0.0.1";
    private volatile boolean running;
    private SsdpService ssdpService;
    private UpnpDeviceHttpServer httpServer;
    private GenaEventServer avTransportGena;
    private GenaEventServer renderingControlGena;
    private GenaEventServer connectionManagerGena;
    private PlaybackListener playbackPublisher;
    private List<String[]> advertised = List.of();

    /**
     * Creates a new media renderer device.
     *
     * @param friendlyName the human-readable device name
     * @since 0.1.0
     */
    public MediaRendererDevice(String friendlyName) {
        this.friendlyName = Objects.requireNonNull(friendlyName, "friendlyName must not be null");
        this.udn = "uuid:" + UUID.randomUUID();
        this.avTransport = new AvTransport();
        this.renderingControl = new RenderingControl();
        this.connectionManager = new ConnectionManagerService();

        // Register default sink protocols
        for (DlnaMediaFormat format : DlnaMediaFormat.values()) {
            connectionManager.addSinkProtocol(format.toProtocolInfo());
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
     * Starts the media renderer: brings up the device HTTP host
     * (description, SCPD, SOAP control, and GENA event endpoints), wires
     * playback state changes to GENA subscribers, and advertises the
     * rootdevice, the device type, and each service over SSDP when an
     * {@link SsdpService} was injected via {@link #setSsdpService}.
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
            throw new IllegalStateException("Media renderer already running");
        }
        try {
            var host = new UpnpDeviceHttpServer(hostAddress, httpPort, hostAddress);
            host.start();
            httpServer = host;
            httpPort = host.getPort(); // resolve the ephemeral port, if any

            host.addResource("/description.xml", "text/xml; charset=\"utf-8\"",
                    generateDeviceDescription().getBytes(StandardCharsets.UTF_8));
            host.addResource("/avTransport/scpd.xml", "text/xml; charset=\"utf-8\"",
                    avTransport.generateScpd().getBytes(StandardCharsets.UTF_8));
            host.addResource("/renderingControl/scpd.xml", "text/xml; charset=\"utf-8\"",
                    renderingControl.generateScpd().getBytes(StandardCharsets.UTF_8));
            host.addResource("/connectionManager/scpd.xml", "text/xml; charset=\"utf-8\"",
                    connectionManager.generateScpd().getBytes(StandardCharsets.UTF_8));
            host.addControlEndpoint("/avTransport/control",
                    (action, args) -> handleAction(AvTransport.SERVICE_ID, action, args));
            host.addControlEndpoint("/renderingControl/control",
                    (action, args) -> handleAction(RenderingControl.SERVICE_ID, action, args));
            host.addControlEndpoint("/connectionManager/control",
                    (action, args) -> handleAction(ConnectionManagerService.SERVICE_ID, action, args));
            avTransportGena = new GenaEventServer();
            renderingControlGena = new GenaEventServer();
            connectionManagerGena = new GenaEventServer();
            host.addEventEndpoint("/avTransport/event", avTransportGena);
            host.addEventEndpoint("/renderingControl/event", renderingControlGena);
            host.addEventEndpoint("/connectionManager/event", connectionManagerGena);

            // Publish playback state changes to GENA subscribers — volume
            // and mute changes are fired by the RenderingControl, so the
            // publisher listens on both services
            playbackPublisher = event -> publishPlaybackEvent(event);
            avTransport.addPlaybackListener(playbackPublisher);
            renderingControl.addPlaybackListener(playbackPublisher);

            running = true;

            if (ssdpService != null) {
                var location = getDescriptionUrl();
                advertised = List.of(
                        new String[]{"upnp:rootdevice", udn},
                        new String[]{DEVICE_TYPE, udn + "::" + DEVICE_TYPE},
                        new String[]{AvTransport.SERVICE_TYPE,
                                udn + "::" + AvTransport.SERVICE_ID},
                        new String[]{RenderingControl.SERVICE_TYPE,
                                udn + "::" + RenderingControl.SERVICE_ID},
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
                LOG.warn("Media renderer '{}' started in local mode: no SsdpService "
                        + "injected — the device will not be discoverable over SSDP",
                        friendlyName);
            }
            LOG.info("Media renderer '{}' started at {}", friendlyName, getBaseUrl());
        } catch (IOException e) {
            running = false;
            var host = httpServer;
            httpServer = null;
            if (host != null) {
                host.stop();
            }
            var publisher = playbackPublisher;
            if (publisher != null) {
                avTransport.removePlaybackListener(publisher);
                renderingControl.removePlaybackListener(publisher);
                playbackPublisher = null;
            }
            closeGenaServers();
            advertised = List.of();
            throw new UncheckedIOException("Failed to start media renderer device", e);
        }
    }

    /**
     * Stops the media renderer: stops any active transport, sends SSDP
     * BYE-BYEs for every advertised identity, and shuts down the device
     * HTTP host.
     *
     * @since 0.1.0
     */
    public void stop() {
        if (!running && httpServer == null) {
            return; // idempotent
        }
        running = false;
        if (avTransport.getTransportState() == TransportState.PLAYING
                || avTransport.getTransportState() == TransportState.PAUSED_PLAYBACK) {
            avTransport.stop(0);
        }
        var publisher = playbackPublisher;
        if (publisher != null) {
            avTransport.removePlaybackListener(publisher);
            renderingControl.removePlaybackListener(publisher);
            playbackPublisher = null;
        }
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
        closeGenaServers();
        LOG.info("Media renderer '{}' stopped", friendlyName);
    }

    private void closeGenaServers() {
        if (avTransportGena != null) {
            avTransportGena.close();
            avTransportGena = null;
        }
        if (renderingControlGena != null) {
            renderingControlGena.close();
            renderingControlGena = null;
        }
        if (connectionManagerGena != null) {
            connectionManagerGena.close();
            connectionManagerGena = null;
        }
    }

    private void publishPlaybackEvent(PlaybackEvent event) {
        var avGena = avTransportGena;
        var rcGena = renderingControlGena;
        if (!running || (avGena == null && rcGena == null)) {
            return;
        }
        var state = avTransport.getTransportState().value();
        switch (event) {
            case PlaybackEvent.PlayStarted p ->
                    avGena.publish(Map.of("TransportState", state, "CurrentURI", p.uri()));
            case PlaybackEvent.PlayPaused p ->
                    avGena.publish(Map.of("TransportState", state,
                            "RelTime", ssg.legoflow.upnp.mediaserver.ContentItem
                                    .formatDuration(p.position())));
            case PlaybackEvent.PlayStopped s ->
                    avGena.publish(Map.of("TransportState", state));
            case PlaybackEvent.PlayCompleted s ->
                    avGena.publish(Map.of("TransportState", state));
            case PlaybackEvent.PositionChanged p ->
                    avGena.publish(Map.of("TransportState", state,
                            "RelTime", ssg.legoflow.upnp.mediaserver.ContentItem
                                    .formatDuration(p.position())));
            case PlaybackEvent.VolumeChanged v ->
                    rcGena.publish(Map.of("CurrentVolume", String.valueOf(v.volume()),
                            "CurrentMute", String.valueOf(v.muted())));
        }
    }

    /**
     * Returns whether the renderer is running.
     *
     * @return true if running
     * @since 0.1.0
     */
    public boolean isRunning() {
        return running;
    }

    /**
     * Returns the AVTransport service.
     *
     * @return the AVTransport service
     * @since 0.1.0
     */
    public AvTransport getAvTransport() {
        return avTransport;
    }

    /**
     * Returns the RenderingControl service.
     *
     * @return the RenderingControl service
     * @since 0.1.0
     */
    public RenderingControl getRenderingControl() {
        return renderingControl;
    }

    /**
     * Returns the ConnectionManager service.
     *
     * @return the ConnectionManager service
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
     * Returns the DLNA profile.
     *
     * @return the profile
     * @since 0.1.0
     */
    public DlnaProfile getProfile() {
        return profile;
    }

    /**
     * Sets the HTTP port for receiving control requests.
     *
     * @param port the HTTP port
     * @return this device for chaining
     * @since 0.1.0
     */
    public MediaRendererDevice setHttpPort(int port) {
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
    public MediaRendererDevice setHostAddress(String hostAddress) {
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
     * Returns the device HTTP host (available after start).
     *
     * @return the HTTP host, or null before start
     * @since 0.1.0
     */
    public UpnpDeviceHttpServer getHttpServer() {
        return httpServer;
    }

    /**
     * Returns the GENA event server for the AVTransport service
     * (available after start).
     *
     * @return the GENA server, or null before start
     * @since 0.1.0
     */
    public GenaEventServer getAvTransportGenaServer() {
        return avTransportGena;
    }

    /**
     * Returns the GENA event server for the RenderingControl service
     * (available after start).
     *
     * @return the GENA server, or null before start
     * @since 0.1.0
     */
    public GenaEventServer getRenderingControlGenaServer() {
        return renderingControlGena;
    }

    /**
     * Adds a playback listener that receives events from both AVTransport and RenderingControl.
     *
     * @param listener the listener to add
     * @since 0.1.0
     */
    public void addPlaybackListener(PlaybackListener listener) {
        avTransport.addPlaybackListener(listener);
        renderingControl.addPlaybackListener(listener);
    }

    /**
     * Removes a playback listener.
     *
     * @param listener the listener to remove
     * @since 0.1.0
     */
    public void removePlaybackListener(PlaybackListener listener) {
        avTransport.removePlaybackListener(listener);
        renderingControl.removePlaybackListener(listener);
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
                        <controlURL>/avTransport/control</controlURL>
                        <eventSubURL>/avTransport/event</eventSubURL>
                        <SCPDURL>/avTransport/scpd.xml</SCPDURL>
                      </service>
                      <service>
                        <serviceType>%s</serviceType>
                        <serviceId>%s</serviceId>
                        <controlURL>/renderingControl/control</controlURL>
                        <eventSubURL>/renderingControl/event</eventSubURL>
                        <SCPDURL>/renderingControl/scpd.xml</SCPDURL>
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
                AvTransport.SERVICE_TYPE, AvTransport.SERVICE_ID,
                RenderingControl.SERVICE_TYPE, RenderingControl.SERVICE_ID,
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
        if (AvTransport.SERVICE_ID.equals(serviceId)) {
            return handleAvTransportAction(actionName, args);
        } else if (RenderingControl.SERVICE_ID.equals(serviceId)) {
            return handleRenderingControlAction(actionName, args);
        } else if (ConnectionManagerService.SERVICE_ID.equals(serviceId)) {
            return handleConnectionManagerAction(actionName, args);
        }
        throw new IllegalArgumentException("Unknown service: " + serviceId);
    }

    private Map<String, String> handleAvTransportAction(String actionName,
                                                         Map<String, String> args) {
        int instanceId = Integer.parseInt(args.getOrDefault("InstanceID", "0"));
        return switch (actionName) {
            case "SetAVTransportURI" -> {
                avTransport.setAVTransportURI(instanceId,
                        args.getOrDefault("CurrentURI", ""),
                        args.getOrDefault("CurrentURIMetaData", ""));
                yield Map.of();
            }
            case "Play" -> {
                avTransport.play(instanceId, args.getOrDefault("Speed", "1"));
                yield Map.of();
            }
            case "Pause" -> {
                avTransport.pause(instanceId);
                yield Map.of();
            }
            case "Stop" -> {
                avTransport.stop(instanceId);
                yield Map.of();
            }
            case "Seek" -> {
                avTransport.seek(instanceId,
                        AvTransport.SeekMode.fromValue(args.getOrDefault("Unit", "REL_TIME")),
                        args.getOrDefault("Target", "0:00:00"));
                yield Map.of();
            }
            case "Next" -> {
                avTransport.next(instanceId);
                yield Map.of();
            }
            case "Previous" -> {
                avTransport.previous(instanceId);
                yield Map.of();
            }
            case "GetTransportInfo" -> {
                var info = avTransport.getTransportInfo(instanceId);
                yield Map.of(
                        "CurrentTransportState", info.currentTransportState().value(),
                        "CurrentTransportStatus", info.currentTransportStatus().value(),
                        "CurrentSpeed", info.currentSpeed()
                );
            }
            case "GetPositionInfo" -> {
                var info = avTransport.getPositionInfo(instanceId);
                yield Map.of(
                        "Track", String.valueOf(info.track()),
                        "TrackDuration", formatDuration(info.trackDuration()),
                        "TrackMetaData", info.trackMetadata(),
                        "TrackURI", info.trackUri(),
                        "RelTime", formatDuration(info.relTime()),
                        "AbsTime", formatDuration(info.absTime()),
                        "RelCount", String.valueOf(info.relCount()),
                        "AbsCount", String.valueOf(info.absCount())
                );
            }
            case "GetMediaInfo" -> {
                var info = avTransport.getMediaInfo(instanceId);
                yield Map.of(
                        "NrTracks", String.valueOf(info.nrTracks()),
                        "MediaDuration", formatDuration(info.mediaDuration()),
                        "CurrentURI", info.currentUri(),
                        "CurrentURIMetaData", info.currentUriMetadata(),
                        "NextURI", info.nextUri(),
                        "NextURIMetaData", info.nextUriMetadata(),
                        "PlayMedium", info.playMedium(),
                        "RecordMedium", info.recordMedium(),
                        "WriteStatus", info.writeStatus()
                );
            }
            case "SetNextAVTransportURI" -> {
                avTransport.setNextAVTransportURI(instanceId,
                        args.getOrDefault("NextURI", ""),
                        args.getOrDefault("NextURIMetaData", ""));
                yield Map.of();
            }
            case "GetDeviceCapabilities" -> {
                var caps = avTransport.getDeviceCapabilities(instanceId);
                yield Map.of(
                        "PlayMedia", caps.playMedia(),
                        "RecMedia", caps.recMedia(),
                        "RecQualityModes", caps.recQualityModes()
                );
            }
            case "GetTransportSettings" -> {
                var settings = avTransport.getTransportSettings(instanceId);
                yield Map.of(
                        "PlayMode", settings.playMode().value(),
                        "RecQualityMode", settings.recQualityMode()
                );
            }
            default -> throw new IllegalArgumentException("Unknown AVTransport action: " + actionName);
        };
    }

    private Map<String, String> handleRenderingControlAction(String actionName,
                                                              Map<String, String> args) {
        int instanceId = Integer.parseInt(args.getOrDefault("InstanceID", "0"));
        String channel = args.getOrDefault("Channel", RenderingControl.CHANNEL_MASTER);
        return switch (actionName) {
            case "GetVolume" ->
                    Map.of("CurrentVolume", String.valueOf(renderingControl.getVolume(instanceId, channel)));
            case "SetVolume" -> {
                renderingControl.setVolume(instanceId, channel,
                        Integer.parseInt(args.getOrDefault("DesiredVolume", "50")));
                yield Map.of();
            }
            case "GetMute" ->
                    Map.of("CurrentMute", String.valueOf(renderingControl.getMute(instanceId, channel)));
            case "SetMute" -> {
                renderingControl.setMute(instanceId, channel,
                        Boolean.parseBoolean(args.getOrDefault("DesiredMute", "false")));
                yield Map.of();
            }
            case "GetBrightness" ->
                    Map.of("CurrentBrightness", String.valueOf(renderingControl.getBrightness(instanceId)));
            case "SetBrightness" -> {
                renderingControl.setBrightness(instanceId,
                        Integer.parseInt(args.getOrDefault("DesiredBrightness", "50")));
                yield Map.of();
            }
            case "GetContrast" ->
                    Map.of("CurrentContrast", String.valueOf(renderingControl.getContrast(instanceId)));
            case "SetContrast" -> {
                renderingControl.setContrast(instanceId,
                        Integer.parseInt(args.getOrDefault("DesiredContrast", "50")));
                yield Map.of();
            }
            case "GetColor" ->
                    Map.of("CurrentColor", String.valueOf(renderingControl.getColor(instanceId)));
            case "SetColor" -> {
                renderingControl.setColor(instanceId,
                        Integer.parseInt(args.getOrDefault("DesiredColor", "50")));
                yield Map.of();
            }
            default -> throw new IllegalArgumentException("Unknown RenderingControl action: " + actionName);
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
                var direction = args.getOrDefault("Direction", "Input");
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
            default -> throw new IllegalArgumentException("Unknown ConnectionManager action: " + actionName);
        };
    }

    private String formatDuration(Duration d) {
        return ssg.legoflow.upnp.mediaserver.ContentItem.formatDuration(d);
    }
}
