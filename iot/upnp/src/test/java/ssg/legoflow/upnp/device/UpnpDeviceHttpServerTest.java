package ssg.legoflow.upnp.device;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import ssg.legoflow.upnp.gena.GenaEventServer;
import ssg.legoflow.upnp.soap.SoapMessage;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import static org.assertj.core.api.Assertions.*;

/**
 * Wire tests for the device-side {@link UpnpDeviceHttpServer}: static GET
 * resources (description, SCPD, content bytes), SOAP control dispatch
 * (success, unknown-action fault 401, invalid-args fault 402), the raw
 * GENA SUBSCRIBE path, 404s, and the lifecycle guards.
 *
 * <p>All traffic runs over 127.0.0.1 loopback; the client is the JDK
 * {@link HttpClient}.
 */
@Timeout(120)
class UpnpDeviceHttpServerTest {

    private static final String SERVICE_TYPE = "urn:schemas-upnp-org:service:ContentDirectory:1";

    private UpnpDeviceHttpServer host;
    private HttpClient client;

    @BeforeEach
    void startHost() throws Exception {
        host = new UpnpDeviceHttpServer("127.0.0.1", 0, "127.0.0.1");
        host.start();
        client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    @AfterEach
    void stopHost() {
        if (host != null) {
            host.stop();
        }
    }

    private URI url(String path) {
        return URI.create("http://127.0.0.1:" + host.getPort() + path);
    }

    private HttpResponse<String> get(String path) throws Exception {
        return client.send(HttpRequest.newBuilder(url(path)).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> post(String path, String body) throws Exception {
        return client.send(HttpRequest.newBuilder(url(path))
                .header("Content-Type", "text/xml; charset=\"utf-8\"")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    @Test
    void servesStaticXmlResources() throws Exception {
        host.addResource("/description.xml", "text/xml; charset=\"utf-8\"",
                "<root/>".getBytes(StandardCharsets.UTF_8));
        host.addResource("/contentDirectory/scpd.xml", "text/xml; charset=\"utf-8\"",
                "<scpd/>".getBytes(StandardCharsets.UTF_8));

        var description = get("/description.xml");
        assertThat(description.statusCode()).isEqualTo(200);
        assertThat(description.body()).isEqualTo("<root/>");
        assertThat(description.headers().firstValue("Content-Type").orElse(""))
                .contains("text/xml");

        var scpd = get("/contentDirectory/scpd.xml");
        assertThat(scpd.statusCode()).isEqualTo(200);
        assertThat(scpd.body()).isEqualTo("<scpd/>");
    }

    @Test
    void servesContentBytes() throws Exception {
        var payload = new byte[] {0, 1, 2, 3, 16, 32, 127, (byte) 250, (byte) 255};
        host.addResource("/media/7", "application/octet-stream", payload);

        var response = client.send(HttpRequest.newBuilder(url("/media/7")).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).containsExactly(payload);
        assertThat(response.headers().firstValue("Content-Type").orElse(""))
                .isEqualTo("application/octet-stream");
    }

    @Test
    void removeResourceStopsServing() throws Exception {
        host.addResource("/media/9", "application/octet-stream",
                "x".getBytes(StandardCharsets.UTF_8));
        assertThat(get("/media/9").statusCode()).isEqualTo(200);
        host.removeResource("/media/9");
        assertThat(get("/media/9").statusCode()).isEqualTo(404);
    }

    @Test
    void dispatchesSoapActionToOutputArguments() throws Exception {
        host.addControlEndpoint("/contentDirectory/control", (action, args) -> {
            if (!"Browse".equals(action)) {
                throw new IllegalArgumentException("Unknown action: " + action);
            }
            return Map.of("Echo", args.getOrDefault("In", ""), "Count", "42");
        });

        var body = SoapMessage.request(SERVICE_TYPE, "Browse", Map.of("In", "hello"))
                .serializeRequest();
        var response = post("/contentDirectory/control", body);
        assertThat(response.statusCode()).isEqualTo(200);

        var soap = SoapMessage.parseResponse(response.body());
        assertThat(soap.success()).isTrue();
        assertThat(soap.outputArguments()).containsEntry("Echo", "hello");
        assertThat(soap.outputArguments()).containsEntry("Count", "42");
    }

    @Test
    void unknownSoapActionFaults401() throws Exception {
        host.addControlEndpoint("/contentDirectory/control", (action, args) -> {
            throw new IllegalArgumentException("Unknown action: " + action);
        });

        var body = SoapMessage.request(SERVICE_TYPE, "Nope", Map.of()).serializeRequest();
        var response = post("/contentDirectory/control", body);
        assertThat(response.statusCode()).isEqualTo(500);

        var soap = SoapMessage.parseResponse(response.body());
        assertThat(soap.success()).isFalse();
        assertThat(soap.fault()).isNotNull();
        assertThat(soap.fault().errorCode()).isEqualTo(401);
    }

    @Test
    void invalidSoapArgsFault402() throws Exception {
        host.addControlEndpoint("/contentDirectory/control", (action, args) -> {
            // The dispatcher trusts argument types — a bad numeric value
            // surfaces as a NumberFormatException
            int n = Integer.parseInt(args.getOrDefault("N", "abc"));
            return Map.of("N", String.valueOf(n));
        });

        var body = SoapMessage.request(SERVICE_TYPE, "Get", Map.of("N", "abc"))
                .serializeRequest();
        var response = post("/contentDirectory/control", body);
        assertThat(response.statusCode()).isEqualTo(500);

        var soap = SoapMessage.parseResponse(response.body());
        assertThat(soap.success()).isFalse();
        assertThat(soap.fault().errorCode()).isEqualTo(402);
    }

    @Test
    void malformedSoapBodyGets400() throws Exception {
        host.addControlEndpoint("/contentDirectory/control",
                (action, args) -> Map.of());
        var response = post("/contentDirectory/control", "not-xml-at-all");
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.body()).contains("UPnPError");
    }

    @Test
    void unknownPathGets404() throws Exception {
        assertThat(get("/nope").statusCode()).isEqualTo(404);
    }

    @Test
    void genaSubscribeIssuesSidAndTimeout() throws Exception {
        var gena = new GenaEventServer();
        host.addEventEndpoint("/contentDirectory/event", gena);

        var request = HttpRequest.newBuilder(url("/contentDirectory/event"))
                .method("SUBSCRIBE", HttpRequest.BodyPublishers.noBody())
                .header("CALLBACK", "<http://127.0.0.1:1/callback/x>")
                .header("NT", "upnp:event")
                .header("TIMEOUT", "Second-300")
                .build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("SID").orElse("")).isNotBlank();
        assertThat(response.headers().firstValue("TIMEOUT").orElse(""))
                .isEqualTo("Second-300");

        var subscriptions = gena.getSubscriptions();
        assertThat(subscriptions).hasSize(1);
        assertThat(subscriptions.values().iterator().next().callbackUrl())
                .isEqualTo("http://127.0.0.1:1/callback/x");
    }

    @Test
    void genaSubscribeWithoutCallbackIsBadRequest() throws Exception {
        var gena = new GenaEventServer();
        host.addEventEndpoint("/contentDirectory/event", gena);

        var request = HttpRequest.newBuilder(url("/contentDirectory/event"))
                .method("SUBSCRIBE", HttpRequest.BodyPublishers.noBody())
                .header("NT", "upnp:event")
                .build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(gena.getSubscriptions()).isEmpty();
    }

    @Test
    void genaUnsubscribeWithoutSubscriptionIs412() throws Exception {
        var gena = new GenaEventServer();
        host.addEventEndpoint("/contentDirectory/event", gena);

        var request = HttpRequest.newBuilder(url("/contentDirectory/event"))
                .method("UNSUBSCRIBE", HttpRequest.BodyPublishers.noBody())
                .header("SID", "uuid:unknown@nowhere")
                .build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(412);
    }

    @Test
    void doubleStartThrows() {
        assertThatThrownBy(host::start)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already running");
    }

    @Test
    void baseUrlUsesAdvertisedHostAndBoundPort() throws Exception {
        var isolated = new UpnpDeviceHttpServer("127.0.0.1", 0, "example.local");
        isolated.start();
        try {
            assertThat(isolated.getBaseUrl())
                    .isEqualTo("http://example.local:" + isolated.getPort());
        } finally {
            isolated.stop();
        }
    }

    @Test
    void stopIsIdempotent() {
        host.stop();
        host.stop(); // must not throw
    }
}
