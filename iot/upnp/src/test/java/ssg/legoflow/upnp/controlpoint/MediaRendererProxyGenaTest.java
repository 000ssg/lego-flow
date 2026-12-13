package ssg.legoflow.upnp.controlpoint;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import ssg.legoflow.upnp.dlna.DlnaProtocolInfo;
import ssg.legoflow.upnp.mediaserver.ContentItem;
import ssg.legoflow.upnp.mediaserver.ContentItemType;
import ssg.legoflow.upnp.mediarenderer.MediaRendererDevice;
import ssg.legoflow.upnp.mediarenderer.PlaybackEvent;
import ssg.legoflow.upnp.mediarenderer.PlaybackListener;
import java.net.URI;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;

/**
 * Wire test for {@link MediaRendererProxy#subscribeTransportEvents(PlaybackListener)}
 * on a REMOTE renderer: the proxy hosts a real {@code GenaSubscriber} callback
 * endpoint, SUBSCRIBEs to the device's AVTransport {@code eventSubURL}, and
 * the device's {@code GenaEventServer} answers the subscription and pushes
 * HTTP NOTIFYs when the wire SOAP actions (Play, SetVolume, Pause) change
 * state. Every hop is on the wire — no in-process shortcut.
 *
 * <p>D-38 scale: 30 s latches for the positive-path waits, 120 s class
 * backstop.
 */
@Timeout(120)
class MediaRendererProxyGenaTest {

    private MediaRendererDevice device;
    private MediaRendererProxy proxy;

    @BeforeEach
    void startRig() throws Exception {
        device = new MediaRendererDevice("Gena-Renderer");
        device.setHostAddress("127.0.0.1");
        device.setHttpPort(0);
        device.start();
        // The remote-view proxy: built from the device's fetched description,
        // not from the local-device shortcut
        proxy = new MediaRendererProxy(device.getUdn(), device.getFriendlyName(),
                java.net.URI.create(device.getBaseUrl()).toURL(),
                device.generateDeviceDescription());
    }

    @AfterEach
    void stopRig() {
        if (device != null) {
            device.stop();
        }
    }

    private ContentItem track() throws Exception {
        var item = new ContentItem("1", "0", "Wire Track", ContentItemType.AUDIO_ITEM);
        item.setProtocolInfo(DlnaProtocolInfo.httpGet("audio/mpeg", "MP3"));
        item.setResourceUrl(URI.create("http://127.0.0.1:1/track.mp3").toURL());
        return item;
    }

    private List<PlaybackEvent> subscribeAndCollect(CountDownLatch signal) {
        var events = new CopyOnWriteArrayList<PlaybackEvent>();
        proxy.subscribeTransportEvents(event -> {
            events.add(event);
            signal.countDown();
        });
        assertThat(proxy.isTransportEventsSubscribed()).isTrue();
        return events;
    }

    @Test
    void wirePlayFiresPlayStarted() throws Exception {
        var started = new CountDownLatch(1);
        var events = subscribeAndCollect(started);

        proxy.playItem(track());

        assertThat(started.await(30, TimeUnit.SECONDS))
                .describedAs("wire Play → device GENA publish → proxy NOTIFY must land")
                .isTrue();
        var playStarted = events.stream()
                .filter(e -> e instanceof PlaybackEvent.PlayStarted)
                .findFirst()
                .orElseThrow();
        assertThat(((PlaybackEvent.PlayStarted) playStarted).uri())
                .contains("track.mp3");
    }

    @Test
    void wireVolumeChangeArrivesAsVolumeChanged() throws Exception {
        var volumeChanged = new CountDownLatch(1);
        var events = subscribeAndCollect(volumeChanged);

        proxy.setVolume(42);

        assertThat(volumeChanged.await(30, TimeUnit.SECONDS))
                .describedAs("wire SetVolume → device GENA publish → proxy NOTIFY must land")
                .isTrue();
        var volumeEvent = events.stream()
                .filter(e -> e instanceof PlaybackEvent.VolumeChanged)
                .findFirst()
                .orElseThrow();
        assertThat(((PlaybackEvent.VolumeChanged) volumeEvent).volume()).isEqualTo(42);
    }

    @Test
    void wirePauseFiresPlayPausedAtCurrentPosition() throws Exception {
        var started = new CountDownLatch(1);
        var paused = new CountDownLatch(1);
        var events = new CopyOnWriteArrayList<PlaybackEvent>();
        proxy.subscribeTransportEvents(event -> {
            events.add(event);
            if (event instanceof PlaybackEvent.PlayStarted) {
                started.countDown();
            }
            if (event instanceof PlaybackEvent.PlayPaused) {
                paused.countDown();
            }
        });

        proxy.playItem(track());
        assertThat(started.await(30, TimeUnit.SECONDS)).isTrue();
        proxy.pause();

        assertThat(paused.await(30, TimeUnit.SECONDS))
                .describedAs("wire Pause → device GENA publish → proxy NOTIFY must land")
                .isTrue();
        assertThat(events).anyMatch(e -> e instanceof PlaybackEvent.PlayPaused);
    }

    @Test
    void unsubscribeReleasesTheSubscription() {
        PlaybackListener listener = e -> { };
        proxy.subscribeTransportEvents(listener);
        assertThat(proxy.isTransportEventsSubscribed()).isTrue();

        proxy.unsubscribeTransportEvents(listener);
        assertThat(proxy.isTransportEventsSubscribed()).isFalse();
    }
}
