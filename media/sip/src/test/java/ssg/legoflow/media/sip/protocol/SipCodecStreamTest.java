package ssg.legoflow.media.sip.protocol;

import ssg.legoflow.media.sip.header.SipHeaders;
import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import static org.assertj.core.api.Assertions.*;

/**
 * Stream-oriented (instance) {@link SipCodec} tests: TCP reassembly through
 * the internal accumulator.
 *
 * <p>Static-mode round-trips live in {@link SipCodecTest}; this class feeds
 * the stateful path only — partial headers, partial bodies, pipelined
 * messages in one feed, the compact {@code l} content-length form, and the
 * parse-error branches.
 */
class SipCodecStreamTest {

    private static byte[] bytes(String s) { return s.getBytes(StandardCharsets.UTF_8); }

    private static String registerRequest() {
        return "REGISTER sip:registrar.example.com SIP/2.0\r\n"
                + "Via: SIP/2.0/UDP 192.168.1.1:5060;branch=z9hG4bK776\r\n"
                + "From: <sip:alice@example.com>;tag=abc\r\n"
                + "To: <sip:alice@example.com>\r\n"
                + "Call-ID: stream@test.com\r\n"
                + "CSeq: 1 REGISTER\r\n"
                + "Content-Length: 0\r\n"
                + "\r\n";
    }

    @Test
    void partialHeaderAccumulatesUntilComplete() {
        var codec = new SipCodec();
        String raw = registerRequest();
        int split = raw.indexOf("Call-ID");
        assertThat(split).isPositive();

        assertThat(codec.decodeRequestStream(bytes(raw.substring(0, split)))).isNull();
        assertThat(codec.hasBufferedData()).isTrue();

        var request = codec.decodeRequestStream(bytes(raw.substring(split)));
        assertThat(request).isNotNull();
        assertThat(request.method()).isEqualTo(SipMethod.REGISTER);
        assertThat(request.headers().callId()).isEqualTo("stream@test.com");
        assertThat(codec.hasBufferedData()).isFalse();
    }

    @Test
    void partialBodyAccumulatesUntilContentLengthReached() {
        String body = "v=0\r\no=alice 1 1 IN IP4 192.168.1.1\r\n";
        String raw = "INVITE sip:bob@example.com SIP/2.0\r\n"
                + "Via: SIP/2.0/UDP 192.168.1.1:5060;branch=z9hG4bK\r\n"
                + "From: <sip:alice@example.com>;tag=abc\r\n"
                + "To: <sip:bob@example.com>\r\n"
                + "Call-ID: body@test.com\r\n"
                + "CSeq: 1 INVITE\r\n"
                + "Content-Length: " + body.length() + "\r\n"
                + "\r\n" + body;

        var codec = new SipCodec();
        int split = raw.length() - body.length() / 2;
        assertThat(codec.decodeRequestStream(bytes(raw.substring(0, split)))).isNull();
        assertThat(codec.hasBufferedData()).isTrue();

        var request = codec.decodeRequestStream(bytes(raw.substring(split)));
        assertThat(request).isNotNull();
        assertThat(request.hasBody()).isTrue();
        assertThat(request.bodyAsString()).isEqualTo(body);
        assertThat(codec.hasBufferedData()).isFalse();
    }

    @Test
    void pipelinedRequestsInOneFeed() {
        var codec = new SipCodec();
        String first = registerRequest();
        String second = "REGISTER sip:registrar.example.com SIP/2.0\r\n"
                + "Call-ID: second@test.com\r\n"
                + "CSeq: 2 REGISTER\r\n"
                + "Content-Length: 0\r\n"
                + "\r\n";

        var r1 = codec.decodeRequestStream(bytes(first + second));
        assertThat(r1).isNotNull();
        assertThat(r1.headers().callId()).isEqualTo("stream@test.com");
        assertThat(codec.hasBufferedData()).isTrue();

        var r2 = codec.decodeRequestStream(new byte[0]);
        assertThat(r2).isNotNull();
        assertThat(r2.headers().callId()).isEqualTo("second@test.com");
        assertThat(codec.hasBufferedData()).isFalse();
    }

    @Test
    void compactLFormFramesBody() {
        String body = "v=0\r\n";
        String raw = "INVITE sip:bob@example.com SIP/2.0\r\n"
                + "i: compact@test.com\r\n"
                + "CSeq: 1 INVITE\r\n"
                + "l: " + body.length() + "\r\n"
                + "\r\n" + body;

        var request = new SipCodec().decodeRequestStream(bytes(raw));
        assertThat(request).isNotNull();
        assertThat(request.hasBody()).isTrue();
        assertThat(request.bodyAsString()).isEqualTo(body);
    }

    @Test
    void headerFoldingInStreamDecode() {
        String raw = "INVITE sip:bob@example.com SIP/2.0\r\n"
                + "Via: SIP/2.0/UDP 192.168.1.1:5060\r\n"
                + "  ;branch=z9hG4bK776\r\n"
                + "Call-ID: fold@test.com\r\n"
                + "CSeq: 1 INVITE\r\n"
                + "Content-Length: 0\r\n"
                + "\r\n";

        var request = new SipCodec().decodeRequestStream(bytes(raw));
        assertThat(request).isNotNull();
        String via = request.headers().first(SipHeaders.VIA).orElse("");
        assertThat(via).contains("branch=z9hG4bK776");
    }

    @Test
    void headerLineWithoutColonIsSkipped() {
        String raw = "INVITE sip:bob@example.com SIP/2.0\r\n"
                + "GARBAGE LINE NO COLON\r\n"
                + "Call-ID: skipped@test.com\r\n"
                + "CSeq: 1 INVITE\r\n"
                + "Content-Length: 0\r\n"
                + "\r\n";

        var request = new SipCodec().decodeRequestStream(bytes(raw));
        assertThat(request).isNotNull();
        assertThat(request.headers().callId()).isEqualTo("skipped@test.com");
    }

    @Test
    void unknownMethodNameReturnsNull() {
        String raw = "FOO sip:bob@example.com SIP/2.0\r\n"
                + "Call-ID: bad@test.com\r\n"
                + "Content-Length: 0\r\n"
                + "\r\n";
        assertThat(new SipCodec().decodeRequestStream(bytes(raw))).isNull();
    }

    @Test
    void singleTokenRequestLineReturnsNull() {
        assertThat(new SipCodec().decodeRequestStream(bytes("INVITE\r\n\r\n"))).isNull();
    }

    @Test
    void headerOnlyRequestReturnsNull() {
        // No request line at all: firstCrlf == -1 branch, then no spaces to split.
        assertThat(new SipCodec().decodeRequestStream(bytes("X: y\r\n\r\n"))).isNull();
    }

    @Test
    void noContentLengthHeaderMeansZeroBody() {
        String raw = "OPTIONS sip:server.example.com SIP/2.0\r\n"
                + "Call-ID: nocl@test.com\r\n"
                + "CSeq: 1 OPTIONS\r\n"
                + "\r\n";
        var request = new SipCodec().decodeRequestStream(bytes(raw));
        assertThat(request).isNotNull();
        assertThat(request.method()).isEqualTo(SipMethod.OPTIONS);
        assertThat(request.hasBody()).isFalse();
    }

    private static String okResponse(String callId) {
        return "SIP/2.0 200 OK\r\n"
                + "Via: SIP/2.0/UDP 192.168.1.1:5060;branch=z9hG4bK\r\n"
                + "Call-ID: " + callId + "\r\n"
                + "CSeq: 1 INVITE\r\n"
                + "Content-Length: 0\r\n"
                + "\r\n";
    }

    @Test
    void partialResponseHeaderAccumulates() {
        String raw = okResponse("resp@test.com");
        int split = raw.indexOf("CSeq");
        var codec = new SipCodec();
        assertThat(codec.decodeResponseStream(bytes(raw.substring(0, split)))).isNull();
        assertThat(codec.hasBufferedData()).isTrue();
        var response = codec.decodeResponseStream(bytes(raw.substring(split)));
        assertThat(response).isNotNull();
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().callId()).isEqualTo("resp@test.com");
    }

    @Test
    void pipelinedResponsesInOneFeed() {
        var codec = new SipCodec();
        var r1 = codec.decodeResponseStream(bytes(okResponse("a@test.com") + okResponse("b@test.com")));
        assertThat(r1).isNotNull();
        assertThat(r1.headers().callId()).isEqualTo("a@test.com");
        var r2 = codec.decodeResponseStream(new byte[0]);
        assertThat(r2).isNotNull();
        assertThat(r2.headers().callId()).isEqualTo("b@test.com");
    }

    @Test
    void partialResponseBodyAccumulates() {
        String body = "v=0\r\n";
        String raw = "SIP/2.0 200 OK\r\n"
                + "Call-ID: bodyresp@test.com\r\n"
                + "CSeq: 1 INVITE\r\n"
                + "Content-Length: " + body.length() + "\r\n"
                + "\r\n" + body;
        int split = raw.length() - body.length() / 2;
        var codec = new SipCodec();
        assertThat(codec.decodeResponseStream(bytes(raw.substring(0, split)))).isNull();
        var response = codec.decodeResponseStream(bytes(raw.substring(split)));
        assertThat(response).isNotNull();
        assertThat(response.bodyAsString()).isEqualTo(body);
    }

    @Test
    void invalidStatusCodeReturnsNull() {
        String raw = "SIP/2.0 XXX Not A Number\r\n"
                + "Call-ID: badcode@test.com\r\n"
                + "Content-Length: 0\r\n"
                + "\r\n";
        assertThat(new SipCodec().decodeResponseStream(bytes(raw))).isNull();
    }

    @Test
    void statusLineWithoutReasonParsesEmptyReason() {
        // RFC 3261: the SP before the (possibly empty) reason phrase is
        // still required — "SIP/2.0 200 " is the empty-reason form.
        String raw = "SIP/2.0 200 \r\n"
                + "Call-ID: noreason@test.com\r\n"
                + "Content-Length: 0\r\n"
                + "\r\n";
        var response = new SipCodec().decodeResponseStream(bytes(raw));
        assertThat(response).isNotNull();
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.reasonPhrase()).isEmpty();
    }

    @Test
    void headerOnlyResponseReturnsNull() {
        assertThat(new SipCodec().decodeResponseStream(bytes("200 OK\r\n\r\n"))).isNull();
    }

    @Test
    void encodeDispatchesOnMessageKind() {
        var request = SipRequest.builder(SipMethod.OPTIONS, "sip:server.example.com")
                .callId("dispatch@test.com")
                .cseq(1, SipMethod.OPTIONS)
                .build();
        var response = SipResponse.builder(SipStatus.OK)
                .callId("dispatch@test.com")
                .cseq(1, SipMethod.OPTIONS)
                .build();

        assertThat(new String(SipCodec.encode((SipMessage) request), StandardCharsets.UTF_8))
                .startsWith("OPTIONS sip:server.example.com SIP/2.0\r\n");
        assertThat(new String(SipCodec.encode((SipMessage) response), StandardCharsets.UTF_8))
                .startsWith("SIP/2.0 200 OK\r\n");
    }

    @Test
    void bufferPoolReuseAcrossEncodes() {
        var request = SipRequest.builder(SipMethod.OPTIONS, "sip:server.example.com")
                .callId("pool@test.com")
                .cseq(1, SipMethod.OPTIONS)
                .build();
        var response = SipResponse.builder(SipStatus.OK)
                .callId("pool@test.com")
                .cseq(1, SipMethod.OPTIONS)
                .build();

        byte[] first = SipCodec.encode(request);
        byte[] second = SipCodec.encode(response);
        byte[] third = SipCodec.encode(request);
        assertThat(first).isEqualTo(third);
        assertThat(new String(second, StandardCharsets.UTF_8)).startsWith("SIP/2.0 200 OK\r\n");
    }

    @Test
    void largeBodyTriggersBufferReallocation() {
        String bigBody = "x".repeat(4096);
        var request = SipRequest.builder(SipMethod.INVITE, "sip:bob@example.com")
                .callId("big@test.com")
                .cseq(1, SipMethod.INVITE)
                .body(bigBody, "application/octet-stream")
                .build();
        var response = SipResponse.builder(SipStatus.OK)
                .callId("big@test.com")
                .cseq(1, SipMethod.INVITE)
                .body(bigBody, "application/octet-stream")
                .build();

        var decodedRequest = SipCodec.decodeRequest(SipCodec.encode(request));
        assertThat(decodedRequest.bodyAsString()).isEqualTo(bigBody);
        var decodedResponse = SipCodec.decodeResponse(SipCodec.encode(response));
        assertThat(decodedResponse.bodyAsString()).isEqualTo(bigBody);
    }
}
