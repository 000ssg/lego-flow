package ssg.legoflow.interop.wamp;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ssg.legoflow.wamp.core.WampMessage;
import ssg.legoflow.wamp.core.WampSerializer;
/**
 * WebSocket client for WAMP interop tests.
 *
 * <p>Connects to a WAMP router (e.g., Crossbar) via WebSocket and provides
 * methods for session management, pub/sub, and RPC operations.
 *
 * @since 0.1.0
 */
public class WampWebSocketClient {

    private static final Logger LOG = LoggerFactory.getLogger(WampWebSocketClient.class);
    private static final String WAMP_SUBPROTOCOL = "wamp.2.json";

    private final String uri;
    private final String realm;
    private final WampSerializer serializer;
    private WebSocket webSocket;
    private long sessionId;
    private final AtomicReference<Consumer<WampMessage>> messageHandler = new AtomicReference<>();
    private final java.util.concurrent.ConcurrentLinkedQueue<WampMessage> messageQueue = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private int nextRequestId = 1;

    public WampWebSocketClient(String uri, String realm, WampSerializer serializer) {
        this.uri = uri;
        this.realm = realm;
        this.serializer = serializer;
    }

    /**
     * Connects to the WAMP router and establishes a session.
     *
     * <p>Budgets ride the D-38 30 s positive-path scale (the handshake
     * and the WELCOME await are both receive-side waits that must
     * outlast the whole-JVM stall regime these jobs run under).
     *
     * @throws Exception if connection fails
     */
    public void connect() throws Exception {
        HttpClient client = HttpClient.newHttpClient();
        URI wsUri = URI.create(uri);

        CountDownLatch connectLatch = new CountDownLatch(1);
        AtomicReference<Throwable> errorRef = new AtomicReference<>();

        CompletionStage<WebSocket> wsStage = client.newWebSocketBuilder()
                .subprotocols(WAMP_SUBPROTOCOL)
                .buildAsync(wsUri, new WebSocket.Listener() {
                    @Override
                    public void onOpen(WebSocket ws) {
                        WampWebSocketClient.this.webSocket = ws;
                        ws.request(1);
                        connectLatch.countDown();
                    }

                    @Override
                    public CompletionStage<?> onText(WebSocket ws, CharSequence text, boolean last) {
                        try {
                            String json = text.toString();
                            LOG.info("Received WAMP: {}", json);
                            WampMessage msg = serializer.deserialize(json);
                            messageQueue.add(msg);
                            Consumer<WampMessage> handler = messageHandler.get();
                            if (handler != null) {
                                handler.accept(msg);
                            }
                        } catch (Exception e) {
                            LOG.error("Failed to deserialize WAMP message: {}", text, e);
                        }
                        ws.request(1);
                        return null;
                    }

                    @Override
                    public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
                        return null;
                    }
                });

        try {
            webSocket = wsStage.toCompletableFuture().get(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            if (errorRef.get() != null) {
                throw new Exception("WebSocket connection failed", errorRef.get());
            }
            throw new Exception("WebSocket connection failed", e);
        }

        if (errorRef.get() != null) {
            throw new Exception("WebSocket connection failed", errorRef.get());
        }

        // Send HELLO
        WampMessage.Hello hello = new WampMessage.Hello(realm, Map.of(), Map.of(
                "publisher", Map.of(),
                "subscriber", Map.of(),
                "caller", Map.of(),
                "callee", Map.of()
        ));
        String helloJson = serializer.serialize(hello);
        LOG.info("Sending HELLO: {}", helloJson);
        // Await the HELLO write: connect() runs on the TEST thread (no
        // listener-thread deadlock — see send()), so a failed write fails
        // loudly here instead of surfacing later as a starved WELCOME
        // latch.
        try {
            webSocket.sendText(helloJson, true)
                    .toCompletableFuture().get(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new Exception("HELLO write failed", e);
        }

        // Wait for WELCOME
        CountDownLatch welcomeLatch = new CountDownLatch(1);
        Consumer<WampMessage> welcomeHandler = m -> {
            if (m instanceof WampMessage.Welcome) {
                sessionId = ((WampMessage.Welcome) m).sessionId();
                welcomeLatch.countDown();
            }
        };
        messageHandler.set(welcomeHandler);

        if (!welcomeLatch.await(30, TimeUnit.SECONDS)) {
            throw new Exception("Timed out waiting for WELCOME");
        }

        LOG.info("WAMP session established: sessionId={}", sessionId);
    }

    /**
     * Receives the next WAMP message.
     *
     * @return the next message
     * @throws InterruptedException if interrupted
     */
    public WampMessage receive() throws InterruptedException {
        WampMessage msg = messageQueue.poll();
        if (msg == null) {
            throw new InterruptedException("No message received");
        }
        return msg;
    }

    /**
     * Subscribes to a topic.
     *
     * @param topic the topic to subscribe to
     */
    public void subscribe(String topic) {
        WampMessage.Subscribe subscribe = new WampMessage.Subscribe(nextRequestId++, Map.of(), topic);
        send(subscribe);
    }

    /**
     * Unsubscribes from a topic.
     *
     * @param subscriptionId the subscription ID
     */
    public void unsubscribe(long subscriptionId) {
        WampMessage.Unsubscribe unsubscribe = new WampMessage.Unsubscribe(nextRequestId++, subscriptionId);
        send(unsubscribe);
    }

    /**
     * Publishes an event to a topic.
     *
     * @param topic the topic to publish to
     * @param args the event arguments
     */
    public void publish(String topic, List<Object> args) {
        WampMessage.Publish publish = new WampMessage.Publish(nextRequestId++, Map.of(), topic, args);
        send(publish);
    }

    /**
     * Calls a remote procedure.
     *
     * @param procedure the procedure URI
     * @param args the procedure arguments
     */
    public void call(String procedure, List<Object> args) {
        WampMessage.Call call = new WampMessage.Call(nextRequestId++, Map.of(), procedure, args);
        send(call);
    }

    /**
     * Registers a procedure handler.
     *
     * @param procedure the procedure URI
     */
    public void register(String procedure) {
        WampMessage.Register register = new WampMessage.Register(nextRequestId++, Map.of(), procedure);
        send(register);
    }

    /**
     * Unregisters a procedure.
     *
     * @param registrationId the registration ID
     */
    public void unregister(long registrationId) {
        WampMessage.Unregister unregister = new WampMessage.Unregister(nextRequestId++, registrationId);
        send(unregister);
    }

    /**
     * Sets the message handler for incoming messages.
     *
     * @param handler the message handler
     */
    public void onMessage(Consumer<WampMessage> handler) {
        messageHandler.set(handler);
    }

    /**
     * Closes the WebSocket connection.
     */
    public void close() {
        if (webSocket != null) {
            try {
                webSocket.sendText(serializer.serialize(new WampMessage.Goodbye(Map.of(), "wamp.error.goodbye")), true);
                webSocket.sendClose(1000, "Normal closure");
            } catch (Exception e) {
                LOG.warn("Error closing WebSocket", e);
            }
            webSocket = null;
        }
    }

    public void send(WampMessage msg) {
        if (webSocket == null) {
            throw new IllegalStateException("WebSocket not connected");
        }
        String json = serializer.serialize(msg);
        LOG.info("Sending: {}", json);
        try {
            // Fire-and-forget — but the stage's failure is surfaced, not
            // discarded: a silent write failure would otherwise hide
            // behind a starved receive latch. Awaiting the stage here
            // would DEADLOCK when send runs on the JDK listener thread
            // (testRpcCall's YIELD sends from inside onMessage — the
            // listener thread is the only thread that completes the
            // write), so the surfacing is a non-blocking handler.
            webSocket.sendText(json, true)
                    .handle((v, ex) -> {
                        if (ex != null) {
                            LOG.error("Failed to send WAMP message: {}", json, ex);
                        }
                        return v;
                    });
        } catch (Exception e) {
            throw new RuntimeException("Failed to send WAMP message", e);
        }
    }
}
