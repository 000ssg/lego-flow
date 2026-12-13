package ssg.legoflow.upnp.controlpoint;

import ssg.legoflow.upnp.gena.EventMessage;
import ssg.legoflow.upnp.gena.EventSubscription;
import ssg.legoflow.upnp.gena.GenaListener;
import ssg.legoflow.upnp.gena.GenaSubscriber;
import ssg.legoflow.upnp.mediarenderer.*;
import ssg.legoflow.upnp.mediaserver.ContentItem;
import ssg.legoflow.upnp.mediaserver.DidlLiteParser;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.URL;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
/**
 * Proxy for a remote UPnP Media Renderer device.
 *
 * <p>Provides typed methods for controlling playback, volume, and
 * transport state on a media renderer. Can work with a local
 * {@link MediaRendererDevice} for in-process operation.
 *
 * @since 0.1.0
 */
public class MediaRendererProxy extends DeviceProxy {

    private static final Logger LOG = LoggerFactory.getLogger(MediaRendererProxy.class);
    private static final DidlLiteParser DIDL_PARSER = new DidlLiteParser();

    private MediaRendererDevice localDevice;

    /** Remote-event listeners (the GENA NOTIFY path). */
    private final List<PlaybackListener> playbackListeners = new CopyOnWriteArrayList<>();

    /** Lazily created per-proxy GENA callback server + subscriptions. */
    private GenaSubscriber genaSubscriber;
    /** AVTransport + RenderingControl event subscriptions (the device publishes
     *  transport state on one endpoint and volume on the other). */
    private List<EventSubscription> transportSubscriptions;
    /** Last TransportState seen over GENA (transition detection). */
    private volatile String lastTransportState;
    /** Media duration from the first GetMediaInfo (NOTIFY carries no duration). */
    private volatile Duration mediaDuration;

    /**
     * Creates a proxy for a remote media renderer.
     *
     * @param udn            the Unique Device Name
     * @param friendlyName   the human-readable name
     * @param baseUrl        the device base URL
     * @param descriptionXml the device description XML
     * @since 0.1.0
     */
    public MediaRendererProxy(String udn, String friendlyName, URL baseUrl,
                              String descriptionXml) {
        super(udn, friendlyName, MediaRendererDevice.DEVICE_TYPE, baseUrl, descriptionXml);
    }

    /**
     * Creates a proxy backed by a local media renderer device (in-process).
     *
     * @param device the local media renderer device
     * @since 0.1.0
     */
    public MediaRendererProxy(MediaRendererDevice device) {
        super(device.getUdn(), device.getFriendlyName(),
                MediaRendererDevice.DEVICE_TYPE,
                createUrl(device.getBaseUrl()),
                device.generateDeviceDescription());
        this.localDevice = device;
    }

    /**
     * Sets the URI and plays a content item.
     *
     * <p>Generates DIDL-Lite metadata XML from the content item to include
     * MIME type and protocol info in the {@code SetAVTransportURI} action.
     * Many renderers (especially LG webOS TVs) require valid metadata with
     * a {@code protocolInfo} attribute to accept the transport URI.
     *
     * @param item the content item to play
     * @since 0.1.0
     */
    public void playItem(ContentItem item) {
        String uri = item.getResourceUrl() != null ? item.getResourceUrl().toString() : "";
        String metadata = generateDidlLiteMetadata(item);
        if (localDevice != null) {
            localDevice.getAvTransport().setAVTransportURI(0, uri, metadata);
            localDevice.getAvTransport().play(0, "1");
            return;
        }
        invokeAction(AvTransport.SERVICE_ID, "SetAVTransportURI",
                Map.of("InstanceID", "0", "CurrentURI", uri, "CurrentURIMetaData", metadata));
        invokeAction(AvTransport.SERVICE_ID, "Play",
                Map.of("InstanceID", "0", "Speed", "1"));
    }

    /**
     * Generates DIDL-Lite XML metadata for a content item.
     *
     * <p>If the item has no protocol info set, attempts to infer the MIME type
     * from the resource URL (e.g. query parameters like {@code mime=video/x-matroska}
     * or file extension).
     *
     * @param item the content item
     * @return DIDL-Lite XML string, or empty string if metadata cannot be generated
     * @since 0.1.0
     */
    private String generateDidlLiteMetadata(ContentItem item) {
        try {
            // Ensure protocol info is set — infer from URL if missing
            if (item.getProtocolInfo() == null && item.getResourceUrl() != null) {
                String mimeType = inferMimeType(item.getResourceUrl().toString());
                if (mimeType != null) {
                    item.setProtocolInfo(
                            ssg.legoflow.upnp.dlna.DlnaProtocolInfo.httpGetSimple(mimeType));
                }
            }
            return DIDL_PARSER.serialize(List.of(item));
        } catch (Exception e) {
            LOG.warn("Failed to generate DIDL-Lite metadata for {}: {}", item, e.getMessage());
            return "";
        }
    }

    /**
     * Infers a MIME type from a media URL.
     *
     * <p>Checks for {@code mime=} query parameter first (common in UPnP media server URLs),
     * then falls back to file extension mapping.
     *
     * @param url the media URL string
     * @return the inferred MIME type, or null if unknown
     * @since 0.1.0
     */
    public static String inferMimeType(String url) {
        if (url == null || url.isEmpty()) return null;

        // Check for mime= query parameter (e.g., from MiniDLNA/ReadyMedia URLs)
        int mimeIdx = url.indexOf("mime=");
        if (mimeIdx >= 0) {
            String afterMime = url.substring(mimeIdx + 5);
            // Find the end of the mime value (next & or end of string)
            int endIdx = afterMime.indexOf('&');
            if (endIdx < 0) endIdx = afterMime.length();
            String mimeValue = afterMime.substring(0, endIdx);
            if (!mimeValue.isEmpty()) {
                return mimeValue;
            }
        }

        // Fall back to file extension mapping
        String path = url.contains("?") ? url.substring(0, url.indexOf('?')) : url;
        String lower = path.toLowerCase();
        if (lower.endsWith(".mp4") || lower.endsWith(".m4v")) return "video/mp4";
        if (lower.endsWith(".mkv")) return "video/x-matroska";
        if (lower.endsWith(".avi")) return "video/x-msvideo";
        if (lower.endsWith(".wmv")) return "video/x-ms-wmv";
        if (lower.endsWith(".mov")) return "video/quicktime";
        if (lower.endsWith(".ts") || lower.endsWith(".m2ts")) return "video/mp2t";
        if (lower.endsWith(".flv")) return "video/x-flv";
        if (lower.endsWith(".webm")) return "video/webm";
        if (lower.endsWith(".mp3")) return "audio/mpeg";
        if (lower.endsWith(".flac")) return "audio/flac";
        if (lower.endsWith(".wav")) return "audio/wav";
        if (lower.endsWith(".wma")) return "audio/x-ms-wma";
        if (lower.endsWith(".aac") || lower.endsWith(".m4a")) return "audio/mp4";
        if (lower.endsWith(".ogg") || lower.endsWith(".oga")) return "audio/ogg";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".gif")) return "image/gif";
        if (lower.endsWith(".bmp")) return "image/bmp";
        return null;
    }

    /**
     * Starts or resumes playback.
     *
     * @since 0.1.0
     */
    public void play() {
        if (localDevice != null) {
            localDevice.getAvTransport().play(0, "1");
            return;
        }
        invokeAction(AvTransport.SERVICE_ID, "Play",
                Map.of("InstanceID", "0", "Speed", "1"));
    }

    /**
     * Pauses playback.
     *
     * @since 0.1.0
     */
    public void pause() {
        if (localDevice != null) {
            localDevice.getAvTransport().pause(0);
            return;
        }
        invokeAction(AvTransport.SERVICE_ID, "Pause",
                Map.of("InstanceID", "0"));
    }

    /**
     * Stops playback.
     *
     * @since 0.1.0
     */
    public void stop() {
        if (localDevice != null) {
            localDevice.getAvTransport().stop(0);
            return;
        }
        invokeAction(AvTransport.SERVICE_ID, "Stop",
                Map.of("InstanceID", "0"));
    }

    /**
     * Seeks to a position.
     *
     * @param position the target position
     * @since 0.1.0
     */
    public void seek(Duration position) {
        String timeStr = ContentItem.formatDuration(position);
        if (localDevice != null) {
            localDevice.getAvTransport().seek(0, AvTransport.SeekMode.REL_TIME, timeStr);
            return;
        }
        invokeAction(AvTransport.SERVICE_ID, "Seek",
                Map.of("InstanceID", "0", "Unit", "REL_TIME", "Target", timeStr));
    }

    /**
     * Advances to the next track.
     *
     * @since 0.1.0
     */
    public void next() {
        if (localDevice != null) {
            localDevice.getAvTransport().next(0);
            return;
        }
        invokeAction(AvTransport.SERVICE_ID, "Next",
                Map.of("InstanceID", "0"));
    }

    /**
     * Returns to the previous track.
     *
     * @since 0.1.0
     */
    public void previous() {
        if (localDevice != null) {
            localDevice.getAvTransport().previous(0);
            return;
        }
        invokeAction(AvTransport.SERVICE_ID, "Previous",
                Map.of("InstanceID", "0"));
    }

    /**
     * Returns the current volume level.
     *
     * <p>Returns -1 if the renderer does not support or authorize the
     * {@code GetVolume} action (e.g. LG webOS TVs return UPnP error 606).
     *
     * @return the volume (0-100), or -1 if unavailable
     * @since 0.1.0
     */
    public int getVolume() {
        if (localDevice != null) {
            return localDevice.getRenderingControl().getVolume(0, RenderingControl.CHANNEL_MASTER);
        }
        try {
            Map<String, String> result = invokeAction(RenderingControl.SERVICE_ID, "GetVolume",
                    Map.of("InstanceID", "0", "Channel", "Master"));
            return Integer.parseInt(result.getOrDefault("CurrentVolume", "50"));
        } catch (Exception e) {
            LOG.debug("GetVolume not available on {}: {}", getFriendlyName(), e.getMessage());
            return -1;
        }
    }

    /**
     * Sets the volume level.
     *
     * @param volume the desired volume (0-100)
     * @since 0.1.0
     */
    public void setVolume(int volume) {
        if (localDevice != null) {
            localDevice.getRenderingControl().setVolume(0, RenderingControl.CHANNEL_MASTER, volume);
            return;
        }
        invokeAction(RenderingControl.SERVICE_ID, "SetVolume",
                Map.of("InstanceID", "0", "Channel", "Master",
                        "DesiredVolume", String.valueOf(volume)));
    }

    /**
     * Returns whether audio is muted.
     *
     * <p>Returns false if the renderer does not support or authorize the
     * {@code GetMute} action (e.g. LG webOS TVs return UPnP error 606).
     *
     * @return true if muted, false if unmuted or unavailable
     * @since 0.1.0
     */
    public boolean getMute() {
        if (localDevice != null) {
            return localDevice.getRenderingControl().getMute(0, RenderingControl.CHANNEL_MASTER);
        }
        try {
            Map<String, String> result = invokeAction(RenderingControl.SERVICE_ID, "GetMute",
                    Map.of("InstanceID", "0", "Channel", "Master"));
            return Boolean.parseBoolean(result.getOrDefault("CurrentMute", "false"));
        } catch (Exception e) {
            LOG.debug("GetMute not available on {}: {}", getFriendlyName(), e.getMessage());
            return false;
        }
    }

    /**
     * Sets the mute state.
     *
     * @param muted true to mute, false to unmute
     * @since 0.1.0
     */
    public void setMute(boolean muted) {
        if (localDevice != null) {
            localDevice.getRenderingControl().setMute(0, RenderingControl.CHANNEL_MASTER, muted);
            return;
        }
        invokeAction(RenderingControl.SERVICE_ID, "SetMute",
                Map.of("InstanceID", "0", "Channel", "Master",
                        "DesiredMute", String.valueOf(muted)));
    }

    /**
     * Returns the current transport state.
     *
     * @return the transport state
     * @since 0.1.0
     */
    public TransportState getTransportState() {
        if (localDevice != null) {
            return localDevice.getAvTransport().getTransportState();
        }
        Map<String, String> result = invokeAction(AvTransport.SERVICE_ID, "GetTransportInfo",
                Map.of("InstanceID", "0"));
        return TransportState.fromValue(result.getOrDefault("CurrentTransportState", "STOPPED"));
    }

    /**
     * Returns the current position info.
     *
     * @return the position info
     * @since 0.1.0
     */
    public PositionInfo getPosition() {
        if (localDevice != null) {
            return localDevice.getAvTransport().getPositionInfo(0);
        }
        Map<String, String> result = invokeAction(AvTransport.SERVICE_ID, "GetPositionInfo",
                Map.of("InstanceID", "0"));
        return new PositionInfo(
                Integer.parseInt(result.getOrDefault("Track", "0")),
                ContentItem.parseDuration(result.getOrDefault("TrackDuration", "0:00:00")),
                result.getOrDefault("TrackMetaData", ""),
                result.getOrDefault("TrackURI", ""),
                ContentItem.parseDuration(result.getOrDefault("RelTime", "0:00:00")),
                ContentItem.parseDuration(result.getOrDefault("AbsTime", "0:00:00")),
                Integer.parseInt(result.getOrDefault("RelCount", "0")),
                Integer.parseInt(result.getOrDefault("AbsCount", "0"))
        );
    }

    /**
     * Returns the current media info.
     *
     * @return the media info
     * @since 0.1.0
     */
    public MediaInfo getMediaInfo() {
        if (localDevice != null) {
            return localDevice.getAvTransport().getMediaInfo(0);
        }
        Map<String, String> result = invokeAction(AvTransport.SERVICE_ID, "GetMediaInfo",
                Map.of("InstanceID", "0"));
        return new MediaInfo(
                Integer.parseInt(result.getOrDefault("NrTracks", "0")),
                ContentItem.parseDuration(result.getOrDefault("MediaDuration", "0:00:00")),
                result.getOrDefault("CurrentURI", ""),
                result.getOrDefault("CurrentURIMetaData", ""),
                result.getOrDefault("NextURI", ""),
                result.getOrDefault("NextURIMetaData", ""),
                result.getOrDefault("PlayMedium", "NONE"),
                result.getOrDefault("RecordMedium", "NOT_IMPLEMENTED"),
                result.getOrDefault("WriteStatus", "NOT_IMPLEMENTED")
        );
    }

    /**
     * Subscribes to transport state change events.
     *
     * <p>For in-process devices the listener is attached to the device
     * directly. For remote devices this sets up a REAL GENA subscription:
     * a per-proxy {@link GenaSubscriber} hosts the callback endpoint and
     * SUBSCRIBEs to the renderer's AVTransport and RenderingControl
     * {@code eventSubURL}s (from the device description — the device
     * publishes transport state on one endpoint, volume/mute on the
     * other), and the arriving NOTIFYs are mapped to
     * {@link PlaybackEvent}s:
     * <ul>
     *   <li>TransportState → PLAYING (from a non-PLAYING state) → {@code PlayStarted}</li>
     *   <li>TransportState → PAUSED_PLAYBACK → {@code PlayPaused}</li>
     *   <li>TransportState → STOPPED → {@code PlayStopped} (stop and completed
     *       are indistinguishable in the NOTIFY payload — both publish
     *       {@code TransportState: STOPPED}; query {@link #getTransportState()}
     *       for the transport status if the distinction matters)</li>
     *   <li>PLAYING with a RelTime and no state change → {@code PositionChanged}</li>
     *   <li>CurrentVolume/CurrentMute → {@code VolumeChanged}</li>
     * </ul>
     *
     * @param listener the playback listener
     * @since 0.1.0
     */
    public void subscribeTransportEvents(PlaybackListener listener) {
        if (localDevice != null) {
            localDevice.addPlaybackListener(listener);
            return;
        }
        ensureGenaSubscription();
        if (!playbackListeners.contains(listener)) {
            playbackListeners.add(listener);
        }
    }

    /**
     * Removes a transport event listener. For remote devices the GENA
     * subscription is released and the callback server closed when the
     * last listener is removed.
     *
     * @param listener the playback listener to remove
     * @since 0.2.0
     */
    public void unsubscribeTransportEvents(PlaybackListener listener) {
        if (localDevice != null) {
            localDevice.removePlaybackListener(listener);
            return;
        }
        playbackListeners.remove(listener);
        if (playbackListeners.isEmpty()) {
            releaseGenaSubscription();
        }
    }

    /**
     * Returns whether a GENA transport subscription is active (remote devices).
     *
     * @return true if subscribed
     * @since 0.2.0
     */
    public boolean isTransportEventsSubscribed() {
        return localDevice != null || transportSubscriptions != null;
    }

    /**
     * Creates the GENA subscriber + the AVTransport and RenderingControl
     * subscriptions on first use (the device publishes transport state on
     * the AVTransport event endpoint and volume/mute on the RenderingControl
     * endpoint — the local {@code addPlaybackListener} wires both, so the
     * remote path subscribes to both).
     *
     * @since 0.2.0
     */
    private void ensureGenaSubscription() {
        synchronized (this) {
            if (transportSubscriptions != null) {
                return;
            }
            var serviceIds = List.of(AvTransport.SERVICE_ID, RenderingControl.SERVICE_ID);
            for (var serviceId : serviceIds) {
                if (findService(serviceId) == null) {
                    throw new IllegalStateException(
                            "No " + serviceId + " service in the description of "
                                    + getFriendlyName() + " — cannot subscribe to transport events");
                }
            }
            var createdSubscriber = false;
            if (genaSubscriber == null) {
                try {
                    genaSubscriber = new GenaSubscriber(callbackHost(), 0);
                    genaSubscriber.start();
                    createdSubscriber = true;
                } catch (IOException e) {
                    throw new IllegalStateException(
                            "Cannot start the GENA callback server for " + getFriendlyName()
                                    + ": " + e.getMessage(), e);
                }
            }
            var subscriptions = new java.util.ArrayList<EventSubscription>(serviceIds.size());
            try {
                for (var serviceId : serviceIds) {
                    var serviceUrl = resolveServiceUrl(findService(serviceId).eventSubUrl());
                    subscriptions.add(genaSubscriber.subscribe(
                            serviceUrl, serviceId, Duration.ofSeconds(300)));
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                closeCreatedSubscriber(createdSubscriber);
                throw new IllegalStateException(
                        "GENA SUBSCRIBE on " + getFriendlyName() + " was interrupted", e);
            } catch (IOException e) {
                closeCreatedSubscriber(createdSubscriber);
                throw new IllegalStateException(
                        "GENA SUBSCRIBE on " + getFriendlyName() + " failed: " + e.getMessage(), e);
            }
            var sids = subscriptions.stream().map(EventSubscription::sid)
                    .collect(java.util.stream.Collectors.toSet());
            var routing = new GenaListener() {
                @Override
                public void onEvent(EventMessage event) {
                    if (!sids.contains(event.sid())) {
                        return; // another subscription on the shared subscriber
                    }
                    var mapped = mapToPlaybackEvent(event);
                    if (mapped != null) {
                        for (var l : playbackListeners) {
                            l.onPlaybackEvent(mapped);
                        }
                    }
                }
            };
            genaSubscriber.addListener(routing);
            transportSubscriptions = List.copyOf(subscriptions);
        }
    }

    /**
     * Closes a callback server that was created for a failed subscription
     * attempt (no subscription holds it, so it must not leak).
     *
     * @param created whether this call created the subscriber
     * @since 0.2.0
     */
    private void closeCreatedSubscriber(boolean created) {
        if (created && genaSubscriber != null) {
            var subscriber = genaSubscriber;
            genaSubscriber = null;
            try {
                subscriber.close();
            } catch (IOException e) {
                LOG.warn("GENA subscriber close for {} failed: {}", getFriendlyName(), e.getMessage());
            }
        }
    }

    /**
     * Unsubscribes both event subscriptions and closes the callback server
     * when no listener remains.
     *
     * @since 0.2.0
     */
    private void releaseGenaSubscription() {
        synchronized (this) {
            var subscriptions = transportSubscriptions;
            transportSubscriptions = null;
            lastTransportState = null;
            if (subscriptions != null && genaSubscriber != null) {
                for (var subscription : subscriptions) {
                    try {
                        genaSubscriber.unsubscribe(subscription);
                    } catch (Exception e) {
                        LOG.warn("GENA unsubscribe from {} failed: {}",
                                getFriendlyName(), e.getMessage());
                    }
                }
            }
            if (genaSubscriber != null && playbackListeners.isEmpty()) {
                var subscriber = genaSubscriber;
                genaSubscriber = null;
                try {
                    subscriber.close();
                } catch (IOException e) {
                    LOG.warn("GENA subscriber close for {} failed: {}", getFriendlyName(), e.getMessage());
                }
            }
        }
    }

    /**
     * Maps a GENA NOTIFY (the variables the device's {@code GenaEventServer}
     * publishes) to a {@link PlaybackEvent}, or {@code null} if the event
     * carries no player-relevant change.
     *
     * @param event the GENA event
     * @return the mapped event, or null
     * @since 0.2.0
     */
    private PlaybackEvent mapToPlaybackEvent(EventMessage event) {
        var vars = event.changedVariables();
        if (vars.containsKey("CurrentVolume") || vars.containsKey("CurrentMute")) {
            return new PlaybackEvent.VolumeChanged(
                    parseIntOrDefault(vars.getOrDefault("CurrentVolume", "0"), 0),
                    Boolean.parseBoolean(vars.getOrDefault("CurrentMute", "false")));
        }
        var stateValue = vars.get("TransportState");
        if (stateValue == null) {
            return null;
        }
        var state = TransportState.fromValue(stateValue);
        var previous = lastTransportState;
        lastTransportState = stateValue;
        return switch (state) {
            case PLAYING -> {
                if (previous == null || !TransportState.PLAYING.value().equals(previous)) {
                    // entered PLAYING — the device publishes CurrentURI with the
                    // start notification
                    yield new PlaybackEvent.PlayStarted(
                            vars.getOrDefault("CurrentURI", ""), "");
                }
                if (vars.containsKey("RelTime")) {
                    yield new PlaybackEvent.PositionChanged(
                            ContentItem.parseDuration(
                                    vars.getOrDefault("RelTime", "0:00:00")),
                            mediaDuration());
                }
                yield null;
            }
            case PAUSED_PLAYBACK -> {
                if (TransportState.PAUSED_PLAYBACK.value().equals(previous)) {
                    yield null;
                }
                yield new PlaybackEvent.PlayPaused(
                        ContentItem.parseDuration(
                                vars.getOrDefault("RelTime", "0:00:00")));
            }
            case STOPPED -> new PlaybackEvent.PlayStopped();
            default -> null;
        };
    }

    /**
     * Returns the media duration, fetched lazily via GetMediaInfo (the AVTransport
     * NOTIFY payload carries no duration) and cached afterwards.
     *
     * @return the media duration, or zero if not loaded (fetch failure is logged)
     * @since 0.2.0
     */
    private Duration mediaDuration() {
        var duration = mediaDuration;
        if (duration == null) {
            try {
                var result = invokeAction(AvTransport.SERVICE_ID, "GetMediaInfo",
                        Map.of("InstanceID", "0"));
                duration = ContentItem.parseDuration(
                        result.getOrDefault("MediaDuration", "0:00:00"));
                mediaDuration = duration;
            } catch (Exception e) {
                LOG.debug("GetMediaInfo for duration failed on {}: {}",
                        getFriendlyName(), e.getMessage());
                return Duration.ZERO;
            }
        }
        return duration;
    }

    /**
     * Chooses the host the renderer must NOTIFY: loopback for same-host
     * devices, otherwise this host's first up, non-loopback IPv4 address
     * (the callback must be reachable FROM the device).
     *
     * @return the callback host address
     * @since 0.2.0
     */
    private String callbackHost() {
        var host = getBaseUrl().getHost();
        if ("127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host)) {
            return "127.0.0.1";
        }
        try {
            var ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces.hasMoreElements()) {
                var ni = ifaces.nextElement();
                if (!ni.isUp() || ni.isLoopback()) {
                    continue;
                }
                var addresses = ni.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    if (addresses.nextElement() instanceof Inet4Address i4
                            && !i4.isLoopbackAddress()) {
                        return i4.getHostAddress();
                    }
                }
            }
        } catch (SocketException e) {
            LOG.warn("Cannot enumerate interfaces for the GENA callback host: {}",
                    e.getMessage());
        }
        return "127.0.0.1";
    }

    private static int parseIntOrDefault(String value, int fallback) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static URL createUrl(String urlString) {
        try {
            return java.net.URI.create(urlString).toURL();
        } catch (Exception e) {
            throw new RuntimeException("Invalid URL: " + urlString, e);
        }
    }
}
