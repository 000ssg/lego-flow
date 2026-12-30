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
 * <p>Load-tolerance budgets (D-38): every positive-path receive latch
 * (SUBSCRIBED / REGISTERED / RESULT / EVENT) rides the 30 s policy scale
 * — a hang detector that must outlast the documented 5–15 s whole-JVM
 * dispatch regime these jobs run under, never a presumed load-free
 * budget. CI 139532935985 is the demonstrated case: the pub/sub EVENT
 * latch starved exactly the old 5 s budget while the SUBSCRIBED latch
 * and the sibling RPC round trip (CALL → INVOCATION → YIELD → RESULT)
 * passed in the same window — the router and the published 8081 leg were
 * healthy; the delivery delay was load, not protocol. The class
 * backstop (@Timeout) must outlast the sum of the worst-case latch
 * budgets inside a test (two connects at 30 + 30 s each + the two 30 s
 * latches = 180 s): a genuinely hung session fails at the backstop with
 * the JUnit diagnostic instead of eating the job's remaining wall time.
 *
 * <p>Listener attachment order (CI 141947879704): every request/ack pair
 * attaches its listener BEFORE sending the request. WampWebSocketClient
 * dispatches each received message to a SINGLE handler slot (set by
 * onMessage, replaced in place), and connect() leaves its WELCOME handler
 * in the slot — so an ack arriving in the gap between the request write
 * and the onMessage call is dispatched to the stale handler (a no-op for
 * non-WELCOME types) and the latch starves its full budget for nothing.
 * CI 141947879704 is the demonstrated case: testRpcCall's REGISTERED was
 * lost exactly this way — the latch starved its full 30 s while the
 * router proved healthy by answering testPubSub's full round trip in
 * 0.4 s immediately after (the regime was not a stall). connect() is the
 * built-in control: it sets its WELCOME handler BEFORE sending HELLO, and
 * that ack always arrives. The old send-then-attach order in both
 * request/ack pairs is the demonstrated coupling — fixed structurally by
 * the reorder, not by a budget change (Flake-Fix Discipline).
 *
 * @since 0.1.0
 */
@Tag("interop-wamp")
@Timeout(value = 240, unit = TimeUnit.SECONDS)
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
        // Listener attached BEFORE the request — the stale-handler dispatch
        // race (class javadoc, CI 141947879704): an ack arriving in the gap
        // between the request write and the onMessage call is dispatched to
        // connect()'s WELCOME handler and never reaches this latch.
        subscriber.onMessage(m -> {
            if (m.type() == WampMessageType.SUBSCRIBED) {
                subAckRef.set(m);
                subscribeLatch.countDown();
            }
        });
        subscriber.subscribe("test.topic");
        assertThat(subscribeLatch.await(30, TimeUnit.SECONDS)).isTrue();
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
        assertThat(eventLatch.await(30, TimeUnit.SECONDS)).isTrue();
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
        // Listener attached BEFORE the request — the stale-handler dispatch
        // race (class javadoc, CI 141947879704): this is the exact ordering
        // that starved the REGISTERED latch on CI; the INVOCATION branch is
        // safe with the early attachment too (an INVOCATION can only arrive
        // after the caller's CALL, which happens after this latch).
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
        callee.register("com.example.add");
        assertThat(registerLatch.await(30, TimeUnit.SECONDS)).isTrue();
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
        assertThat(callLatch.await(30, TimeUnit.SECONDS)).isTrue();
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
