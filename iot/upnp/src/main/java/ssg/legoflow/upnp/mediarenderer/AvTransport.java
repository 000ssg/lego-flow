package ssg.legoflow.upnp.mediarenderer;

import ssg.legoflow.upnp.device.ActionDescription;
import ssg.legoflow.upnp.device.ArgumentDescription;
import ssg.legoflow.upnp.device.ScpdDocument;
import ssg.legoflow.upnp.device.StateVariableDescription;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.ReentrantLock;

/**
 * UPnP AVTransport:1 service implementation.
 *
 * <p>Manages media playback on a renderer device, including transport
 * controls (play, pause, stop, seek) and state tracking. Implements
 * a state machine: NO_MEDIA → STOPPED → PLAYING ↔ PAUSED.
 *
 * @since 0.1.0
 */
public class AvTransport {

    /** UPnP service type for AVTransport:1. */
    public static final String SERVICE_TYPE = "urn:schemas-upnp-org:service:AVTransport:1";

    /** UPnP service ID for AVTransport. */
    public static final String SERVICE_ID = "urn:upnp-org:serviceId:AVTransport";

    /**
     * Seek mode for positioning within media.
     *
     * @since 0.1.0
     */
    public enum SeekMode {
        /** Seek to a track number. */
        TRACK_NR("TRACK_NR"),
        /** Seek to an absolute time position. */
        ABS_TIME("ABS_TIME"),
        /** Seek to a relative time position. */
        REL_TIME("REL_TIME"),
        /** Seek to an absolute counter position. */
        ABS_COUNT("ABS_COUNT"),
        /** Seek to a relative counter position. */
        REL_COUNT("REL_COUNT");

        private final String value;

        SeekMode(String value) {
            this.value = value;
        }

        /**
         * Returns the UPnP string value.
         *
         * @return the value string
         * @since 0.1.0
         */
        public String value() {
            return value;
        }

        /**
         * Parses a seek mode from its string value.
         *
         * @param value the string value
         * @return the seek mode
         * @since 0.1.0
         */
        public static SeekMode fromValue(String value) {
            for (SeekMode mode : values()) {
                if (mode.value.equals(value)) {
                    return mode;
                }
            }
            throw new IllegalArgumentException("Unknown seek mode: " + value);
        }
    }

    private final ReentrantLock lock = new ReentrantLock();
    private final List<PlaybackListener> listeners = new CopyOnWriteArrayList<>();

    // Transport state
    private volatile TransportState transportState = TransportState.NO_MEDIA_PRESENT;
    private volatile TransportStatus transportStatus = TransportStatus.OK;
    private volatile String currentSpeed = "1";

    // Current media info
    private volatile String currentUri = "";
    private volatile String currentUriMetadata = "";
    private volatile String nextUri = "";
    private volatile String nextUriMetadata = "";
    private volatile int nrTracks = 0;
    private volatile Duration mediaDuration = Duration.ZERO;

    // Position info
    private volatile int currentTrack = 0;
    private volatile Duration trackDuration = Duration.ZERO;
    private volatile Duration relTime = Duration.ZERO;
    private volatile Duration absTime = Duration.ZERO;

    // Transport settings
    private volatile PlayMode playMode = PlayMode.NORMAL;

    /**
     * Creates a new AVTransport service.
     *
     * @since 0.1.0
     */
    public AvTransport() {
    }

    /**
     * Sets the URI of the media to be played.
     *
     * @param instanceId         the instance ID (typically 0)
     * @param currentUri         the URI of the media resource
     * @param currentUriMetadata DIDL-Lite XML metadata for the media
     * @since 0.1.0
     */
    public void setAVTransportURI(int instanceId, String currentUri, String currentUriMetadata) {
        lock.lock();
        try {
            this.currentUri = Objects.requireNonNull(currentUri, "currentUri must not be null");
            this.currentUriMetadata = currentUriMetadata != null ? currentUriMetadata : "";
            this.nrTracks = 1;
            this.currentTrack = 1;
            this.mediaDuration = Duration.ZERO;
            this.trackDuration = Duration.ZERO;
            this.relTime = Duration.ZERO;
            this.absTime = Duration.ZERO;
            this.transportState = TransportState.STOPPED;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Starts or resumes playback.
     *
     * @param instanceId the instance ID
     * @param speed      the playback speed ("1" for normal)
     * @throws IllegalStateException if no media is loaded
     * @since 0.1.0
     */
    public void play(int instanceId, String speed) {
        lock.lock();
        try {
            if (transportState == TransportState.NO_MEDIA_PRESENT) {
                throw new IllegalStateException("No media present");
            }
            this.currentSpeed = speed != null ? speed : "1";
            this.transportState = TransportState.PLAYING;
        } finally {
            lock.unlock();
        }
        fireEvent(new PlaybackEvent.PlayStarted(currentUri, currentUriMetadata));
    }

    /**
     * Pauses playback.
     *
     * @param instanceId the instance ID
     * @throws IllegalStateException if not currently playing
     * @since 0.1.0
     */
    public void pause(int instanceId) {
        lock.lock();
        try {
            if (transportState != TransportState.PLAYING) {
                throw new IllegalStateException("Not currently playing, state: " + transportState);
            }
            this.transportState = TransportState.PAUSED_PLAYBACK;
        } finally {
            lock.unlock();
        }
        fireEvent(new PlaybackEvent.PlayPaused(relTime));
    }

    /**
     * Stops playback.
     *
     * @param instanceId the instance ID
     * @since 0.1.0
     */
    public void stop(int instanceId) {
        lock.lock();
        try {
            if (transportState == TransportState.NO_MEDIA_PRESENT) {
                return;
            }
            this.transportState = TransportState.STOPPED;
            this.relTime = Duration.ZERO;
            this.absTime = Duration.ZERO;
        } finally {
            lock.unlock();
        }
        fireEvent(new PlaybackEvent.PlayStopped());
    }

    /**
     * Seeks to a position within the current media.
     *
     * @param instanceId the instance ID
     * @param mode       the seek mode
     * @param target     the seek target (time string for time modes, number for count/track modes)
     * @since 0.1.0
     */
    public void seek(int instanceId, SeekMode mode, String target) {
        lock.lock();
        try {
            if (transportState == TransportState.NO_MEDIA_PRESENT) {
                throw new IllegalStateException("No media present");
            }
            switch (mode) {
                case ABS_TIME, REL_TIME -> {
                    Duration seekPos = parseDuration(target);
                    this.relTime = seekPos;
                    this.absTime = seekPos;
                }
                case TRACK_NR -> this.currentTrack = Integer.parseInt(target);
                case ABS_COUNT -> {} // not commonly implemented
                case REL_COUNT -> {} // not commonly implemented
            }
        } finally {
            lock.unlock();
        }
        fireEvent(new PlaybackEvent.PositionChanged(relTime, trackDuration));
    }

    /**
     * Advances to the next track.
     *
     * @param instanceId the instance ID
     * @since 0.1.0
     */
    public void next(int instanceId) {
        lock.lock();
        try {
            if (currentTrack < nrTracks) {
                currentTrack++;
                relTime = Duration.ZERO;
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns to the previous track.
     *
     * @param instanceId the instance ID
     * @since 0.1.0
     */
    public void previous(int instanceId) {
        lock.lock();
        try {
            if (currentTrack > 1) {
                currentTrack--;
                relTime = Duration.ZERO;
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Sets the next URI to play after the current media completes (gapless playback).
     *
     * <p>When the current track completes, if a next URI has been set, the transport
     * will automatically transition to playing the next URI without going through
     * the STOPPED state.
     *
     * @param instanceId      the instance ID (typically 0)
     * @param nextUri         the URI of the next media resource
     * @param nextUriMetadata DIDL-Lite XML metadata for the next media
     * @since 0.1.0
     */
    public void setNextAVTransportURI(int instanceId, String nextUri, String nextUriMetadata) {
        lock.lock();
        try {
            this.nextUri = Objects.requireNonNull(nextUri, "nextUri must not be null");
            this.nextUriMetadata = nextUriMetadata != null ? nextUriMetadata : "";
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns the device capabilities for media playback.
     *
     * <p>Reports the supported playback and recording media types. For a network-based
     * media renderer, the primary play medium is {@code NETWORK}.
     *
     * @param instanceId the instance ID
     * @return a map containing PlayMedia, RecMedia, and RecQualityModes capabilities
     * @since 0.1.0
     */
    public DeviceCapabilities getDeviceCapabilities(int instanceId) {
        return new DeviceCapabilities("NETWORK,NONE", "NOT_IMPLEMENTED", "NOT_IMPLEMENTED");
    }

    /**
     * Returns the current transport settings (play mode, recording quality mode).
     *
     * @param instanceId the instance ID
     * @return the transport settings
     * @since 0.1.0
     */
    public TransportSettings getTransportSettings(int instanceId) {
        return new TransportSettings(playMode, "NOT_IMPLEMENTED");
    }

    /**
     * Sets the play mode for the transport.
     *
     * @param instanceId the instance ID
     * @param newMode    the play mode to set
     * @since 0.1.0
     */
    public void setPlayMode(int instanceId, PlayMode newMode) {
        Objects.requireNonNull(newMode, "newMode must not be null");
        this.playMode = newMode;
    }

    /**
     * Play mode for the AVTransport (how to handle track transitions).
     *
     * @since 0.1.0
     */
    public enum PlayMode {
        /** Normal playback order. */
        NORMAL("NORMAL"),
        /** Shuffle play (random order). */
        SHUFFLE("SHUFFLE"),
        /** Repeat the current track. */
        REPEAT_ONE("REPEAT_ONE"),
        /** Repeat all tracks. */
        REPEAT_ALL("REPEAT_ALL"),
        /** Random play (like shuffle). */
        RANDOM("RANDOM"),
        /** Direct play (one track only). */
        DIRECT_1("DIRECT_1"),
        /** Introduction mode (preview only). */
        INTRO("INTRO");

        private final String value;

        PlayMode(String value) {
            this.value = value;
        }

        /**
         * Returns the UPnP string value.
         *
         * @return the value string
         * @since 0.1.0
         */
        public String value() {
            return value;
        }

        /**
         * Parses a play mode from its string value.
         *
         * @param value the string value
         * @return the play mode
         * @since 0.1.0
         */
        public static PlayMode fromValue(String value) {
            for (PlayMode mode : values()) {
                if (mode.value.equals(value)) {
                    return mode;
                }
            }
            throw new IllegalArgumentException("Unknown play mode: " + value);
        }
    }

    /**
     * Device capabilities record.
     *
     * @param playMedia    comma-separated list of supported play media
     * @param recMedia     comma-separated list of supported recording media
     * @param recQualityModes comma-separated list of supported recording quality modes
     * @since 0.1.0
     */
    public record DeviceCapabilities(String playMedia, String recMedia, String recQualityModes) {
    }

    /**
     * Transport settings record.
     *
     * @param playMode       the current play mode
     * @param recQualityMode the current recording quality mode
     * @since 0.1.0
     */
    public record TransportSettings(PlayMode playMode, String recQualityMode) {
    }

    /**
     * Returns current transport information.
     *
     * @param instanceId the instance ID
     * @return the transport info
     * @since 0.1.0
     */
    public TransportInfo getTransportInfo(int instanceId) {
        return new TransportInfo(transportState, transportStatus, currentSpeed);
    }

    /**
     * Returns current position information.
     *
     * @param instanceId the instance ID
     * @return the position info
     * @since 0.1.0
     */
    public PositionInfo getPositionInfo(int instanceId) {
        return new PositionInfo(
                currentTrack, trackDuration, currentUriMetadata, currentUri,
                relTime, absTime, 0, 0
        );
    }

    /**
     * Returns current media information.
     *
     * @param instanceId the instance ID
     * @return the media info
     * @since 0.1.0
     */
    public MediaInfo getMediaInfo(int instanceId) {
        String playMedium = currentUri.isEmpty() ? "NONE" : "NETWORK";
        return new MediaInfo(
                nrTracks, mediaDuration, currentUri, currentUriMetadata,
                nextUri, nextUriMetadata, playMedium,
                "NOT_IMPLEMENTED", "NOT_IMPLEMENTED"
        );
    }

    /**
     * Updates the current playback position (called by the renderer's playback engine).
     *
     * @param position the current position
     * @param duration the total track duration
     * @since 0.1.0
     */
    public void updatePosition(Duration position, Duration duration) {
        this.relTime = position;
        this.absTime = position;
        this.trackDuration = duration;
        this.mediaDuration = duration;
        fireEvent(new PlaybackEvent.PositionChanged(position, duration));
    }

    /**
     * Signals that playback has completed naturally.
     *
     * <p>If a next URI has been set via {@link #setNextAVTransportURI}, the transport
     * will automatically transition to playing the next URI (gapless playback).
     *
     * @since 0.1.0
     */
    public void playbackCompleted() {
        lock.lock();
        try {
            if (!nextUri.isEmpty()) {
                // Gapless transition to next URI
                this.currentUri = nextUri;
                this.currentUriMetadata = nextUriMetadata;
                this.nextUri = "";
                this.nextUriMetadata = "";
                this.relTime = Duration.ZERO;
                this.absTime = Duration.ZERO;
                this.transportState = TransportState.PLAYING;
                fireEvent(new PlaybackEvent.PlayStarted(currentUri, currentUriMetadata));
                return;
            }
            this.transportState = TransportState.STOPPED;
        } finally {
            lock.unlock();
        }
        fireEvent(new PlaybackEvent.PlayCompleted());
    }

    /**
     * Adds a playback listener.
     *
     * @param listener the listener to add
     * @since 0.1.0
     */
    public void addPlaybackListener(PlaybackListener listener) {
        Objects.requireNonNull(listener, "listener must not be null");
        listeners.add(listener);
    }

    /**
     * Removes a playback listener.
     *
     * @param listener the listener to remove
     * @since 0.1.0
     */
    public void removePlaybackListener(PlaybackListener listener) {
        listeners.remove(listener);
    }

    /**
     * Returns the current transport state.
     *
     * @return the transport state
     * @since 0.1.0
     */
    public TransportState getTransportState() {
        return transportState;
    }

    /**
     * The SCPD model — the single source of truth for the service's SCPD
     * wire document: the generated XML is its serialization
     * ({@link ScpdDocument#toXml()}) and the CP side parses the served
     * document back into this same model ({@link ScpdDocument#parseXml(String)}).
     *
     * @since 0.1.0
     */
    public static final ScpdDocument SCPD = new ScpdDocument(List.of(
            new ActionDescription("SetAVTransportURI", List.of(
                    new ArgumentDescription("InstanceID", ArgumentDescription.DIRECTION_IN, "A_ARG_TYPE_InstanceID"),
                    new ArgumentDescription("CurrentURI", ArgumentDescription.DIRECTION_IN, "AVTransportURI"),
                    new ArgumentDescription("CurrentURIMetaData", ArgumentDescription.DIRECTION_IN, "AVTransportURIMetaData"))),
            new ActionDescription("Play", List.of(
                    new ArgumentDescription("InstanceID", ArgumentDescription.DIRECTION_IN, "A_ARG_TYPE_InstanceID"),
                    new ArgumentDescription("Speed", ArgumentDescription.DIRECTION_IN, "TransportPlaySpeed"))),
            new ActionDescription("Pause", List.of(
                    new ArgumentDescription("InstanceID", ArgumentDescription.DIRECTION_IN, "A_ARG_TYPE_InstanceID"))),
            new ActionDescription("Stop", List.of(
                    new ArgumentDescription("InstanceID", ArgumentDescription.DIRECTION_IN, "A_ARG_TYPE_InstanceID"))),
            new ActionDescription("Seek", List.of(
                    new ArgumentDescription("InstanceID", ArgumentDescription.DIRECTION_IN, "A_ARG_TYPE_InstanceID"),
                    new ArgumentDescription("Unit", ArgumentDescription.DIRECTION_IN, "A_ARG_TYPE_SeekMode"),
                    new ArgumentDescription("Target", ArgumentDescription.DIRECTION_IN, "A_ARG_TYPE_SeekTarget"))),
            new ActionDescription("Next", List.of(
                    new ArgumentDescription("InstanceID", ArgumentDescription.DIRECTION_IN, "A_ARG_TYPE_InstanceID"))),
            new ActionDescription("Previous", List.of(
                    new ArgumentDescription("InstanceID", ArgumentDescription.DIRECTION_IN, "A_ARG_TYPE_InstanceID"))),
            new ActionDescription("GetTransportInfo", List.of(
                    new ArgumentDescription("InstanceID", ArgumentDescription.DIRECTION_IN, "A_ARG_TYPE_InstanceID"),
                    new ArgumentDescription("CurrentTransportState", ArgumentDescription.DIRECTION_OUT, "TransportState"),
                    new ArgumentDescription("CurrentTransportStatus", ArgumentDescription.DIRECTION_OUT, "TransportStatus"),
                    new ArgumentDescription("CurrentSpeed", ArgumentDescription.DIRECTION_OUT, "TransportPlaySpeed"))),
            new ActionDescription("GetPositionInfo", List.of(
                    new ArgumentDescription("InstanceID", ArgumentDescription.DIRECTION_IN, "A_ARG_TYPE_InstanceID"),
                    new ArgumentDescription("Track", ArgumentDescription.DIRECTION_OUT, "CurrentTrack"),
                    new ArgumentDescription("TrackDuration", ArgumentDescription.DIRECTION_OUT, "CurrentTrackDuration"),
                    new ArgumentDescription("TrackMetaData", ArgumentDescription.DIRECTION_OUT, "CurrentTrackMetaData"),
                    new ArgumentDescription("TrackURI", ArgumentDescription.DIRECTION_OUT, "CurrentTrackURI"),
                    new ArgumentDescription("RelTime", ArgumentDescription.DIRECTION_OUT, "RelativeTimePosition"),
                    new ArgumentDescription("AbsTime", ArgumentDescription.DIRECTION_OUT, "AbsoluteTimePosition"),
                    new ArgumentDescription("RelCount", ArgumentDescription.DIRECTION_OUT, "RelativeCounterPosition"),
                    new ArgumentDescription("AbsCount", ArgumentDescription.DIRECTION_OUT, "AbsoluteCounterPosition"))),
            new ActionDescription("SetNextAVTransportURI", List.of(
                    new ArgumentDescription("InstanceID", ArgumentDescription.DIRECTION_IN, "A_ARG_TYPE_InstanceID"),
                    new ArgumentDescription("NextURI", ArgumentDescription.DIRECTION_IN, "NextAVTransportURI"),
                    new ArgumentDescription("NextURIMetaData", ArgumentDescription.DIRECTION_IN, "NextAVTransportURIMetaData"))),
            new ActionDescription("GetDeviceCapabilities", List.of(
                    new ArgumentDescription("InstanceID", ArgumentDescription.DIRECTION_IN, "A_ARG_TYPE_InstanceID"),
                    new ArgumentDescription("PlayMedia", ArgumentDescription.DIRECTION_OUT, "PossiblePlaybackStorageMedia"),
                    new ArgumentDescription("RecMedia", ArgumentDescription.DIRECTION_OUT, "PossibleRecordStorageMedia"),
                    new ArgumentDescription("RecQualityModes", ArgumentDescription.DIRECTION_OUT, "PossibleRecordQualityModes"))),
            new ActionDescription("GetTransportSettings", List.of(
                    new ArgumentDescription("InstanceID", ArgumentDescription.DIRECTION_IN, "A_ARG_TYPE_InstanceID"),
                    new ArgumentDescription("PlayMode", ArgumentDescription.DIRECTION_OUT, "CurrentPlayMode"),
                    new ArgumentDescription("RecQualityMode", ArgumentDescription.DIRECTION_OUT, "CurrentRecordQualityMode"))),
            new ActionDescription("GetMediaInfo", List.of(
                    new ArgumentDescription("InstanceID", ArgumentDescription.DIRECTION_IN, "A_ARG_TYPE_InstanceID"),
                    new ArgumentDescription("NrTracks", ArgumentDescription.DIRECTION_OUT, "NumberOfTracks"),
                    new ArgumentDescription("MediaDuration", ArgumentDescription.DIRECTION_OUT, "CurrentMediaDuration"),
                    new ArgumentDescription("CurrentURI", ArgumentDescription.DIRECTION_OUT, "AVTransportURI"),
                    new ArgumentDescription("CurrentURIMetaData", ArgumentDescription.DIRECTION_OUT, "AVTransportURIMetaData"),
                    new ArgumentDescription("NextURI", ArgumentDescription.DIRECTION_OUT, "NextAVTransportURI"),
                    new ArgumentDescription("NextURIMetaData", ArgumentDescription.DIRECTION_OUT, "NextAVTransportURIMetaData"),
                    new ArgumentDescription("PlayMedium", ArgumentDescription.DIRECTION_OUT, "PlaybackStorageMedium"),
                    new ArgumentDescription("RecordMedium", ArgumentDescription.DIRECTION_OUT, "RecordStorageMedium"),
                    new ArgumentDescription("WriteStatus", ArgumentDescription.DIRECTION_OUT, "RecordMediumWriteStatus")))),
            List.of(
                    StateVariableDescription.of("A_ARG_TYPE_InstanceID", "ui4", false),
                    new StateVariableDescription("A_ARG_TYPE_SeekMode", "string", false, null,
                            List.of("TRACK_NR", "ABS_TIME", "REL_TIME"), null, null, null),
                    StateVariableDescription.of("A_ARG_TYPE_SeekTarget", "string", false),
                    StateVariableDescription.of("TransportState", "string", true),
                    StateVariableDescription.of("TransportStatus", "string", false),
                    StateVariableDescription.of("TransportPlaySpeed", "string", false),
                    StateVariableDescription.of("AVTransportURI", "string", false),
                    StateVariableDescription.of("AVTransportURIMetaData", "string", false),
                    StateVariableDescription.of("CurrentTrack", "ui4", false),
                    StateVariableDescription.of("CurrentTrackDuration", "string", false),
                    StateVariableDescription.of("CurrentTrackMetaData", "string", false),
                    StateVariableDescription.of("CurrentTrackURI", "string", false),
                    StateVariableDescription.of("RelativeTimePosition", "string", false),
                    StateVariableDescription.of("AbsoluteTimePosition", "string", false),
                    StateVariableDescription.of("RelativeCounterPosition", "i4", false),
                    StateVariableDescription.of("AbsoluteCounterPosition", "i4", false),
                    StateVariableDescription.of("NumberOfTracks", "ui4", false),
                    StateVariableDescription.of("CurrentMediaDuration", "string", false),
                    StateVariableDescription.of("NextAVTransportURI", "string", false),
                    StateVariableDescription.of("NextAVTransportURIMetaData", "string", false),
                    StateVariableDescription.of("PlaybackStorageMedium", "string", false),
                    StateVariableDescription.of("RecordStorageMedium", "string", false),
                    StateVariableDescription.of("RecordMediumWriteStatus", "string", false),
                    StateVariableDescription.of("PossiblePlaybackStorageMedia", "string", false),
                    StateVariableDescription.of("PossibleRecordStorageMedia", "string", false),
                    StateVariableDescription.of("PossibleRecordQualityModes", "string", false),
                    new StateVariableDescription("CurrentPlayMode", "string", false, null,
                            List.of("NORMAL", "SHUFFLE", "REPEAT_ONE", "REPEAT_ALL"), null, null, null),
                    StateVariableDescription.of("CurrentRecordQualityMode", "string", false)));

    /**
     * Generates the SCPD XML for this service from {@link #SCPD}.
     *
     * @return the SCPD XML string
     * @since 0.1.0
     */
    public String generateScpd() {
        return SCPD.toXml();
    }

    private void fireEvent(PlaybackEvent event) {
        for (PlaybackListener listener : listeners) {
            try {
                listener.onPlaybackEvent(event);
            } catch (Exception e) {
                // Swallow listener exceptions to avoid disrupting playback
            }
        }
    }

    private Duration parseDuration(String target) {
        if (target == null || target.isEmpty()) {
            return Duration.ZERO;
        }
        return ssg.legoflow.upnp.mediaserver.ContentItem.parseDuration(target);
    }
}
