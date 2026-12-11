package ssg.legoflow.upnp.controlpoint;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import ssg.legoflow.upnp.soap.SoapFault;
import ssg.legoflow.upnp.soap.SoapMessage;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import static org.assertj.core.api.Assertions.*;

/**
 * Wire tests for the remote {@link DeviceProxy} SOAP invocation surface:
 * service resolution (id / type URN / short form / not-found), the four
 * control-URL resolution arms (relative, relative against a slash-less
 * base, absolute path, absolute URL), the success / fault / transport-error
 * branches of {@code invokeAction} against a self-started loopback SOAP
 * endpoint, the lazy description-XML parse arms (empty / malformed XML),
 * and the diagnostic message-log captures.
 */
class DeviceProxySoapTest {

    private static final String SERVER_TYPE = "urn:schemas-upnp-org:service:ContentDirectory:1";

    private HttpServer server;
    private final List<String> requestPaths = new CopyOnWriteArrayList<>();

    /** One recorded request: the control path the SOAP POST landed on. */
    private record SoapCall(String path, String action) {}
    private final List<SoapCall> calls = new CopyOnWriteArrayList<>();

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            var body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            var request = SoapMessage.parseRequest(body);
            calls.add(new SoapCall(exchange.getRequestURI().getPath(), request.actionName()));
            String response;
            if ("FaultAction".equals(request.actionName())) {
                response = SoapMessage.serializeFault(new SoapFault(401, "Invalid Args"));
            } else if ("Browse".equals(request.actionName())) {
                response = SoapMessage.response(request.serviceType(), request.actionName(),
                        Map.of("Result", "<DIDL-Lite/>")).serializeResponse();
            } else {
                response = SoapMessage.response(request.serviceType(), request.actionName(),
                        Map.of()).serializeResponse();
            }
            var bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/xml; charset=\"UTF-8\"");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
    }

    private URL baseUrl() {
        try {
            return new URL("http://127.0.0.1:" + server.getAddress().getPort() + "/");
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    /** A single-service generic device; the control URL arm is parameterized. */
    private static String description(String controlUrl) {
        return """
                <?xml version="1.0"?>
                <root xmlns="urn:schemas-upnp-org:device-1-0">
                <specVersion><major>1</major><minor>0</minor></specVersion>
                <device>
                <deviceType>urn:device:rig:1</deviceType>
                <friendlyName>Rig Device</friendlyName>
                <manufacturer>Rig</manufacturer>
                <modelName>Rig</modelName>
                <UDN>uuid:proxy-soap-test</UDN>
                <serviceList>
                <service>
                <serviceType>urn:schemas-upnp-org:service:ContentDirectory:1</serviceType>
                <serviceId>urn:upnp-org:serviceId:ContentDirectory</serviceId>
                <SCPDURL>/cds.xml</SCPDURL>
                <controlURL>%s</controlURL>
                <eventSubURL>/cds/event</eventSubURL>
                </service>
                </serviceList>
                </device>
                </root>
                """.formatted(controlUrl);
    }

    private DeviceProxy proxy(String controlUrl, URL base) {
        return new DeviceProxy("uuid:proxy-soap-test", "Rig Device",
                "urn:device:rig:1", base, description(controlUrl));
    }

    @Test
    void invokeActionDeliversSoapAndReturnsOutputArguments() {
        var log = new UpnpMessageLog();
        log.setEnabled(true);
        var p = proxy("cds/control", baseUrl());
        p.setMessageLog(log);

        var out = p.invokeAction("urn:upnp-org:serviceId:ContentDirectory", "Browse", Map.of());

        assertThat(out).containsEntry("Result", "<DIDL-Lite/>");
        assertThat(calls).hasSize(1);
        assertThat(calls.getFirst().path()).isEqualTo("/cds/control");
        // The diagnostic log captured the request and the Result summary.
        var entries = log.getEntries();
        assertThat(entries).anySatisfy(e -> {
            assertThat(e.protocol()).isEqualTo("SOAP");
            assertThat(e.direction()).isEqualTo(">>>");
            assertThat(e.summary()).contains("Browse");
        });
        assertThat(entries).anySatisfy(e -> {
            assertThat(e.direction()).isEqualTo("<<<");
            assertThat(e.summary()).contains("DIDL-Lite");
        });
    }

    @Test
    void serviceResolvableByTypeUrnAndShortForm() {
        var p = proxy("cds/control", baseUrl());
        // Full serviceType URN.
        p.invokeAction(SERVER_TYPE, "GetSortingCapabilities", Map.of());
        // Short form — matches the serviceType by containment.
        p.invokeAction("ContentDirectory", "GetSortingCapabilities", Map.of());
        assertThat(calls).extracting(SoapCall::action)
                .containsExactly("GetSortingCapabilities", "GetSortingCapabilities");
        assertThat(calls).allSatisfy(c -> assertThat(c.path()).isEqualTo("/cds/control"));
    }

    @Test
    void faultResponseThrowsWithFaultDetails() {
        var log = new UpnpMessageLog();
        log.setEnabled(true);
        var p = proxy("cds/control", baseUrl());
        p.setMessageLog(log);

        assertThatThrownBy(() -> p.invokeAction("ContentDirectory", "FaultAction", Map.of()))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("401")
                .hasMessageContaining("Invalid Args");
        assertThat(log.getEntries()).anySatisfy(e -> assertThat(e.summary()).contains("FAULT"));
    }

    @Test
    void transportErrorThrowsWrapped() {
        var log = new UpnpMessageLog();
        log.setEnabled(true);
        // A control URL on a port nothing listens on — the HTTP leg fails.
        int deadPort;
        try (var probe = new ServerSocket(0)) {
            deadPort = probe.getLocalPort();
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        var base = "http://127.0.0.1:" + deadPort + "/";
        var p = new DeviceProxy("uuid:dead", "Dead", "urn:device:rig:1",
                url(base), description("cds/control"));
        p.setMessageLog(log);

        assertThatThrownBy(() -> p.invokeAction("ContentDirectory", "Browse", Map.of()))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("SOAP invocation failed");
        assertThat(log.getEntries()).anySatisfy(e -> assertThat(e.summary()).contains("ERROR"));
    }

    @Test
    void unknownServiceThrowsWithTheAvailableServiceList() {
        var p = proxy("cds/control", baseUrl());
        assertThatThrownBy(() -> p.invokeAction("Nope", "Browse", Map.of()))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("Nope")
                .hasMessageContaining("urn:upnp-org:serviceId:ContentDirectory");
    }

    @Test
    void proxyWithoutDescriptionXmlReportsNoServices() {
        var nullXml = new DeviceProxy("uuid:a", "A", "urn:device:rig:1", baseUrl(), null);
        assertThatThrownBy(() -> nullXml.invokeAction("ContentDirectory", "Browse", Map.of()))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("(none - no description XML)");

        var emptyXml = new DeviceProxy("uuid:b", "B", "urn:device:rig:1", baseUrl(), "");
        assertThatThrownBy(() -> emptyXml.invokeAction("ContentDirectory", "Browse", Map.of()))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("(none - no description XML)");
    }

    @Test
    void malformedXmlYieldsAnEmptyServiceList() {
        var p = new DeviceProxy("uuid:bad", "Bad", "urn:device:rig:1", baseUrl(), "<not-xml");
        assertThatThrownBy(() -> p.invokeAction("ContentDirectory", "Browse", Map.of()))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("(none - no description XML)");
    }

    @Test
    void controlUrlResolutionArms() {
        int port = server.getAddress().getPort();
        String schemeHost = "http://127.0.0.1:" + port;

        // (a) relative control URL against a trailing-slash base.
        proxy("cds/control", url(schemeHost + "/")).invokeAction("ContentDirectory", "Go", Map.of());
        // (b) relative control URL against a slash-less base (the base gains "/").
        proxy("cds/control", url(schemeHost)).invokeAction("ContentDirectory", "Go", Map.of());
        // (c) absolute-path control URL against a trailing-slash base (port kept).
        proxy("/abs/control", url(schemeHost + "/")).invokeAction("ContentDirectory", "Go", Map.of());
        // (d) absolute control URL — used verbatim.
        proxy("http://127.0.0.1:" + port + "/direct", url(schemeHost + "/"))
                .invokeAction("ContentDirectory", "Go", Map.of());

        assertThat(calls).extracting(SoapCall::path)
                .containsExactly("/cds/control", "/cds/control", "/abs/control", "/direct");
    }

    @Test
    void equalsHashCodeAndToString() throws Exception {
        var a = proxy("cds/control", baseUrl());
        var b = proxy("other/control", baseUrl());
        var other = new DeviceProxy("uuid:other", "Rig Device", "urn:device:rig:1",
                baseUrl(), description("cds/control"));
        assertThat(a).isEqualTo(b).hasSameHashCodeAs(b);
        assertThat(a).isNotEqualTo(other);
        assertThat(a.toString()).contains("uuid:proxy-soap-test").contains("Rig Device");
    }

    private static URL url(String s) {
        try {
            return new URL(s);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }
}
