package ssg.legoflow.upnp.mediarenderer;

import ssg.legoflow.upnp.device.ActionDescription;
import ssg.legoflow.upnp.device.ArgumentDescription;
import ssg.legoflow.upnp.device.ScpdDocument;
import ssg.legoflow.upnp.device.StateVariableDescription;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * UPnP RenderingControl:1 service implementation.
 *
 * <p>Manages audio output settings (volume, mute) for a media renderer.
 * Supports multiple audio channels: Master, LF (Left Front), RF (Right Front).
 *
 * @since 0.1.0
 */
public class RenderingControl {

    /** UPnP service type for RenderingControl:1. */
    public static final String SERVICE_TYPE = "urn:schemas-upnp-org:service:RenderingControl:1";

    /** UPnP service ID for RenderingControl. */
    public static final String SERVICE_ID = "urn:upnp-org:serviceId:RenderingControl";

    /** Master audio channel. */
    public static final String CHANNEL_MASTER = "Master";

    /** Left Front audio channel. */
    public static final String CHANNEL_LF = "LF";

    /** Right Front audio channel. */
    public static final String CHANNEL_RF = "RF";

    /** Center Front audio channel. */
    public static final String CHANNEL_CF = "CF";

    /** Low Frequency Enhancement (subwoofer) audio channel. */
    public static final String CHANNEL_LFE = "LFE";

    /** Left Surround audio channel. */
    public static final String CHANNEL_LS = "LS";

    /** Right Surround audio channel. */
    public static final String CHANNEL_RS = "RS";

    /** All recognized audio channels. @since 0.1.0 */
    public static final List<String> ALL_CHANNELS = List.of(
            CHANNEL_MASTER, CHANNEL_LF, CHANNEL_RF, CHANNEL_CF,
            CHANNEL_LFE, CHANNEL_LS, CHANNEL_RS
    );

    /** Minimum volume level. */
    public static final int MIN_VOLUME = 0;

    /** Maximum volume level. */
    public static final int MAX_VOLUME = 100;

    /** Minimum brightness/contrast/color level. */
    public static final int MIN_IMAGE_CONTROL = 0;

    /** Maximum brightness/contrast/color level. */
    public static final int MAX_IMAGE_CONTROL = 100;

    private final Map<String, Integer> volumes = new ConcurrentHashMap<>();
    private final Map<String, Boolean> muteStates = new ConcurrentHashMap<>();
    private volatile int brightness = 50;
    private volatile int contrast = 50;
    private volatile int color = 50;
    private final List<PlaybackListener> listeners = new CopyOnWriteArrayList<>();

    /**
     * Creates a new RenderingControl service with default settings.
     *
     * @since 0.1.0
     */
    public RenderingControl() {
        for (String channel : ALL_CHANNELS) {
            volumes.put(channel, 50);
            muteStates.put(channel, false);
        }
    }

    /**
     * Returns the volume for the specified channel.
     *
     * @param instanceId the instance ID
     * @param channel    the audio channel
     * @return the volume level (0-100)
     * @since 0.1.0
     */
    public int getVolume(int instanceId, String channel) {
        Objects.requireNonNull(channel, "channel must not be null");
        return volumes.getOrDefault(channel, 50);
    }

    /**
     * Sets the volume for the specified channel.
     *
     * @param instanceId    the instance ID
     * @param channel       the audio channel
     * @param desiredVolume the desired volume level (0-100)
     * @throws IllegalArgumentException if volume is out of range
     * @since 0.1.0
     */
    public void setVolume(int instanceId, String channel, int desiredVolume) {
        Objects.requireNonNull(channel, "channel must not be null");
        if (desiredVolume < MIN_VOLUME || desiredVolume > MAX_VOLUME) {
            throw new IllegalArgumentException(
                    "Volume must be between " + MIN_VOLUME + " and " + MAX_VOLUME + ": " + desiredVolume);
        }
        volumes.put(channel, desiredVolume);
        boolean muted = muteStates.getOrDefault(channel, false);
        fireEvent(new PlaybackEvent.VolumeChanged(desiredVolume, muted));
    }

    /**
     * Returns the mute state for the specified channel.
     *
     * @param instanceId the instance ID
     * @param channel    the audio channel
     * @return true if muted
     * @since 0.1.0
     */
    public boolean getMute(int instanceId, String channel) {
        Objects.requireNonNull(channel, "channel must not be null");
        return muteStates.getOrDefault(channel, false);
    }

    /**
     * Sets the mute state for the specified channel.
     *
     * @param instanceId  the instance ID
     * @param channel     the audio channel
     * @param desiredMute true to mute, false to unmute
     * @since 0.1.0
     */
    public void setMute(int instanceId, String channel, boolean desiredMute) {
        Objects.requireNonNull(channel, "channel must not be null");
        muteStates.put(channel, desiredMute);
        int volume = volumes.getOrDefault(channel, 50);
        fireEvent(new PlaybackEvent.VolumeChanged(volume, desiredMute));
    }

    /**
     * Adds a playback listener for volume/mute change events.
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
     * Returns the current brightness level.
     *
     * @param instanceId the instance ID
     * @return the brightness level (0-100)
     * @since 0.1.0
     */
    public int getBrightness(int instanceId) {
        return brightness;
    }

    /**
     * Sets the brightness level.
     *
     * @param instanceId       the instance ID
     * @param desiredBrightness the desired brightness level (0-100)
     * @throws IllegalArgumentException if the value is out of range
     * @since 0.1.0
     */
    public void setBrightness(int instanceId, int desiredBrightness) {
        if (desiredBrightness < MIN_IMAGE_CONTROL || desiredBrightness > MAX_IMAGE_CONTROL) {
            throw new IllegalArgumentException(
                    "Brightness must be between " + MIN_IMAGE_CONTROL + " and " + MAX_IMAGE_CONTROL + ": " + desiredBrightness);
        }
        this.brightness = desiredBrightness;
    }

    /**
     * Returns the current contrast level.
     *
     * @param instanceId the instance ID
     * @return the contrast level (0-100)
     * @since 0.1.0
     */
    public int getContrast(int instanceId) {
        return contrast;
    }

    /**
     * Sets the contrast level.
     *
     * @param instanceId     the instance ID
     * @param desiredContrast the desired contrast level (0-100)
     * @throws IllegalArgumentException if the value is out of range
     * @since 0.1.0
     */
    public void setContrast(int instanceId, int desiredContrast) {
        if (desiredContrast < MIN_IMAGE_CONTROL || desiredContrast > MAX_IMAGE_CONTROL) {
            throw new IllegalArgumentException(
                    "Contrast must be between " + MIN_IMAGE_CONTROL + " and " + MAX_IMAGE_CONTROL + ": " + desiredContrast);
        }
        this.contrast = desiredContrast;
    }

    /**
     * Returns the current color saturation level.
     *
     * @param instanceId the instance ID
     * @return the color saturation level (0-100)
     * @since 0.1.0
     */
    public int getColor(int instanceId) {
        return color;
    }

    /**
     * Sets the color saturation level.
     *
     * @param instanceId   the instance ID
     * @param desiredColor the desired color saturation level (0-100)
     * @throws IllegalArgumentException if the value is out of range
     * @since 0.1.0
     */
    public void setColor(int instanceId, int desiredColor) {
        if (desiredColor < MIN_IMAGE_CONTROL || desiredColor > MAX_IMAGE_CONTROL) {
            throw new IllegalArgumentException(
                    "Color must be between " + MIN_IMAGE_CONTROL + " and " + MAX_IMAGE_CONTROL + ": " + desiredColor);
        }
        this.color = desiredColor;
    }

    /**
     * Returns the list of supported audio channel names.
     *
     * @return unmodifiable list of channel names
     * @since 0.1.0
     */
    public List<String> getSupportedChannels() {
        return ALL_CHANNELS;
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
            new ActionDescription("GetVolume", List.of(
                    new ArgumentDescription("InstanceID", ArgumentDescription.DIRECTION_IN, "A_ARG_TYPE_InstanceID"),
                    new ArgumentDescription("Channel", ArgumentDescription.DIRECTION_IN, "A_ARG_TYPE_Channel"),
                    new ArgumentDescription("CurrentVolume", ArgumentDescription.DIRECTION_OUT, "Volume"))),
            new ActionDescription("SetVolume", List.of(
                    new ArgumentDescription("InstanceID", ArgumentDescription.DIRECTION_IN, "A_ARG_TYPE_InstanceID"),
                    new ArgumentDescription("Channel", ArgumentDescription.DIRECTION_IN, "A_ARG_TYPE_Channel"),
                    new ArgumentDescription("DesiredVolume", ArgumentDescription.DIRECTION_IN, "Volume"))),
            new ActionDescription("GetMute", List.of(
                    new ArgumentDescription("InstanceID", ArgumentDescription.DIRECTION_IN, "A_ARG_TYPE_InstanceID"),
                    new ArgumentDescription("Channel", ArgumentDescription.DIRECTION_IN, "A_ARG_TYPE_Channel"),
                    new ArgumentDescription("CurrentMute", ArgumentDescription.DIRECTION_OUT, "Mute"))),
            new ActionDescription("SetMute", List.of(
                    new ArgumentDescription("InstanceID", ArgumentDescription.DIRECTION_IN, "A_ARG_TYPE_InstanceID"),
                    new ArgumentDescription("Channel", ArgumentDescription.DIRECTION_IN, "A_ARG_TYPE_Channel"),
                    new ArgumentDescription("DesiredMute", ArgumentDescription.DIRECTION_IN, "Mute"))),
            new ActionDescription("GetBrightness", List.of(
                    new ArgumentDescription("InstanceID", ArgumentDescription.DIRECTION_IN, "A_ARG_TYPE_InstanceID"),
                    new ArgumentDescription("CurrentBrightness", ArgumentDescription.DIRECTION_OUT, "Brightness"))),
            new ActionDescription("SetBrightness", List.of(
                    new ArgumentDescription("InstanceID", ArgumentDescription.DIRECTION_IN, "A_ARG_TYPE_InstanceID"),
                    new ArgumentDescription("DesiredBrightness", ArgumentDescription.DIRECTION_IN, "Brightness"))),
            new ActionDescription("GetContrast", List.of(
                    new ArgumentDescription("InstanceID", ArgumentDescription.DIRECTION_IN, "A_ARG_TYPE_InstanceID"),
                    new ArgumentDescription("CurrentContrast", ArgumentDescription.DIRECTION_OUT, "Contrast"))),
            new ActionDescription("SetContrast", List.of(
                    new ArgumentDescription("InstanceID", ArgumentDescription.DIRECTION_IN, "A_ARG_TYPE_InstanceID"),
                    new ArgumentDescription("DesiredContrast", ArgumentDescription.DIRECTION_IN, "Contrast"))),
            new ActionDescription("GetColor", List.of(
                    new ArgumentDescription("InstanceID", ArgumentDescription.DIRECTION_IN, "A_ARG_TYPE_InstanceID"),
                    new ArgumentDescription("CurrentColor", ArgumentDescription.DIRECTION_OUT, "ColorTemperature"))),
            new ActionDescription("SetColor", List.of(
                    new ArgumentDescription("InstanceID", ArgumentDescription.DIRECTION_IN, "A_ARG_TYPE_InstanceID"),
                    new ArgumentDescription("DesiredColor", ArgumentDescription.DIRECTION_IN, "ColorTemperature")))),
            List.of(
                    StateVariableDescription.of("A_ARG_TYPE_InstanceID", "ui4", false),
                    new StateVariableDescription("A_ARG_TYPE_Channel", "string", false, null,
                            List.of("Master", "LF", "RF", "CF", "LFE", "LS", "RS"), null, null, null),
                    new StateVariableDescription("Volume", "ui2", true, null, List.of(), "0", "100", "1"),
                    StateVariableDescription.of("Mute", "boolean", true),
                    new StateVariableDescription("Brightness", "ui2", true, null, List.of(), "0", "100", "1"),
                    new StateVariableDescription("Contrast", "ui2", true, null, List.of(), "0", "100", "1"),
                    new StateVariableDescription("ColorTemperature", "ui2", true, null, List.of(), "0", "100", "1")));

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
                // Swallow listener exceptions
            }
        }
    }
}
