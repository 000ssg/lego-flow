package ssg.legoflow.media.sip.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import ssg.legoflow.media.sip.protocol.SipMessage;
import ssg.legoflow.media.sip.protocol.SipRequest;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import static org.assertj.core.api.Assertions.*;

/**
 * Tests for {@link SipServer} — the socket-branch SIP server.
 *
 * <p>The wire tests start the server on a loopback-free port and drive the
 * real accept → read → decode → handler path with a plain socket client
 * (only lego-flow components on the server side, per project test rules).
 */
@Timeout(120)
class SipServerTest {

    private static int freePort() throws IOException {
        try (var probe = new ServerSocket(0)) {
            return probe.getLocalPort();
        }
    }

    @Test
    void constructorsAndAccessors() {
        try (var defaultServer = new SipServer()) {
            assertThat(defaultServer.port()).isEqualTo(SipServer.DEFAULT_PORT);
            assertThat(defaultServer.domain()).isEqualTo("localhost");
        }
        try (var portOnly = new SipServer(15060)) {
            assertThat(portOnly.port()).isEqualTo(15060);
            assertThat(portOnly.domain()).isEqualTo("localhost");
        }
        try (var nullDomain = new SipServer(15060, null)) {
            assertThat(nullDomain.domain()).isEqualTo("localhost");
            assertThat(nullDomain.isRunning()).isFalse();
            assertThat(nullDomain.getRegistrar()).isNotNull();
            assertThat(nullDomain.toString()).contains("15060").contains("localhost");
        }
    }

    @Test
    void startThenClose() throws Exception {
        int port = freePort();
        try (var server = new SipServer(port, "example.com")) {
            server.start();
            assertThat(server.isRunning()).isTrue();
            assertThat(server.port()).isEqualTo(port);
            server.close();
            assertThat(server.isRunning()).isFalse();
        }
        // close is idempotent
        var twice = new SipServer(freePort());
        twice.close();
        twice.close();
        assertThat(twice.isRunning()).isFalse();
    }

    @Test
    void doubleStartIsNoOp() throws Exception {
        int port = freePort();
        try (var server = new SipServer(port, "example.com")) {
            server.start();
            assertThatCode(server::start).doesNotThrowAnyException();
            assertThat(server.isRunning()).isTrue();
        }
    }

    @Test
    void handlerReceivesDecodedRequest() throws Exception {
        int port = freePort();
        var latch = new CountDownLatch(1);
        var received = new AtomicReference<SipMessage>();
        try (var server = new SipServer(port, "example.com")) {
            server.setMessageHandler(msg -> {
                received.set(msg);
                latch.countDown();
            });
            server.start();

            String raw = "REGISTER sip:example.com SIP/2.0\r\n"
                    + "Via: SIP/2.0/UDP 192.168.1.1:5060;branch=z9hG4bK\r\n"
                    + "Call-ID: wire@test.com\r\n"
                    + "CSeq: 1 REGISTER\r\n"
                    + "Content-Length: 0\r\n"
                    + "\r\n";
            try (var client = new Socket("127.0.0.1", port)) {
                client.getOutputStream().write(raw.getBytes(StandardCharsets.UTF_8));
                client.getOutputStream().flush();
            }

            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(received.get()).isInstanceOf(SipRequest.class);
            var request = (SipRequest) received.get();
            assertThat(request.headers().callId()).isEqualTo("wire@test.com");
        }
    }

    @Test
    void decodeErrorIsSwallowed() throws Exception {
        int port = freePort();
        var seen = new ArrayList<SipMessage>();
        try (var server = new SipServer(port, "example.com")) {
            server.setMessageHandler(seen::add);
            server.start();

            // Content-Length: abc → NumberFormatException inside the codec,
            // caught in the server's read loop (no handler event).
            String raw = "OPTIONS sip:example.com SIP/2.0\r\n"
                    + "Call-ID: badlen@test.com\r\n"
                    + "Content-Length: abc\r\n"
                    + "\r\n";
            try (var client = new Socket("127.0.0.1", port)) {
                client.getOutputStream().write(raw.getBytes(StandardCharsets.UTF_8));
                client.getOutputStream().flush();
                Thread.sleep(250); // let the server read + fail to decode
            }

            assertThat(server.isRunning()).isTrue();
            assertThat(seen).isEmpty();
        }
    }

    @Test
    void resetClientCoversConnectionIoCatch() throws Exception {
        // An RST-closed client makes the server's read throw a
        // SocketException (instead of returning -1), exercising the
        // connection handler's IOException catch; the server must stay up.
        int port = freePort();
        try (var server = new SipServer(port, "example.com")) {
            server.setMessageHandler(msg -> { });
            server.start();

            String raw = "OPTIONS sip:example.com SIP/2.0\r\n"
                    + "Call-ID: rst@test.com\r\n"
                    + "Content-Length: 0\r\n"
                    + "\r\n";
            var client = new Socket("127.0.0.1", port);
            client.setSoLinger(true, 0); // close() sends RST instead of FIN
            client.getOutputStream().write(raw.getBytes(StandardCharsets.UTF_8));
            client.getOutputStream().flush();
            client.close();

            Thread.sleep(250); // let the connection handler observe the reset
            assertThat(server.isRunning()).isTrue();
        }
    }
}
