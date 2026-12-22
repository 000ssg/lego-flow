package ssg.legoflow.interop.wamp;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ssg.legoflow.wamp.core.WampMessage;
import ssg.legoflow.wamp.core.WampMessageType;
import ssg.legoflow.wamp.core.WampSerializer;
import static org.assertj.core.api.Assertions.assertThat;
/**
 * WAMP interop tests against Crossbar router.
 *
 * <p>Tests: session establishment, pub/sub, RPC call.
 * Requires: docker compose -f interop-tests/docker-compose.wamp.yml up -d
 *
 * @since 0.1.0
 */
@Tag("interop-wamp")

class WampInteropTest {

    private static final Logger LOG = LoggerFactory.getLogger(WampInteropTest.class);
    private static final String WAMP_URI = "ws://localhost:8081/ws";
    private static final String REALM = "realm1";

    private WampWebSocketClient client;
    private WampSerializer serializer;

    @BeforeEach
    void setUp() {
        serializer = new WampSerializer();
        client = new WampWebSocketClient(WAMP_URI, REALM, serializer);
    }

    @AfterEach
    void tearDown() {
        if (client != null) {
            client.close();
        }
    }

    @Test
    void testSessionEstablishment() throws Exception {
        // Connect and establish session
        client.connect();

        // Should receive WELCOME
        WampMessage msg = client.receive();
        assertThat(msg).isInstanceOf(WampMessage.Welcome.class);
        WampMessage.Welcome welcome = (WampMessage.Welcome) msg;
        assertThat(welcome.sessionId()).isGreaterThan(0);
        LOG.info("Connected with session ID: {}", welcome.sessionId());

        // Clean disconnect
        client.close();
    }

    @Test
    void testPubSub() throws Exception {
        // Client A subscribes to topic
        WampWebSocketClient subscriber = new WampWebSocketClient(WAMP_URI, REALM, serializer);
        subscriber.connect();
        WampMessage msg = subscriber.receive();
        assertThat(msg).isInstanceOf(WampMessage.Welcome.class);

        CountDownLatch subscribeLatch = new CountDownLatch(1);
        AtomicReference<WampMessage> subAckRef = new AtomicReference<>();
        subscriber.subscribe("test.topic");
        subscriber.onMessage(m -> {
            if (m.type() == WampMessageType.SUBSCRIBED) {
                subAckRef.set(m);
                subscribeLatch.countDown();
            }
        });
        assertThat(subscribeLatch.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(subAckRef.get()).isNotNull();

        // Client B publishes events
        WampWebSocketClient publisher = new WampWebSocketClient(WAMP_URI, REALM, serializer);
        publisher.connect();
        msg = publisher.receive();
        assertThat(msg).isInstanceOf(WampMessage.Welcome.class);

        CountDownLatch eventLatch = new CountDownLatch(1);
        AtomicReference<WampMessage> eventRef = new AtomicReference<>();
        subscriber.onMessage(m -> {
            if (m.type() == WampMessageType.EVENT) {
                eventRef.set(m);
                eventLatch.countDown();
            }
        });
        publisher.publish("test.topic", List.of("world", 99));
        assertThat(eventLatch.await(5, TimeUnit.SECONDS)).isTrue();
        WampMessage.Event event = (WampMessage.Event) eventRef.get();
        assertThat(event.args()).containsExactly("world", 99);

        subscriber.unsubscribe(((WampMessage.Subscribed) subAckRef.get()).subscriptionId());
        subscriber.close();
        publisher.close();
    }

    @Test
    // The callee answers the INVOCATION with a YIELD carrying the INVOCATION's
    // own request ID — NOT a RESULT. Per spec (messaging/wamp/doc/specs/basic/
    // remote_procedure_call.md): the INVOCATION request ID is "a sequential ID
    // in the session scope, incremented by the Dealer", and the CALLEE sends
    // [YIELD, INVOCATION.Request|id, ...]; the DEALER then maps it back to the
    // CALL's request ID and sends [RESULT, CALL.Request|id, ...] to the caller.
    // Crossbar 20.12.3 enforces this: router.py's dispatch raises ProtocolError
    // ("Unexpected message Result") on an inbound Result and aborts the session.
    // (The previous @Disabled reason — "Crossbar uses a different request ID" —
    // was a misdiagnosis of this message-type bug.)
    void testRpcCall() throws Exception {
        // Client A registers the procedure
        WampWebSocketClient callee = new WampWebSocketClient(WAMP_URI, REALM, serializer);
        callee.connect();
        WampMessage msg = callee.receive();
        assertThat(msg).isInstanceOf(WampMessage.Welcome.class);

        CountDownLatch registerLatch = new CountDownLatch(1);
        AtomicReference<WampMessage> regAckRef = new AtomicReference<>();
        callee.register("com.example.add");
        callee.onMessage(m -> {
            if (m.type() == WampMessageType.REGISTERED) {
                regAckRef.set(m);
                registerLatch.countDown();
            } else if (m.type() == WampMessageType.INVOCATION) {
                WampMessage.Invocation inv = (WampMessage.Invocation) m;
                long sum = ((Number) inv.args().get(0)).longValue()
                         + ((Number) inv.args().get(1)).longValue();
                // YIELD (code 70), not RESULT (code 50) — see method comment.
                callee.send(new WampMessage.Yield(inv.requestId(), Map.of(), List.of(sum)));
            }
        });
        assertThat(registerLatch.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(regAckRef.get()).isNotNull();

        // Client B calls the procedure
        WampWebSocketClient caller = new WampWebSocketClient(WAMP_URI, REALM, serializer);
        caller.connect();
        msg = caller.receive();
        assertThat(msg).isInstanceOf(WampMessage.Welcome.class);

        CountDownLatch callLatch = new CountDownLatch(1);
        AtomicReference<WampMessage> resultRef = new AtomicReference<>();
        caller.onMessage(m -> {
            if (m.type() == WampMessageType.RESULT) {
                resultRef.set(m);
                callLatch.countDown();
            }
        });
        caller.call("com.example.add", List.of(10, 20));
        assertThat(callLatch.await(5, TimeUnit.SECONDS)).isTrue();
        WampMessage.Result result = (WampMessage.Result) resultRef.get();
        assertThat(result.args()).containsExactly(30);

        callee.unregister(((WampMessage.Registered) regAckRef.get()).registrationId());
        callee.close();
        caller.close();
    }

    @Test
    void testMultiRealm() throws Exception {
        // Connect to default realm
        client.connect();
        WampMessage msg = client.receive();
        assertThat(msg).isInstanceOf(WampMessage.Welcome.class);

        // Verify we're in the correct realm
        WampMessage.Welcome welcome = (WampMessage.Welcome) msg;
        assertThat(welcome.details()).containsKey("realm");
        assertThat(welcome.details().get("realm")).isEqualTo(REALM);

        client.close();
    }
}
