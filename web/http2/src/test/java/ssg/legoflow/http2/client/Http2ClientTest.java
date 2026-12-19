package ssg.legoflow.http2.client;

import ssg.legoflow.http.core.*;
import ssg.legoflow.http2.config.Http2Config;
import ssg.legoflow.http2.connection.Http2Settings;
import ssg.legoflow.http2.frame.Http2Flags;
import ssg.legoflow.http2.frame.Http2Frame;
import ssg.legoflow.http2.frame.Http2FrameType;
import ssg.legoflow.http2.hpack.HpackDecoder;
import ssg.legoflow.http2.stream.Http2Stream;
import ssg.legoflow.http2.stream.Http2StreamState;
import org.junit.jupiter.api.Test;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import static org.assertj.core.api.Assertions.*;

/**
 * Tests for {@link Http2Client} — the frame-building request path and the
 * response reconstruction. Pure in-memory: the client emits/accepts frames
 * without any transport, so every assertion is deterministic.
 */
class Http2ClientTest {

    @Test
    void testSendRequestBeforeConnectThrows() {
        var client = new Http2Client(new Http2Config());

        assertThatThrownBy(() -> client.sendRequest(HttpRequest.of(HttpMethod.GET, "/")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Not connected");
    }

    @Test
    void testConnectBuildsClientConnection() {
        var client = new Http2Client(new Http2Config()
                .maxConcurrentStreams(100)
                .maxFrameSize(16384) // RFC 7540 minimum
                .enablePush(false));

        var conn = client.connect();

        assertThat(conn).isSameAs(client.connection());
        assertThat(conn.localSettings().get(Http2Settings.MAX_CONCURRENT_STREAMS)).isEqualTo(100);
        assertThat(conn.localSettings().maxFrameSize()).isEqualTo(16384);
        assertThat(conn.localSettings().get(Http2Settings.ENABLE_PUSH)).isEqualTo(0);
    }

    @Test
    void testSendRequestGetNoBody() {
        var client = new Http2Client(new Http2Config());
        client.connect();

        var request = HttpRequest.of(HttpMethod.GET, "/api/items");
        request.getHeaders().set(HttpHeaders.HOST, "example.com");
        request.getHeaders().set("connection", "upgrade");        // hop-by-hop: filtered
        request.getHeaders().set("transfer-encoding", "chunked"); // hop-by-hop: filtered
        request.getHeaders().add("x-trace", "abc");

        var frames = client.sendRequest(request);

        assertThat(frames).hasSize(1);
        var headers = frames.get(0);
        assertThat(headers.type()).isEqualTo(Http2FrameType.HEADERS);
        assertThat(headers.hasFlag(Http2Flags.END_STREAM)).isTrue();
        assertThat(headers.hasFlag(Http2Flags.END_HEADERS)).isTrue();

        var decoded = new HpackDecoder()
                .decodeToHttpHeaders(headers.payload().duplicate());
        assertThat(decoded.get(":method")).isEqualTo("GET");
        assertThat(decoded.get(":path")).isEqualTo("/api/items");
        assertThat(decoded.get(":scheme")).isEqualTo("https");
        assertThat(decoded.get(":authority")).isEqualTo("example.com");
        assertThat(decoded.get("x-trace")).isEqualTo("abc");
        assertThat(decoded.names()).doesNotContain("connection", "transfer-encoding");
        assertThat(decoded.get("host")).isNull();

        // A body-less request half-closes the stream locally
        var stream = client.connection().streamManager()
                .getStream(headers.streamId());
        assertThat(stream.state()).isEqualTo(Http2StreamState.HALF_CLOSED_LOCAL);
    }

    @Test
    void testSendRequestWithBodyChunksDataFrames() {
        // The RFC 7540 minimum frame size (16384) with a 40000-byte body
        // forces the chunking loop to emit three DATA frames
        var client = new Http2Client(new Http2Config().maxFrameSize(16384));
        client.connect();

        var request = HttpRequest.of(HttpMethod.POST, "/upload");
        request.setBody(ByteBuffer.wrap(new byte[40000]));

        var frames = client.sendRequest(request);

        // 1 HEADERS (END_STREAM off) + 3 DATA chunks (16384 + 16384 + 7232)
        assertThat(frames).hasSize(4);
        var head = frames.get(0);
        assertThat(head.type()).isEqualTo(Http2FrameType.HEADERS);
        assertThat(head.hasFlag(Http2Flags.END_STREAM)).isFalse();

        for (int i = 1; i < frames.size(); i++) {
            assertThat(frames.get(i).type()).isEqualTo(Http2FrameType.DATA);
            assertThat(frames.get(i).streamId()).isEqualTo(head.streamId());
        }
        assertThat(frames.get(1).payloadLength()).isEqualTo(16384);
        assertThat(frames.get(2).payloadLength()).isEqualTo(16384);
        assertThat(frames.get(3).payloadLength()).isEqualTo(7232);
        assertThat(frames.get(3).hasFlag(Http2Flags.END_STREAM)).isTrue();
    }

    @Test
    void testBuildResponse() {
        var client = new Http2Client(new Http2Config());

        var stream = new Http2Stream(1, 65535);
        stream.headers().set(":status", "200");
        stream.headers().set("content-type", "text/plain");
        stream.headers().set(":x-internal", "pseudo-headers are filtered");
        stream.addData(ByteBuffer.wrap("hello h2".getBytes(StandardCharsets.UTF_8)));

        var response = client.buildResponse(stream);

        assertThat(response.getStatus()).isEqualTo(HttpStatus.OK);
        assertThat(response.getVersion()).isEqualTo(HttpVersion.HTTP_2);
        assertThat(response.getHeaders().get("content-type")).isEqualTo("text/plain");
        assertThat(response.getHeaders().names()).doesNotContain(":status");
        assertThat(response.getBodyAsString()).isEqualTo("hello h2");
    }

    @Test
    void testBuildResponseMissingStatusThrows() {
        var client = new Http2Client(new Http2Config());
        var stream = new Http2Stream(1, 65535);
        stream.headers().set("content-type", "text/plain");

        assertThatThrownBy(() -> client.buildResponse(stream))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(":status");
    }

    @Test
    void testConfigAccessor() {
        var config = new Http2Config().maxFrameSize(16384);
        var client = new Http2Client(config);

        assertThat(client.config()).isSameAs(config);
    }
}
