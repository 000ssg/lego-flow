package ssg.legoflow.interop.rtsp;

import org.junit.jupiter.api.*;
import ssg.legoflow.media.rtsp.client.RtspClient;
import ssg.legoflow.media.rtsp.client.RtspConnection;
import ssg.legoflow.media.rtsp.client.SetupResult;
import ssg.legoflow.media.rtsp.protocol.RtspMethod;
import ssg.legoflow.media.rtsp.protocol.RtspRequest;
import ssg.legoflow.media.rtsp.protocol.RtspResponse;
import ssg.legoflow.media.rtsp.protocol.RtspStatus;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Interoperability test: Lego Flow RTSP client ↔ MediaMTX (gortsplib).
 *
 * <p>Reference stack: the {@code mediamtx} container serves RTSP on 8554;
 * the {@code ffmpeg} container publishes an endless lavfi test pattern into
 * it over RTMP (mediamtx has no built-in test source in release builds).
 *
 * <p>The client runs the SOCKET-branch path ({@link RtspConnection} over
 * real TCP — the standalone placeholder path of {@code RtspClient} does no
 * networking and is test-only).
 *
 * <p>Verified gortsplib contract (mediamtx 1.23.0, raw probes):
 * <ul>
 *   <li>SETUP targets the media control URL ({@code a=control:trackID=0}
 *       from the DESCRIBE SDP) — the base path URL gets 400;
 *   <li>SETUP's Transport header must carry {@code client_port} (even for
 *       interleaved) — without it 400;
 *   <li>PLAY/TEARDOWN target the base URL with the Session header.</li>
 * </ul>
 *
 * <p>Requires: docker compose -f interop-tests/docker-compose.rest-infra.yml up -d
 *
 * <p>Configuration via system properties:
 *   interop.rtsp.host (default: 127.0.0.1)
 *   interop.rtsp.port (default: 8554)
 *   interop.rtsp.path (default: testsrc)
 */
@Tag("interop-rest-infra")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RtspInteropTest {

    private final String host = System.getProperty("interop.rtsp.host", "127.0.0.1");
    private final int port = Integer.parseInt(System.getProperty("interop.rtsp.port", "8554"));
    private final String path = System.getProperty("interop.rtsp.path", "testsrc");
    private final String baseUri = "rtsp://" + host + ":" + port + "/" + path;

    /** 30 s scale (D-38): the published stream must be online within this. */
    private static final Duration STREAM_ONLINE_BUDGET = Duration.ofSeconds(30);

    private final List<AutoCloseable> openClients = new ArrayList<>();

    @AfterEach
    void closeClients() {
        for (var client : openClients) {
            try { client.close(); } catch (Exception ignored) { }
        }
        openClients.clear();
    }

    private RtspClient newClient() throws Exception {
        RtspConnection connection = new RtspConnection(host, port,
                Duration.ofSeconds(10), Duration.ofSeconds(10));
        RtspClient client = new RtspClient(baseUri, connection);
        openClients.add(client);
        return client;
    }

    /**
     * Retries DESCRIBE until the published stream is online (the ffmpeg
     * publisher and mediamtx race at container start-up).
     */
    private RtspResponse describeUntilOnline() throws Exception {
        long deadline = System.currentTimeMillis() + STREAM_ONLINE_BUDGET.toMillis();
        RtspResponse last = null;
        while (System.currentTimeMillis() < deadline) {
            RtspClient client = newClient();
            try {
                last = client.describe();
                if (last.status() == RtspStatus.OK) {
                    return last;
                }
            } finally {
                client.close();
                openClients.remove(client);
            }
            Thread.sleep(500);
        }
        throw new AssertionError("mediamtx stream '" + path + "' not online within "
                + STREAM_ONLINE_BUDGET + " (last response: " + last + ")");
    }

    @Test
    void testOptions() throws Exception {
        describeUntilOnline();
        RtspClient client = newClient();
        RtspResponse response = client.options();
        assertThat(response.status()).isEqualTo(RtspStatus.OK);
        assertThat(response.headers().first("Public").orElse(""))
                .contains("DESCRIBE", "SETUP", "PLAY", "TEARDOWN");
    }

    @Test
    void testDescribeReturnsSdp() throws Exception {
        RtspResponse response = describeUntilOnline();
        assertThat(response.status()).isEqualTo(RtspStatus.OK);
        assertThat(response.headers().first("Content-Type").orElse(""))
                .contains("application/sdp");
        String sdp = response.bodyAsString();
        assertThat(sdp).contains("v=0");
        assertThat(sdp).contains("m=video");
        assertThat(sdp).contains("a=rtpmap:");
    }

    @Test
    void testSessionFlowSetupPlayTeardown() throws Exception {
        RtspResponse describe = describeUntilOnline();
        RtspClient client = newClient();

        // The media control URL comes from the SDP (a=control:trackID=0)
        Matcher control = Pattern.compile("a=control:(\\S+)").matcher(describe.bodyAsString());
        assertThat(control.find()).as("SDP must carry a=control for the media track").isTrue();
        URI mediaUri = URI.create(baseUri + "/" + control.group(1));

        // gortsplib requires client_port in the Transport header
        SetupResult setup = client.setup(
                "RTP/AVP;unicast;client_port=8000-8001;interleaved=0-1", mediaUri);
        assertThat(setup.sessionId()).isNotBlank();
        assertThat(setup.timeout()).isPositive();
        assertThat(setup.transport().toString()).contains("server_port");

        RtspResponse play = client.play();
        assertThat(play.status()).isEqualTo(RtspStatus.OK);
        assertThat(play.headers().first("RTP-Info").orElse(""))
                .contains("seq=", "rtptime=");

        RtspResponse teardown = client.teardown();
        assertThat(teardown.status()).isEqualTo(RtspStatus.OK);
    }

    @Test
    void testSetupToBaseUriIsRejected() throws Exception {
        // Pins the gortsplib contract: SETUP to the base (session) URL is a
        // 400 — the media control URL (a=control) is mandatory.
        describeUntilOnline();
        RtspConnection connection = new RtspConnection(host, port,
                Duration.ofSeconds(10), Duration.ofSeconds(10));
        openClients.add(connection);
        RtspRequest request = RtspRequest.builder(RtspMethod.SETUP, URI.create(baseUri))
                .cseq(1)
                .transport("RTP/AVP;unicast;client_port=8000-8001;interleaved=0-1")
                .userAgent("LegoFlow-RTSP-Client/2.0")
                .build();
        connection.send(request);
        RtspResponse response = connection.receive();
        assertThat(response.status()).isEqualTo(RtspStatus.BAD_REQUEST);
    }
}
