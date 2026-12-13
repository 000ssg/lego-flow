package ssg.legoflow.upnp.gena;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;

/**
 * Tests for the server-side {@link GenaEventServer}: the SUBSCRIBE / RENEW /
 * UNSUBSCRIBE state machine (via the raw {@link GenaEventServer#handle}
 * seam the device HTTP host uses) and outbound NOTIFY delivery to a real
 * HTTP callback server.
 *
 * <p>One recorded notification: method, headers, and body.
 */
@Timeout(120)
class GenaEventServerTest {

    private record Notification(String method, Map<String, List<String>> headers, String body) {
    }

    private final List<Notification> notifications = new CopyOnWriteArrayList<>();
    private HttpServer callbackServer;
    private GenaEventServer server;

    @BeforeEach
    void startCallbackServer() throws Exception {
        callbackServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        callbackServer.createContext("/callback/", exchange -> {
            var body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            // The JDK client capitalizes custom headers ("SID" → "Sid"), so
            // keep the case-insensitive map for lookups.
            var headers = new java.util.TreeMap<String, List<String>>(
                    String.CASE_INSENSITIVE_ORDER);
            exchange.getRequestHeaders().forEach(headers::put);
            notifications.add(new Notification(exchange.getRequestMethod(), headers, body));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        callbackServer.start();
        server = new GenaEventServer();
    }

    @AfterEach
    void stopRig() {
        if (callbackServer != null) {
            callbackServer.stop(0);
        }
        if (server != null) {
            server.close();
        }
    }

    private String callbackUrl(String path) {
        return "http://127.0.0.1:" + callbackServer.getAddress().getPort() + path;
    }

    private Map<String, String> subscribeHeaders(String callback, String timeout) {
        var headers = new java.util.HashMap<String, String>();
        if (callback != null) {
            headers.put("CALLBACK", "<" + callback + ">");
        }
        headers.put("NT", "upnp:event");
        if (timeout != null) {
            headers.put("TIMEOUT", timeout);
        }
        return headers;
    }

    @Test
    void subscribeIssuesSidAndGrantsTimeout() {
        var result = server.handle("SUBSCRIBE",
                subscribeHeaders(callbackUrl("/callback/svc1"), "Second-300"));
        assertThat(result.status()).isEqualTo(200);
        assertThat(result.headers().get("SID")).matches("uuid:.*");
        assertThat(result.headers().get("TIMEOUT")).isEqualTo("Second-300");

        var subscription = server.getSubscriptions().values().iterator().next();
        assertThat(subscription.callbackUrl()).isEqualTo(callbackUrl("/callback/svc1"));
        assertThat(subscription.timeoutSeconds()).isEqualTo(300);
    }

    @Test
    void subscribeDefaultsToModuleTimeoutWhenHeaderMissing() {
        var result = server.handle("SUBSCRIBE",
                subscribeHeaders(callbackUrl("/callback/svc2"), null));
        assertThat(result.status()).isEqualTo(200);
        assertThat(result.headers().get("TIMEOUT"))
                .isEqualTo(GenaConstants.formatTimeout(GenaConstants.DEFAULT_TIMEOUT_SECONDS));
    }

    @Test
    void subscribeWithoutCallbackIsBadRequest() {
        var result = server.handle("SUBSCRIBE",
                subscribeHeaders(null, "Second-300"));
        assertThat(result.status()).isEqualTo(400);
        assertThat(server.getSubscriptions()).isEmpty();
    }

    @Test
    void renewExtendsExistingSubscription() {
        var subscribe = server.handle("SUBSCRIBE",
                subscribeHeaders(callbackUrl("/callback/svc3"), "Second-300"));
        var sid = subscribe.headers().get("SID");

        var renew = server.handle("SUBSCRIBE", Map.of("SID", sid, "TIMEOUT", "Second-600"));
        assertThat(renew.status()).isEqualTo(200);
        assertThat(renew.headers().get("SID")).isEqualTo(sid);
        assertThat(renew.headers().get("TIMEOUT")).isEqualTo("Second-600");

        var renewed = server.getSubscriptions().get(sid);
        assertThat(renewed.timeoutSeconds()).isEqualTo(600);
        assertThat(server.getSubscriptions()).hasSize(1);
    }

    @Test
    void renewWithUnknownSidIsPreconditionFailed() {
        var result = server.handle("SUBSCRIBE", Map.of("SID", "uuid:unknown@nowhere"));
        assertThat(result.status()).isEqualTo(412);
    }

    @Test
    void unsubscribeRemovesAndSecondUnsubscribeIs412() {
        var subscribe = server.handle("SUBSCRIBE",
                subscribeHeaders(callbackUrl("/callback/svc4"), "Second-300"));
        var sid = subscribe.headers().get("SID");

        assertThat(server.handle("UNSUBSCRIBE", Map.of("SID", sid)).status()).isEqualTo(200);
        assertThat(server.getSubscriptions()).isEmpty();
        assertThat(server.handle("UNSUBSCRIBE", Map.of("SID", sid)).status()).isEqualTo(412);
    }

    @Test
    void unknownMethodIs405() {
        assertThat(server.handle("NOTIFY", Map.of()).status()).isEqualTo(405);
        assertThat(server.handle("GET", Map.of()).status()).isEqualTo(405);
    }

    @Test
    void publishDeliversNotifyWithSidSeqAndXmlBody() throws Exception {
        var subscribe = server.handle("SUBSCRIBE",
                subscribeHeaders(callbackUrl("/callback/svc5"), "Second-300"));
        var sid = subscribe.headers().get("SID");

        server.publish(Map.of("SystemUpdateID", "42", "Title", "Hello & World"));

        // publish is fire-and-forget on a virtual thread; poll for delivery
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (notifications.isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertThat(notifications).hasSize(1);

        var notification = notifications.getFirst();
        assertThat(notification.method()).isEqualTo("NOTIFY");
        assertThat(notification.headers().get("SID")).contains(sid);
        assertThat(notification.headers().get("SEQ")).contains("1");
        assertThat(notification.headers().get("NTS")).contains("upnp:propchange");
        assertThat(notification.body()).contains("<SystemUpdateID>42</SystemUpdateID>");
        assertThat(notification.body()).contains("Hello &amp; World");
    }

    @Test
    void publishIncrementsSequencePerSubscription() throws Exception {
        var subscribe = server.handle("SUBSCRIBE",
                subscribeHeaders(callbackUrl("/callback/svc6"), "Second-300"));
        var sid = subscribe.headers().get("SID");

        server.publish(Map.of("A", "1"));
        server.publish(Map.of("B", "2"));

        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (notifications.size() < 2 && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertThat(notifications).hasSize(2);
        // NOTIFYs are fire-and-forget on virtual threads — they may arrive
        // out of order; the SEQ values let a consumer reorder, so assert
        // the set, not the order.
        var seqs = notifications.stream()
                .map(n -> n.headers().get("SEQ").getFirst())
                .sorted()
                .toList();
        assertThat(seqs).containsExactly("1", "2");
        assertThat(notifications.stream().allMatch(n -> n.headers().get("SID").contains(sid)))
                .isTrue();
    }

    @Test
    void publishAfterUnsubscribeDeliversNothing() throws Exception {
        var subscribe = server.handle("SUBSCRIBE",
                subscribeHeaders(callbackUrl("/callback/svc7"), "Second-300"));
        var sid = subscribe.headers().get("SID");
        server.handle("UNSUBSCRIBE", Map.of("SID", sid));

        server.publish(Map.of("A", "1"));

        // Give a stray (nonexistent) delivery a chance to arrive
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertThat(notifications).isEmpty();
    }

    @Test
    void closeDropsSubscriptions() {
        server.handle("SUBSCRIBE",
                subscribeHeaders(callbackUrl("/callback/svc8"), "Second-300"));
        server.close();
        assertThat(server.getSubscriptions()).isEmpty();
    }

}
