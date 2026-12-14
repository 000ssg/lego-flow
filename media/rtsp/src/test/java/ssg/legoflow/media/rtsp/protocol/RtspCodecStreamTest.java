package ssg.legoflow.media.rtsp.protocol;

import org.junit.jupiter.api.Test;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests for the STREAM-ORIENTED {@link RtspCodec} instance API
 * (feedRequestData / feedResponseData / hasBufferedData): TCP reassembly
 * — partial headers, partial bodies, pipelined messages — and the decode
 * error branches the static-path tests cannot reach.
 *
 * @since 0.3.0
 */
class RtspCodecStreamTest {

    private static byte[] req() {
        return ("DESCRIBE rtsp://server/media RTSP/2.0\r\n"
                + "CSeq: 2\r\n"
                + "Accept: application/sdp\r\n"
                + "\r\n").getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] resp() {
        return ("RTSP/2.0 200 OK\r\n"
                + "CSeq: 1\r\n"
                + "\r\n").getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] respWithBody() {
        String body = "v=0\r\no=- 1 1 2 IN IP4 127.0.0.1\r\n";
        return ("RTSP/2.0 200 OK\r\n"
                + "CSeq: 2\r\n"
                + "Content-Type: application/sdp\r\n"
                + "Content-Length: " + body.length() + "\r\n"
                + "\r\n" + body).getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void testFeedCompleteRequestInOneChunk() throws Exception {
        var codec = new RtspCodec();
        assertThat(codec.hasBufferedData()).isFalse();
        var request = codec.feedRequestData(ByteBuffer.wrap(req()));
        assertThat(request).isNotNull();
        assertThat(request.method()).isEqualTo(RtspMethod.DESCRIBE);
        assertThat(request.headers().cseq()).isEqualTo(2);
        assertThat(codec.hasBufferedData()).isFalse();
    }

    @Test
    void testFeedRequestSplitAcrossChunks() throws Exception {
        var codec = new RtspCodec();
        byte[] all = req();
        // Split inside the headers first — must accumulate, not parse.
        var first = codec.feedRequestData(ByteBuffer.wrap(java.util.Arrays.copyOfRange(all, 0, 10)));
        assertThat(first).isNull();
        assertThat(codec.hasBufferedData()).isTrue();
        // Then the remainder — complete message.
        var second = codec.feedRequestData(ByteBuffer.wrap(java.util.Arrays.copyOfRange(all, 10, all.length)));
        assertThat(second).isNotNull();
        assertThat(second.method()).isEqualTo(RtspMethod.DESCRIBE);
    }

    @Test
    void testFeedResponseWithBodySplitInsideBody() throws Exception {
        var codec = new RtspCodec();
        byte[] all = respWithBody();
        // Split after the header block but inside the body: the headers
        // are complete, the Content-Length is not yet fully received.
        int split = 60;
        assertThat(split < all.length && split > 40).isTrue();
        var first = codec.feedResponseData(ByteBuffer.wrap(java.util.Arrays.copyOfRange(all, 0, split)));
        assertThat(first).isNull();
        var second = codec.feedResponseData(ByteBuffer.wrap(java.util.Arrays.copyOfRange(all, split, all.length)));
        assertThat(second).isNotNull();
        assertThat(second.status()).isEqualTo(RtspStatus.OK);
        assertThat(second.bodyAsString()).startsWith("v=0\r\n");
    }

    @Test
    void testPipelinedMessagesInOneFeed() throws Exception {
        // Two complete responses in one chunk: the first is returned, the
        // second waits in the accumulator for the next feed.
        var codec = new RtspCodec();
        var combined = ByteBuffer.allocate(resp().length + resp().length);
        combined.put(resp());
        combined.put(resp());
        combined.flip();
        var first = codec.feedResponseData(combined);
        assertThat(first).isNotNull();
        assertThat(codec.hasBufferedData()).isTrue();
        var second = codec.feedResponseData(ByteBuffer.wrap(new byte[0]));
        assertThat(second).isNotNull();
        assertThat(second.status()).isEqualTo(RtspStatus.OK);
        assertThat(codec.hasBufferedData()).isFalse();
    }

    @Test
    void testFeedRequestTwoPipelinedInOneFeed() throws Exception {
        var codec = new RtspCodec();
        var combined = ByteBuffer.allocate(req().length * 2);
        combined.put(req());
        combined.put(req());
        combined.flip();
        assertThat(codec.feedRequestData(combined)).isNotNull();
        assertThat(codec.hasBufferedData()).isTrue();
        assertThat(codec.feedRequestData(ByteBuffer.wrap(new byte[0]))).isNotNull();
    }

    // ---- decode error branches ----

    @Test
    void testDecodeRequestInvalidRequestLineThrows() {
        // Two parts, not three — no protocol version.
        assertThatThrownBy(() -> RtspCodec.decodeRequest("DESCRIBE rtsp://x".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("Invalid request line");
    }

    @Test
    void testDecodeResponseEmptyStatusLineThrows() {
        assertThatThrownBy(() -> RtspCodec.decodeResponse("\r\n".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("Empty status line");
    }

    @Test
    void testDecodeResponseInvalidStatusLineThrows() {
        // No status code after the protocol token.
        assertThatThrownBy(() -> RtspCodec.decodeResponse("RTSP/2.0\r\n\r\n".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("Invalid status line");
    }

    @Test
    void testDecodeRequestDeclaredBodyButNoBodyBytes() throws Exception {
        // Content-Length is declared but the raw data ends before the
        // header separator — readBody degrades to an empty body.
        String raw = "ANNOUNCE rtsp://x RTSP/2.0\r\nContent-Length: 5\r\n";
        var request = RtspCodec.decodeRequest(raw.getBytes(StandardCharsets.UTF_8));
        assertThat(request.method()).isEqualTo(RtspMethod.ANNOUNCE);
        assertThat(request.hasBody()).isFalse();
    }
}
