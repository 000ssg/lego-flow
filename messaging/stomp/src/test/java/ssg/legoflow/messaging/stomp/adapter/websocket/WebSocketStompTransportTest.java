package ssg.legoflow.messaging.stomp.adapter.websocket;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import ssg.legoflow.http.websocket.WebSocketFrame;
import ssg.legoflow.http.websocket.WebSocketOpCode;
import ssg.legoflow.http.websocket.WebSocketSession;
import ssg.legoflow.messaging.stomp.core.StompBroker;
import ssg.legoflow.messaging.stomp.core.StompClient;
import ssg.legoflow.messaging.stomp.core.StompCommand;
import ssg.legoflow.messaging.stomp.core.StompEventListener;
import ssg.legoflow.messaging.stomp.core.StompHeaders;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;

/**
 * Tests for the STOMP-over-WebSocket adapter: {@link WebSocketStompTransport}
 * (byte-level transport over WebSocket text frames) and
 * {@link WebSocketStompHandler} (session → broker binding).
 *
 * <p>The {@link WebSocketSession} (http module) is a pure state machine —
 * no sockets — so the tests drive frames in through
 * {@code handleFrame} / {@code injectFrame} and capture outgoing frames
 * with {@code onFrame}. The end-to-end test wires two sessions
 * (client + server) as a loopback network: each side's outgoing text
 * frames land on the peer's session, and a real {@link StompBroker}
 * handles the server side.
 *
 * @since 0.1.0
 */
class WebSocketStompTransportTest {

    private WebSocketSession session;
    private WebSocketStompTransport transport;

    @BeforeEach
    void setUp() {
        session = new WebSocketSession("ws-test");
        transport = new WebSocketStompTransport(session);
    }

    @AfterEach
    void tearDown() {
        try {
            transport.close();
        } catch (Exception ignored) {
        }
    }

    // --- transport: registration and state ---

    @Test
    void testRegistrationAndOpenState() {
        assertThat(transport.isOpen()).isTrue();
        assertThat(transport.getSession()).isSameAs(session);
        assertThat(session.isOpen()).isTrue();
    }

    // --- transport: send ---

    @Test
    void testSendEmitsTextFrameViaSink() {
        var frames = new CopyOnWriteArrayList<WebSocketFrame>();
        transport.onFrame(frames::add);
        transport.send(ByteBuffer.wrap("CONNECT\n\nĀ".getBytes(StandardCharsets.UTF_8)));
        assertThat(frames).hasSize(1);
        assertThat(frames.get(0).getOpCode()).isEqualTo(WebSocketOpCode.TEXT);
        assertThat(frames.get(0).getPayloadText()).isEqualTo("CONNECT\n\nĀ");
    }

    @Test
    void testSendWithoutSinkIsDropped() {
        assertThatCode(() -> transport.send(ByteBuffer.wrap("x".getBytes(StandardCharsets.UTF_8))))
                .doesNotThrowAnyException();
    }

    @Test
    void testSendAfterCloseThrows() {
        transport.close();
        assertThatThrownBy(() -> transport.send(ByteBuffer.wrap("x".getBytes(StandardCharsets.UTF_8))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("closed");
    }

    // --- transport: receive ---

    @Test
    void testInjectFrameRoundTrip() {
        // non-ASCII payload: the transport is byte-level (Ā is 2 UTF-8 bytes)
        var payload = "CONNECTED\nversion:1.2\n\nĀ";
        var bytes = payload.getBytes(StandardCharsets.UTF_8);
        transport.injectFrame(WebSocketFrame.text(payload));
        var buf = ByteBuffer.allocate(1024);
        int n = transport.receiveWithTimeout(buf, 1, TimeUnit.SECONDS);
        assertThat(n).isEqualTo(bytes.length);
        assertThat(new String(buf.array(), 0, n, StandardCharsets.UTF_8)).isEqualTo(payload);
    }

    @Test
    void testMultipleFramesInOrder() {
        transport.injectFrame(WebSocketFrame.text("one"));
        transport.injectFrame(WebSocketFrame.text("two"));
        var buf = ByteBuffer.allocate(64);
        assertThat(transport.receiveWithTimeout(buf, 1, TimeUnit.SECONDS)).isEqualTo(3);
        assertThat(new String(buf.array(), 0, 3, StandardCharsets.UTF_8)).isEqualTo("one");
        buf.clear();
        assertThat(transport.receiveWithTimeout(buf, 1, TimeUnit.SECONDS)).isEqualTo(3);
        assertThat(new String(buf.array(), 0, 3, StandardCharsets.UTF_8)).isEqualTo("two");
    }

    @Test
    void testReceiveEmptyQueueTimesOut() {
        int n = transport.receiveWithTimeout(ByteBuffer.allocate(64), 50, TimeUnit.MILLISECONDS);
        assertThat(n).isEqualTo(-1);
        // timeout is not EOF — the transport stays open
        assertThat(transport.isOpen()).isTrue();
    }

    @Test
    void testShortReadPreservesTailInOrder() {
        transport.injectFrame(WebSocketFrame.text("1234567890"));
        var buf = ByteBuffer.allocate(4);
        assertThat(transport.receiveWithTimeout(buf, 1, TimeUnit.SECONDS)).isEqualTo(4);
        assertThat(new String(buf.array(), 0, 4, StandardCharsets.UTF_8)).isEqualTo("1234");
        buf.clear();
        assertThat(transport.receiveWithTimeout(buf, 1, TimeUnit.SECONDS)).isEqualTo(4);
        assertThat(new String(buf.array(), 0, 4, StandardCharsets.UTF_8)).isEqualTo("5678");
        buf.clear();
        assertThat(transport.receiveWithTimeout(buf, 1, TimeUnit.SECONDS)).isEqualTo(2);
        assertThat(new String(buf.array(), 0, 2, StandardCharsets.UTF_8)).isEqualTo("90");
    }

    @Test
    void testBufferedDataDeliveredBeforeEof() {
        transport.injectFrame(WebSocketFrame.text("tail"));
        transport.close();
        var buf = ByteBuffer.allocate(16);
        assertThat(transport.receiveWithTimeout(buf, 1, TimeUnit.SECONDS)).isEqualTo(4);
        assertThat(new String(buf.array(), 0, 4, StandardCharsets.UTF_8)).isEqualTo("tail");
        buf.clear();
        assertThat(transport.receiveWithTimeout(buf, 1, TimeUnit.SECONDS)).isEqualTo(-1);
    }

    @Test
    void testReceiveAfterCloseIsEof() {
        transport.close();
        assertThat(transport.isOpen()).isFalse();
        assertThat(transport.receiveWithTimeout(ByteBuffer.allocate(64), 50, TimeUnit.MILLISECONDS)).isEqualTo(-1);
    }

    @Test
    void testCloseWakesParkedReader() throws Exception {
        var started = new CountDownLatch(1);
        var result = new CompletableFuture<Integer>();
        Thread.startVirtualThread(() -> {
            started.countDown();
            int n = transport.receiveWithTimeout(ByteBuffer.allocate(64), 30, TimeUnit.SECONDS);
            result.complete(n);
        });
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        transport.close();
        assertThat(result.get(5, TimeUnit.SECONDS)).isEqualTo(-1);
    }

    @Test
    void testRemoteCloseFrameClosesTransportAndWakesReader() throws Exception {
        var started = new CountDownLatch(1);
        var result = new CompletableFuture<Integer>();
        Thread.startVirtualThread(() -> {
            started.countDown();
            int n = transport.receiveWithTimeout(ByteBuffer.allocate(64), 30, TimeUnit.SECONDS);
            result.complete(n);
        });
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        // The peer sends a RFC 6455 close frame through the session.
        session.handleFrame(WebSocketFrame.close(1000, "bye"));
        assertThat(result.get(5, TimeUnit.SECONDS)).isEqualTo(-1);
        assertThat(transport.isOpen()).isFalse();
        assertThat(session.getCloseState()).isEqualTo(WebSocketSession.CloseState.CLOSED);
    }

    @Test
    void testInterruptedReceiveRestoresFlag() {
        Thread.currentThread().interrupt();
        try {
            assertThat(transport.receiveWithTimeout(ByteBuffer.allocate(64), 1000, TimeUnit.MILLISECONDS))
                    .isEqualTo(-1);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted(); // clear the flag
        }
    }

    // --- handler: session → broker binding ---

    @Test
    void testHandlerBindsTransportToBroker() {
        var broker = new StompBroker();
        var transport = new WebSocketStompHandler(broker).handleSession(session);
        try {
            assertThat(transport.getSession()).isSameAs(session);
            assertThat(transport.isOpen()).isTrue();
        } finally {
            transport.close();
            broker.close();
        }
    }

    @Test
    void testHandlerSubprotocolConstant() {
        var broker = new StompBroker();
        try {
            var handler = new WebSocketStompHandler(broker);
            assertThat(handler.getSubprotocol()).isEqualTo(WebSocketStompHandler.STOMP_SUBPROTOCOL);
            assertThat(handler.getSubprotocol()).isEqualTo("v12.stomp");
        } finally {
            broker.close();
        }
    }

    // --- end to end: client + broker over the WebSocket adapter ---

    @Test
    void testEndToEndConnectOverWebSocketFrames() throws Exception {
        var broker = new StompBroker();
        var disconnected = new CountDownLatch(1);
        broker.setListener(StompEventListener.latchOnFirst(
                disconnected, StompEventListener.EventType.SESSION_DISCONNECTED));
        try {
            var handler = new WebSocketStompHandler(broker);
            var serverSession = new WebSocketSession("server");
            var serverTransport = handler.handleSession(serverSession);

            var clientSession = new WebSocketSession("client");
            var clientTransport = new WebSocketStompTransport(clientSession);

            // Loopback network: each side's outgoing STOMP text frames land
            // on the peer's session (one STOMP frame per WebSocket message).
            var captured = new CopyOnWriteArrayList<WebSocketFrame>();
            serverTransport.onFrame(f -> {
                if (f.getOpCode() == WebSocketOpCode.TEXT) clientSession.handleFrame(f);
            });
            clientTransport.onFrame(f -> {
                captured.add(f);
                if (f.getOpCode() == WebSocketOpCode.TEXT) serverSession.handleFrame(f);
            });
            // The RFC 6455 close handshake travels the session's frame
            // sender — without it a client close would never reach the
            // broker (separate transport objects, no shared pipe).
            clientSession.setFrameSender(f -> serverSession.handleFrame(f));
            serverSession.setFrameSender(f -> clientSession.handleFrame(f));

            var client = new StompClient(clientTransport);
            var connected = client.connect("localhost");
            assertThat(connected.command()).isEqualTo(StompCommand.CONNECTED);
            assertThat(connected.header(StompHeaders.VERSION)).isEqualTo("1.2");
            assertThat(connected.header(StompHeaders.SESSION)).isNotNull();
            assertThat(client.isConnected()).isTrue();

            // The client's connect handshake (STOMP command with version
            // negotiation) travelled as a WebSocket text frame.
            assertThat(captured).isNotEmpty();
            assertThat(captured.get(0).getPayloadText()).contains("accept-version:1.0,1.1,1.2");

            client.close(); // DISCONNECT → broker cleanup
            assertThat(disconnected.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(clientTransport.isOpen()).isFalse();
            assertThat(serverTransport.isOpen()).isFalse();
        } finally {
            broker.close();
        }
    }
}
