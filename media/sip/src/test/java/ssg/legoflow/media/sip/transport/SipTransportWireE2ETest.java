package ssg.legoflow.media.sip.transport;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import ssg.legoflow.media.sip.protocol.SipMessage;
import ssg.legoflow.media.sip.protocol.SipRequest;
import ssg.legoflow.media.sip.protocol.SipResponse;
import ssg.legoflow.media.sip.protocol.SipMethod;
import ssg.legoflow.media.sip.protocol.SipStatus;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.ByteBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import static org.assertj.core.api.Assertions.*;

/**
 * Wire-level tests for the SIP transports: two transports per protocol on
 * loopback, real send → receive in both directions, plus the failure
 * branches (double start, unreachable destination, oversize UDP datagram)
 * and the in-memory test transport pair.
 */
@Timeout(120)
class SipTransportWireE2ETest {

    private static SipRequest request(String callId) {
        return SipRequest.builder(SipMethod.REGISTER, "sip:registrar.example.com")
                .callId(callId)
                .cseq(1, SipMethod.REGISTER)
                .maxForwards(70)
                .build();
    }

    private static SipResponse okResponse(String callId) {
        return SipResponse.builder(SipStatus.OK)
                .callId(callId)
                .cseq(1, SipMethod.REGISTER)
                .build();
    }

    private static int closedPort() throws IOException {
        try (var probe = new ServerSocket(0)) {
            return probe.getLocalPort();
        }
    }

    // ---- TCP ----

    /**
     * Transports are bound to 127.0.0.1 (not the 0.0.0.0 wildcard of the
     * no-arg constructor): a wildcard local address is not a sendable
     * destination — on macOS a UDP send to 0.0.0.0:port throws
     * NoRouteToHostException.
     */
    private static InetSocketAddress loopbackBind() {
        return new InetSocketAddress("127.0.0.1", 0);
    }

    @Test
    void tcpRoundTripBothDirections() throws Exception {
        try (var a = new TcpSipTransport(loopbackBind()); var b = new TcpSipTransport(loopbackBind())) {
            var aGot = new CountDownLatch(1);
            var bGot = new CountDownLatch(1);
            var aMsg = new AtomicReference<SipMessage>();
            var bMsg = new AtomicReference<SipMessage>();
            a.start((msg, source) -> { aMsg.set(msg); aGot.countDown(); });
            b.start((msg, source) -> { bMsg.set(msg); bGot.countDown(); });

            b.send(request("tcp@test.com"), a.localAddress());
            assertThat(aGot.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(aMsg.get()).isInstanceOf(SipRequest.class);
            assertThat(((SipRequest) aMsg.get()).headers().callId()).isEqualTo("tcp@test.com");

            a.send(okResponse("tcp@test.com"), b.localAddress());
            assertThat(bGot.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(bMsg.get()).isInstanceOf(SipResponse.class);
            assertThat(((SipResponse) bMsg.get()).statusCode()).isEqualTo(200);
        }
    }

    @Test
    void tcpDoubleStartThrows() throws Exception {
        try (var a = new TcpSipTransport(loopbackBind())) {
            a.start((msg, source) -> { });
            assertThatThrownBy(() -> a.start((msg, source) -> { }))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void tcpSendToUnreachableDestinationThrows() throws Exception {
        int port = closedPort();
        try (var c = new TcpSipTransport(loopbackBind())) {
            assertThatThrownBy(() -> c.send(request("x@test.com"), new InetSocketAddress("127.0.0.1", port)))
                    .isInstanceOf(RuntimeException.class)
                    .hasMessageContaining("Failed to connect");
        }
    }

    @Test
    void tcpCloseWithActiveClient() throws Exception {
        try (var b = new TcpSipTransport(loopbackBind())) {
            var a = new TcpSipTransport(loopbackBind());
            var aGot = new CountDownLatch(1);
            a.start((msg, source) -> aGot.countDown());
            b.start((msg, source) -> { });
            b.send(request("close@test.com"), a.localAddress());
            assertThat(aGot.await(10, TimeUnit.SECONDS)).isTrue();

            assertThatCode(a::close).doesNotThrowAnyException();
        }
    }

    // ---- UDP ----

    @Test
    void udpRoundTripBothDirections() throws Exception {
        try (var a = new UdpSipTransport(loopbackBind()); var b = new UdpSipTransport(loopbackBind())) {
            var aGot = new CountDownLatch(1);
            var bGot = new CountDownLatch(1);
            var aMsg = new AtomicReference<SipMessage>();
            var bMsg = new AtomicReference<SipMessage>();
            a.start((msg, source) -> { aMsg.set(msg); aGot.countDown(); });
            b.start((msg, source) -> { bMsg.set(msg); bGot.countDown(); });

            a.send(request("udp@test.com"), b.localAddress());
            assertThat(bGot.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(((SipRequest) bMsg.get()).headers().callId()).isEqualTo("udp@test.com");

            b.send(okResponse("udp@test.com"), a.localAddress());
            assertThat(aGot.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(((SipResponse) aMsg.get()).statusCode()).isEqualTo(200);
        }
    }

    @Test
    void udpOversizeMessageThrows() throws Exception {
        var oversized = SipRequest.builder(SipMethod.MESSAGE, "sip:bob@example.com")
                .callId("big@test.com")
                .cseq(1, SipMethod.MESSAGE)
                .body("x".repeat(70_000), "application/octet-stream")
                .build();
        try (var a = new UdpSipTransport(loopbackBind())) {
            var dest = new InetSocketAddress("127.0.0.1", 1);
            assertThatThrownBy(() -> a.send(oversized, dest))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("too large for UDP");
        }
    }

    @Test
    void udpDoubleStartThrows() throws Exception {
        try (var a = new UdpSipTransport(loopbackBind())) {
            a.start((msg, source) -> { });
            assertThatThrownBy(() -> a.start((msg, source) -> { }))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    // ---- In-memory pair ----

    @Test
    void inMemoryPairRoundTrip() throws Exception {
        var pair = InMemorySipTransport.createPair();
        assertThat(pair).hasSize(2);
        assertThat(pair[0]).isNotSameAs(pair[1]);

        byte[] payload = "hello-sip".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        pair[0].send(ByteBuffer.wrap(payload));
        var received = ByteBuffer.allocate(payload.length);
        int n = pair[1].receiveWithTimeout(received, 5, TimeUnit.SECONDS);
        assertThat(n).isEqualTo(payload.length);
        received.flip();
        byte[] got = new byte[received.remaining()];
        received.get(got);
        assertThat(got).isEqualTo(payload);
    }
}
