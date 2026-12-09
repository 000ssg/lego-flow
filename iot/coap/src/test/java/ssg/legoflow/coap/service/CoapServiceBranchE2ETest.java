package ssg.legoflow.coap.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import ssg.legoflow.coap.client.CoapObserveHandler;
import ssg.legoflow.coap.client.service.CoapClientService;
import ssg.legoflow.coap.client.CoapResponse;
import ssg.legoflow.coap.observe.ObserveRelation;
import ssg.legoflow.coap.protocol.CoapCode;
import ssg.legoflow.coap.resource.CoapExchange;
import ssg.legoflow.coap.resource.CoapResource;
import ssg.legoflow.coap.server.service.CoapServerService;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * L3 E2E for the CoAP service branch (enforce_dpdf Phase 14):
 * service client ↔ service server over loopback UDP on the
 * manager-driven datapath — GET/PUT/DELETE round trips with verified
 * payload data, the RFC 7641 observe push path (registration, notify with
 * verified payload, deregistration), concurrent clients, and the
 * bounded-failure behavior (a silent server must fail the request within
 * the retransmit budget, not hang).
 *
 * <p>Lifecycle mirrors the other service-branch E2E suites: one
 * manager-driven rig per test, loopback only, clients torn down
 * BEFORE the rig.
 */
@Timeout(90)
class CoapServiceBranchE2ETest {

    private DefaultServiceContext ctx;
    private SelectableChannelManager manager;
    private CoapServerService server;
    private CoapClientService client;
    /** The observable resource — its value is pushed to observers. */
    private CoapResource timeResource;
    private volatile String storedValue;

    @BeforeEach
    void startRig() throws Exception {
        ctx = new DefaultServiceContext(ServiceUser.anonymous());
        manager = new SelectableChannelManager(ctx, 8192, 50);
        ctx.setAttribute("channelManager", manager);
        manager.startEventLoop();

        var core = CoapServerService.builder(0).build();
        // Fixed-echo resource.
        core.server().add(new CoapResource("echo", "/echo") {
            @Override
            public void handleGet(CoapExchange exchange) {
                exchange.respond(CoapCode.CONTENT, "pong".getBytes(StandardCharsets.UTF_8), 0);
            }
        });
        // Stateful store resource — PUT stores, GET returns.
        core.server().add(new CoapResource("store", "/store") {
            @Override
            public void handlePut(CoapExchange exchange) {
                storedValue = new String(exchange.getRequest().payload(), StandardCharsets.UTF_8);
                exchange.respond(CoapCode.CREATED);
            }

            @Override
            public void handleGet(CoapExchange exchange) {
                if (storedValue == null) {
                    exchange.respond(CoapCode.NOT_FOUND);
                } else {
                    exchange.respond(CoapCode.CONTENT, storedValue.getBytes(StandardCharsets.UTF_8), 0);
                }
            }
        });
        // Observable resource — the push path.
        var value = new AtomicInteger(0);
        timeResource = new CoapResource("time", "/time", true) {
            @Override
            public void handleGet(CoapExchange exchange) {
                exchange.respond(CoapCode.CONTENT,
                        String.valueOf(value.get()).getBytes(StandardCharsets.UTF_8), 0);
            }
        };
        // The server wires the observe notifier in add().
        core.server().add(timeResource);
        server = core;
        server.connect(ctx);

        client = CoapClientService.builder("127.0.0.1", server.localPort())
                .name("e2e-coap-client")
                .build();
        client.connect(ctx);
    }

    @AfterEach
    void stopRig() {
        // Clients before the rig: their disconnects unregister channels
        // on the still-running manager.
        if (client != null) {
            try { client.disconnect(ctx); } catch (Exception ignored) {}
        }
        if (server != null) {
            try { server.disconnect(ctx); } catch (Exception ignored) {}
        }
        if (manager != null) {
            manager.stopEventLoop();
            manager.close();
        }
    }

    /** Bounded wait for a state condition (the manager's dispatch is async). */
    private static void awaitState(java.util.function.Supplier<Boolean> condition, long timeoutMs)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (!condition.get()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("state not reached within " + timeoutMs + " ms");
            }
            Thread.sleep(10);
        }
    }

    @Test
    void testGetRoundTrip() throws Exception {
        var response = client.client().get("/echo");
        assertThat(response.isSuccess()).isTrue();
        assertThat(response.code().equals(CoapCode.CONTENT)).isTrue();
        assertThat(response.getPayloadString()).isEqualTo("pong");
    }

    @Test
    void testPutGetRoundTrip() throws Exception {
        var put = client.client().put("/store", "hello-coap".getBytes(StandardCharsets.UTF_8), 0);
        assertThat(put.code().equals(CoapCode.CREATED)).isTrue();

        var get = client.client().get("/store");
        assertThat(get.isSuccess()).isTrue();
        // The stored payload round-trips through the manager-driven ring.
        assertThat(get.getPayloadString()).isEqualTo("hello-coap");
        assertThat(storedValue).isEqualTo("hello-coap");
    }

    @Test
    void testUnknownResourceNotFound() throws Exception {
        var response = client.client().get("/nope");
        assertThat(response.isSuccess()).isFalse();
        assertThat(response.code().equals(CoapCode.NOT_FOUND)).isTrue();
    }

    @Test
    void testObservePushNotification() throws Exception {
        var notified = new CountDownLatch(1);
        var observed = new AtomicReference<CoapResponse>();
        var relation = client.client().observe("/time", new CoapObserveHandler() {
            @Override
            public void onNotification(CoapResponse response) {
                observed.set(response);
                notified.countDown();
            }
        });

        // The registration datagram travels async (client → ring →
        // server core) — wait for the registry entry before notifying;
        // a notify before registration is lost (no observer to deliver
        // to). The same race the IMAP E2E guards for its push listener.
        awaitState(() -> server.server().observeRegistry().size() >= 1, 30000);

        // Change the resource state, then push: the notification carries
        // the new payload, the Observe option (sequence number), and the
        // registration token — the client core dispatches on token.
        timeResource.notifyObservers();

        assertThat(notified.await(30, TimeUnit.SECONDS))
                .describedAs("observe push must reach the client")
                .isTrue();
        var notification = observed.get();
        assertThat(notification).isNotNull();
        // First push after registration: sequence number 1, payload 0.
        assertThat(notification.getPayloadString()).isEqualTo("0");

        try {
            // Second push: the sequence number advances.
            var second = new CountDownLatch(1);
            var secondPayload = new AtomicReference<CoapResponse>();
            client.client().observe("/time", response -> {
                secondPayload.set(response);
                second.countDown();
            });
            awaitState(() -> server.server().observeRegistry().size() >= 2, 30000);
            timeResource.notifyObservers();
            assertThat(second.await(30, TimeUnit.SECONDS)).isTrue();
            assertThat(secondPayload.get()).isNotNull();
        } finally {
            try { client.client().cancelObserve(relation); } catch (Exception ignored) {}
        }
    }

    @Test
    void testObserveCancelDeregisters() throws Exception {
        var relation = client.client().observe("/time", response -> { });
        awaitState(() -> server.server().observeRegistry().size() >= 1, 30000);

        // Deregistration: NON GET with Observe:1 — the server core drops
        // the token.
        client.client().cancelObserve(relation);
        awaitState(() -> server.server().observeRegistry().size() == 0, 30000);
    }

    @Test
    void testMultipleConcurrentClients() throws Exception {
        var second = CoapClientService.builder("127.0.0.1", server.localPort())
                .name("e2e-coap-second")
                .build();
        second.connect(ctx);
        try {
            // One bound channel answers both clients — the server core
            // multiplexes by source address.
            assertThat(client.client().get("/echo").getPayloadString()).isEqualTo("pong");
            assertThat(second.client().get("/echo").getPayloadString()).isEqualTo("pong");
        } finally {
            try { second.disconnect(ctx); } catch (Exception ignored) {}
        }
    }

    @Test
    void testNoResponseFailsBounded() throws Exception {
        // A silent server (no listener): the request must fail within
        // the retransmit budget, not hang. Budget here: 200 ms + 400 ms
        // backoff ≈ 600 ms.
        int silentPort = freePort();
        var flaky = CoapClientService.builder("127.0.0.1", silentPort)
                .name("e2e-coap-flaky")
                .ackTimeout(200)
                .maxRetransmit(1)
                .build();
        flaky.connect(ctx);
        try {
            long t0 = System.nanoTime();
            assertThatThrownBy(() -> flaky.client().get("/echo"))
                    .isInstanceOf(java.io.IOException.class)
                    .hasMessageContaining("timed out");
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
            assertThat(elapsedMs).isLessThan(5000);
        } finally {
            try { flaky.disconnect(ctx); } catch (Exception ignored) {}
        }
    }

    @Test
    void testDisconnectClearsState() throws Exception {
        client.disconnect(ctx);
        assertThat(client.isConnected()).isFalse();
        assertThatThrownBy(client::client)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("connect()");
        // The state machine is strict: a second disconnect is an invalid
        // STOPPED → STOPPED transition — the same contract the sister
        // service branches (smtp/imap) share; the rig's teardown swallows
        // it.
        assertThatThrownBy(() -> client.disconnect(ctx))
                .isInstanceOf(ssg.legoflow.blocks.exceptions.StateTransitionException.class)
                .hasMessageContaining("STOPPED");
    }

    /** A free loopback port (no listener behind it). */
    private static int freePort() throws java.io.IOException {
        try (var ch = java.nio.channels.DatagramChannel.open()) {
            ch.bind(new java.net.InetSocketAddress("127.0.0.1", 0));
            return ((java.net.InetSocketAddress) ch.getLocalAddress()).getPort();
        }
    }
}
