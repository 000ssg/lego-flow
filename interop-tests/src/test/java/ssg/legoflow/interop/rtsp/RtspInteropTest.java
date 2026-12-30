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
 *   <li>PLAY/TEARDOWN target the base URL with the Session header;
 *   <li>PLAY's RTP-Info entry is URL-ONLY until the stream's format has
 *       sent its first packet to a reader (gortsplib v5.8.0
 *       {@code rtpInfoEntry} returns nil before {@code firstSent}; the
 *       writer starts only after the PLAY response is sent) — a fresh
 *       stream's first PLAY answers 200 OK with no seq=/rtptime=;
 *   <li>RTP-Info is set only on the PrePlay→Play transition (a re-PLAY on
 *       the same session answers 200 WITHOUT the header), so the full
 *       entry is driven by a LATE-JOINING client — whose first client must
 *       keep playing, or the stream's firstSent resets.</li>
 * </ul>
 *
 * <p>Requires: docker compose -f interop-tests/docker-compose.infra.yml up -d
 *
 * <p>Configuration via system properties:
 *   interop.rtsp.host (default: 127.0.0.1)
 *   interop.rtsp.port (default: 8554)
 *   interop.rtsp.path (default: testsrc)
 */
@Tag("interop-infra")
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

        // First PLAY on a FRESH stream: gortsplib (v5.8.0, the version
        // mediamtx 1.23.0 pins) builds the RTP-Info entry from
        // serverStreamFormat.rtpInfoEntry(now), which returns nil until the
        // format has sent its FIRST packet to a reader (firstSent) — and
        // generateRTPInfo falls back to a URL-only entry. The session's
        // writer starts only AFTER the PLAY response is sent
        // (chAsyncStartWriter), so the first PLAY of a freshly created
        // stream deterministically answers 200 OK with RTP-Info carrying
        // the media URL but NO seq=/rtptime= (CI 138133924006: fresh
        // container, first reader ever, exactly that value). The header
        // itself is always present on a 200 PLAY (RFC 2326 §10.8) — pin
        // the always-present part now, then drive the full entry.
        RtspResponse play = client.play();
        assertThat(play.status()).isEqualTo(RtspStatus.OK);
        String rtpInfo = play.headers().first("RTP-Info").orElse("");
        assertThat(rtpInfo)
                .as("PLAY 200 must carry an RTP-Info header with the media URL")
                .contains("url=" + baseUri + "/" + control.group(1));

        // The full entry (url=,seq=,rtptime=) is what a reader joining
        // AFTER the stream is flowing gets — gortsplib sets RTP-Info only
        // on the PrePlay→Play transition (server_session.go: the header is
        // built inside the state-flip block; a re-PLAY on the same session
        // answers 200 WITHOUT the header), so it is driven with LATE-
        // JOINING clients (each a fresh session whose first PLAY carries
        // the header). The first client keeps playing meanwhile: if every
        // reader of the stream left, the stream-format object would be
        // destroyed and firstSent reset to false (url-only again).
        // 30 s budget on the D-38 scale; the last value is the diagnostic.
        long deadline = System.currentTimeMillis() + 30_000;
        while (!(rtpInfo.contains("seq=") && rtpInfo.contains("rtptime="))) {
            assertThat(System.currentTimeMillis() < deadline)
                    .as("a reader joining after packets flow must get seq=/rtptime=; "
                            + "last value: " + rtpInfo)
                    .isTrue();
            RtspClient late = newClient();
            try {
                late.setup("RTP/AVP;unicast;client_port=8100-8101;interleaved=0-1", mediaUri);
                RtspResponse latePlay = late.play();
                assertThat(latePlay.status()).isEqualTo(RtspStatus.OK);
                rtpInfo = latePlay.headers().first("RTP-Info").orElse("");
            } finally {
                late.close();
                openClients.remove(late);
            }
            Thread.sleep(500);
        }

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
