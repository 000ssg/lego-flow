package ssg.legoflow.upnp.controlpoint;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import ssg.legoflow.upnp.mediaserver.ContentItem;
import ssg.legoflow.upnp.mediaserver.ContentItemType;
import ssg.legoflow.upnp.soap.SoapFault;
import ssg.legoflow.upnp.soap.SoapMessage;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.assertj.core.api.Assertions.*;

/**
 * Wire tests for the remote branch of {@link MediaRendererProxy}: every
 * typed playback/volume method drives a SOAP action to the loopback
 * endpoint (recording action + arguments), the DIDL-Lite metadata
 * generation of {@code playItem} (explicit protocol info and the
 * mime-inference arms), the {@code inferMimeType} mapping table, the
 * "action unavailable" fallbacks (UPnP fault 606 → -1/false), and the
 * GetPositionInfo/GetMediaInfo/GetTransportInfo output parsing.
 */
class MediaRendererProxyRemoteTest {

    private HttpServer server;
    private final List<String> actions = new CopyOnWriteArrayList<>();
    private final Map<String, Map<String, String>> lastArgs = new java.util.concurrent.ConcurrentHashMap<>();
    private final AtomicBoolean faultOnGetVolume = new AtomicBoolean(false);
    private final AtomicBoolean faultOnGetMute = new AtomicBoolean(false);

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            var body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            var request = SoapMessage.parseRequest(body);
            actions.add(exchange.getRequestURI().getPath() + "#" + request.actionName());
            lastArgs.put(request.actionName(), request.arguments());

            String response;
            if (faultOnGetVolume.get() && "GetVolume".equals(request.actionName())) {
                response = SoapMessage.serializeFault(new SoapFault(606, "Action not authorized"));
            } else if (faultOnGetMute.get() && "GetMute".equals(request.actionName())) {
                response = SoapMessage.serializeFault(new SoapFault(606, "Action not authorized"));
            } else {
                response = SoapMessage.response(request.serviceType(), request.actionName(),
                        outputsFor(request.actionName())).serializeResponse();
            }
            var bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/xml; charset=\"UTF-8\"");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
    }

    private static Map<String, String> outputsFor(String action) {
        return switch (action) {
            case "GetVolume" -> Map.of("CurrentVolume", "42");
            case "GetMute" -> Map.of("CurrentMute", "true");
            case "GetTransportInfo" -> Map.of("CurrentTransportState", "PLAYING");
            case "GetPositionInfo" -> Map.of(
                    "Track", "2", "TrackDuration", "1:02:03",
                    "TrackURI", "http://media/song.mp3",
                    "RelTime", "0:00:30", "AbsTime", "1:00:00",
                    "RelCount", "5", "AbsCount", "7");
            case "GetMediaInfo" -> Map.of(
                    "NrTracks", "3", "MediaDuration", "0:03:30",
                    "CurrentURI", "http://media/a.mp3", "PlayMedium", "NONE");
            default -> Map.of();
        };
    }

    /** A remote renderer: AVTransport + RenderingControl services. */
    private MediaRendererProxy renderer() {
        var base = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
        var xml = """
                <?xml version="1.0"?>
                <root xmlns="urn:schemas-upnp-org:device-1-0">
                <specVersion><major>1</major><minor>0</minor></specVersion>
                <device>
                <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>
                <friendlyName>Rig Renderer</friendlyName>
                <manufacturer>Rig</manufacturer>
                <modelName>Rig</modelName>
                <UDN>uuid:renderer-remote</UDN>
                <serviceList>
                <service>
                <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
                <serviceId>urn:upnp-org:serviceId:AVTransport</serviceId>
                <SCPDURL>/avt.xml</SCPDURL>
                <controlURL>avt/control</controlURL>
                <eventSubURL>/avt/event</eventSubURL>
                </service>
                <service>
                <serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType>
                <serviceId>urn:upnp-org:serviceId:RenderingControl</serviceId>
                <SCPDURL>/rc.xml</SCPDURL>
                <controlURL>rc/control</controlURL>
                <eventSubURL>/rc/event</eventSubURL>
                </service>
                </serviceList>
                </device>
                </root>
                """;
        return new MediaRendererProxy("uuid:renderer-remote", "Rig Renderer",
                url(base), xml);
    }

    @Test
    void playItemSendsSetUriAndPlayWithDidlMetadata() {
        var p = renderer();
        var item = new ContentItem("1", "0", "Song", ContentItemType.AUDIO_ITEM);
        item.setResourceUrl(url("http://media/song.mp3"));

        p.playItem(item);

        // SetAVTransportURI first (with the DIDL metadata), then Play.
        assertThat(actions).containsExactly(
                "/avt/control#SetAVTransportURI", "/avt/control#Play");
        var setUri = lastArgs.get("SetAVTransportURI");
        assertThat(setUri).containsEntry("InstanceID", "0");
        assertThat(setUri).containsEntry("CurrentURI", "http://media/song.mp3");
        assertThat(setUri.get("CurrentURIMetaData"))
                .contains("Song")
                .as("the DIDL metadata carries the item title")
                .contains("audio/mpeg")
                .as("the .mp3 extension inferred the MIME type");
        assertThat(lastArgs.get("Play")).containsEntry("Speed", "1");
    }

    @Test
    void playItemWithMimeQueryParameterUsesTheQueryMime() {
        var p = renderer();
        var item = new ContentItem("2", "0", "Stream", ContentItemType.VIDEO_ITEM);
        item.setResourceUrl(url("http://media/stream?mime=video/x-matroska"));

        p.playItem(item);

        assertThat(lastArgs.get("SetAVTransportURI").get("CurrentURIMetaData"))
                .contains("video/x-matroska");
    }

    @Test
    void playItemWithoutResourceUrlStillPlays() {
        var p = renderer();
        var item = new ContentItem("3", "0", "NoUrl", ContentItemType.GENERIC_ITEM);

        assertThatCode(() -> p.playItem(item)).doesNotThrowAnyException();
        assertThat(actions).containsExactly(
                "/avt/control#SetAVTransportURI", "/avt/control#Play");
        assertThat(lastArgs.get("SetAVTransportURI")).containsEntry("CurrentURI", "");
    }

    @Test
    void transportControlsHitTheAvTransportControlUrl() {
        var p = renderer();
        p.play();
        p.pause();
        p.stop();
        p.seek(Duration.ofSeconds(90));
        p.next();
        p.previous();

        assertThat(actions).containsExactly(
                "/avt/control#Play", "/avt/control#Pause", "/avt/control#Stop",
                "/avt/control#Seek", "/avt/control#Next", "/avt/control#Previous");
        assertThat(lastArgs.get("Seek"))
                .containsEntry("Unit", "REL_TIME")
                .containsEntry("Target", "0:01:30");
    }

    @Test
    void volumeAndMuteRoundTrip() {
        var p = renderer();
        assertThat(p.getVolume()).isEqualTo(42);
        assertThat(p.getMute()).isTrue();
        p.setVolume(10);
        p.setMute(false);

        assertThat(actions).containsExactly(
                "/rc/control#GetVolume", "/rc/control#GetMute",
                "/rc/control#SetVolume", "/rc/control#SetMute");
        assertThat(lastArgs.get("GetVolume")).containsEntry("Channel", "Master");
        assertThat(lastArgs.get("SetVolume")).containsEntry("DesiredVolume", "10");
        assertThat(lastArgs.get("SetMute")).containsEntry("DesiredMute", "false");
    }

    @Test
    void unauthorizedVolumeAndMuteFallBack() {
        var p = renderer();
        faultOnGetVolume.set(true);
        faultOnGetMute.set(true);
        assertThat(p.getVolume()).as("a 606 fault is an unavailable action, not an error").isEqualTo(-1);
        assertThat(p.getMute()).isFalse();
    }

    @Test
    void transportStatePositionAndMediaInfoAreParsed() {
        var p = renderer();
        assertThat(p.getTransportState().value()).isEqualTo("PLAYING");

        var pos = p.getPosition();
        assertThat(pos.track()).isEqualTo(2);
        assertThat(pos.trackDuration()).isEqualTo(Duration.ofSeconds(3723));
        assertThat(pos.trackUri()).isEqualTo("http://media/song.mp3");
        assertThat(pos.relTime()).isEqualTo(Duration.ofSeconds(30));
        assertThat(pos.absTime()).isEqualTo(Duration.ofHours(1));
        assertThat(pos.relCount()).isEqualTo(5);
        assertThat(pos.absCount()).isEqualTo(7);

        var media = p.getMediaInfo();
        assertThat(media.nrTracks()).isEqualTo(3);
        assertThat(media.mediaDuration()).isEqualTo(Duration.ofSeconds(210));
        assertThat(media.currentUri()).isEqualTo("http://media/a.mp3");
        assertThat(media.playMedium()).isEqualTo("NONE");
        assertThat(actions).contains(
                "/avt/control#GetTransportInfo", "/avt/control#GetPositionInfo",
                "/avt/control#GetMediaInfo");
    }

    @Test
    void subscribeTransportEventsOnARemoteDeviceMakesARealGenaSubscription() {
        var p = renderer();
        // The recording endpoint is a SOAP endpoint, not a GENA server — it
        // cannot answer a SUBSCRIBE with a SID, so the subscription must fail
        // LOUDLY (the pre-completion contract was a silent no-op). The wire
        // round trip against a real device is covered by
        // MediaRendererProxyGenaTest.
        assertThatThrownBy(() -> p.subscribeTransportEvents(e -> { }))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("GENA");
        assertThat(p.isTransportEventsSubscribed()).isFalse();
    }

    @Test
    void inferMimeTypeCoversTheMappingTable() {
        // mime= query parameter (the MiniDLNA/ReadyMedia form).
        assertThat(MediaRendererProxy.inferMimeType("http://m/x?mime=video/x-matroska"))
                .isEqualTo("video/x-matroska");
        assertThat(MediaRendererProxy.inferMimeType("http://m/x?mime=audio/flac&other=1"))
                .isEqualTo("audio/flac");
        // Extension mapping, one representative per MIME family.
        assertThat(MediaRendererProxy.inferMimeType("http://m/a.mp4")).isEqualTo("video/mp4");
        assertThat(MediaRendererProxy.inferMimeType("http://m/a.MKV")).isEqualTo("video/x-matroska");
        assertThat(MediaRendererProxy.inferMimeType("http://m/a.avi")).isEqualTo("video/x-msvideo");
        assertThat(MediaRendererProxy.inferMimeType("http://m/a.wmv")).isEqualTo("video/x-ms-wmv");
        assertThat(MediaRendererProxy.inferMimeType("http://m/a.mov")).isEqualTo("video/quicktime");
        assertThat(MediaRendererProxy.inferMimeType("http://m/a.ts")).isEqualTo("video/mp2t");
        assertThat(MediaRendererProxy.inferMimeType("http://m/a.flv")).isEqualTo("video/x-flv");
        assertThat(MediaRendererProxy.inferMimeType("http://m/a.webm")).isEqualTo("video/webm");
        assertThat(MediaRendererProxy.inferMimeType("http://m/a.mp3")).isEqualTo("audio/mpeg");
        assertThat(MediaRendererProxy.inferMimeType("http://m/a.flac")).isEqualTo("audio/flac");
        assertThat(MediaRendererProxy.inferMimeType("http://m/a.wav")).isEqualTo("audio/wav");
        assertThat(MediaRendererProxy.inferMimeType("http://m/a.wma")).isEqualTo("audio/x-ms-wma");
        assertThat(MediaRendererProxy.inferMimeType("http://m/a.aac")).isEqualTo("audio/mp4");
        assertThat(MediaRendererProxy.inferMimeType("http://m/a.ogg")).isEqualTo("audio/ogg");
        assertThat(MediaRendererProxy.inferMimeType("http://m/a.jpg")).isEqualTo("image/jpeg");
        assertThat(MediaRendererProxy.inferMimeType("http://m/a.png")).isEqualTo("image/png");
        assertThat(MediaRendererProxy.inferMimeType("http://m/a.gif")).isEqualTo("image/gif");
        assertThat(MediaRendererProxy.inferMimeType("http://m/a.bmp")).isEqualTo("image/bmp");
        // Query string stripped before the extension check; unknown → null.
        assertThat(MediaRendererProxy.inferMimeType("http://m/a.mp3?v=1")).isEqualTo("audio/mpeg");
        assertThat(MediaRendererProxy.inferMimeType("http://m/archive.tar")).isNull();
        assertThat(MediaRendererProxy.inferMimeType(null)).isNull();
        assertThat(MediaRendererProxy.inferMimeType("")).isNull();
    }

    private static URL url(String s) {
        try {
            return new URL(s);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }
}
