package ssg.legoflow.interop.http;

import org.junit.jupiter.api.*;
import ssg.legoflow.http.client.HttpClientService;
import ssg.legoflow.http.core.HttpHeaders;
import ssg.legoflow.http.core.HttpMethod;
import ssg.legoflow.http.core.HttpRequest;
import ssg.legoflow.http.core.HttpResponse;
import ssg.legoflow.http.core.HttpStatus;
import ssg.legoflow.http.server.HttpRouter;
import ssg.legoflow.http.server.HttpServerService;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Interoperability test: the Lego Flow HTTP <b>service branch</b>
 * (DP/DF/service branch — the manager-driven channel datapath) in
 * BOTH roles against reference stacks.
 *
 * <p><b>Client role</b> — the lego {@link HttpClientService}
 * (non-blocking channel registered with the channel manager,
 * {@code PipelineHttpTransport} ring, the shared
 * {@code HttpExchangeCore} response read) against the reference server
 * <b>nginx</b>: the origin-form request target with a correct Host
 * header (the /echo endpoint), the exact JSON body + Content-Type
 * pass-through, the 404 negative path, and the RFC 7617 Basic-auth
 * round trip against nginx {@code auth_basic}.</p>
 *
 * <p><b>Server role</b> — the lego {@link HttpServerService}
 * (the manager's accept path, per-connection transport, the shared
 * {@code HttpExchangeCore.serveExchange}) driven by the reference
 * client <b>curl</b>: the 200 round trip, the POST body round trip
 * (curl's Content-Length body must arrive complete and be echoed
 * exactly), and the 404 negative path.</p>
 *
 * <p><b>Load-tolerance budgets</b>: the service client runs the 30 s
 * read budget (the D-38 scale — a hang detector for the exchange's
 * selector/ring machinery; nginx answers in milliseconds, the lego
 * machinery is the risk under interop-job load). The service server
 * runs its default 90 s per-connection read/flush budget (the 90 s
 * scale — it must outlast a legitimate client write-delivery worst
 * case); curl runs {@code --max-time 30}.</p>
 *
 * @since 0.3.0
 */
@Tag("interop-web")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HttpServiceBranchInteropTest {

    private static final String NGINX_HOST = "127.0.0.1";
    private static final int NGINX_PORT = Integer.getInteger("interop.nginx.port", 8080);
    private static final String SERVER_HOST = "127.0.0.1";

    private static final String USER = "legouser";
    private static final String PASSWORD = "legopass";

    private DefaultServiceContext ctx;
    private SelectableChannelManager manager;
    private HttpClientService nginxClient;
    private HttpServerService legoServer;

    @BeforeAll
    void setUp() throws Exception {
        // readiness: the nginx service of this compose group must answer
        boolean ready = false;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        String last = "not reached";
        while (System.nanoTime() < deadline) {
            try {
                var proc = new ProcessBuilder(
                        "curl", "-s", "--max-time", "5",
                        "http://" + NGINX_HOST + ":" + NGINX_PORT + "/health")
                        .redirectErrorStream(true).start();
                String body = readAll(proc.getInputStream());
                if (proc.waitFor(10, TimeUnit.SECONDS) && body.contains("\"status\":\"ok\"")) {
                    ready = true;
                    break;
                }
                last = "unhealthy: " + body;
            } catch (IOException e) {
                last = "unreachable: " + e.getMessage();
            }
            Thread.sleep(500);
        }
        if (!ready) {
            throw new AssertionError("nginx origin not ready on " + NGINX_HOST + ":"
                    + NGINX_PORT + " within 30 s (" + last + "). Start it with: "
                    + "docker compose -f interop-tests/docker-compose.web.yml up -d");
        }

        // The manager-driven rig: one selector loop drives both the
        // service client and the service server of this test.
        ctx = new DefaultServiceContext(ServiceUser.anonymous());
        manager = new SelectableChannelManager(ctx, 8192, 50);
        ctx.setAttribute("channelManager", manager);
        manager.startEventLoop();

        // Client role: lego service client -> nginx.
        nginxClient = HttpClientService.builder(NGINX_HOST, NGINX_PORT)
                .name("interop-http-service-client")
                .readTimeout(30_000)
                .build();
        nginxClient.connect(ctx);

        // Server role: the lego service server, driven by curl.
        var router = new HttpRouter()
                .get("/", (c, r) -> HttpResponse.of(HttpStatus.OK, "lego service branch"))
                .post("/echo", (c, r) -> HttpResponse.of(HttpStatus.OK, r.getBodyAsString()));
        legoServer = HttpServerService.builder(SERVER_HOST, 0, router::dispatch)
                .name("interop-http-service-server")
                .build();
        legoServer.connect(ctx);
    }

    @AfterAll
    void tearDown() {
        if (nginxClient != null) {
            try { nginxClient.disconnect(ctx); } catch (Exception ignored) {}
        }
        if (legoServer != null) {
            try { legoServer.disconnect(ctx); } catch (Exception ignored) {}
        }
        if (manager != null) {
            manager.stopEventLoop();
            manager.close();
        }
    }

    // --- client role: lego HttpClientService -> nginx -------------------------

    @Test
    void testGetRequestReturns200WithBody() throws Exception {
        var response = nginxClient.send(HttpRequest.of(HttpMethod.GET, "/"));

        assertThat(response.getStatus()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBodyAsString()).contains("Lego Flow Interop Test");
    }

    @Test
    void testJsonApiBodyAndContentTypePassThrough() throws Exception {
        var response = nginxClient.send(HttpRequest.of(HttpMethod.GET, "/api/data"));

        assertThat(response.getStatus()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBodyAsString())
                .isEqualTo("{\"message\":\"Hello from nginx\",\"framework\":\"lego-flow-interop\"}");
        assertThat(response.getHeaders().get(HttpHeaders.CONTENT_TYPE))
                .isEqualTo("application/json");
    }

    @Test
    void testEchoEndpointSeesTheOriginFormTarget() throws Exception {
        // nginx /echo answers "$request_method $uri" — the service client
        // must present the request in ORIGIN FORM with a correct Host
        // header (the HttpExchangeCore.prepareRequest discipline).
        var response = nginxClient.send(HttpRequest.of(HttpMethod.GET, "/echo"));

        assertThat(response.getStatus()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBodyAsString().trim()).isEqualTo("GET /echo");
    }

    @Test
    void testNotFoundIs404() throws Exception {
        var response = nginxClient.send(HttpRequest.of(HttpMethod.GET, "/definitely-not-here"));

        assertThat(response.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void testBasicAuthRoundTripAgainstNginx() throws Exception {
        // RFC 7617 — the service client presents the Authorization
        // header; nginx auth_basic validates it against the htpasswd
        // fixture.
        var request = HttpRequest.of(HttpMethod.GET, "/protected");
        request.getHeaders().set(HttpHeaders.AUTHORIZATION, "Basic "
                + Base64.getEncoder().encodeToString(
                        (USER + ":" + PASSWORD).getBytes(StandardCharsets.UTF_8)));

        var response = nginxClient.send(request);

        assertThat(response.getStatus()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBodyAsString().trim()).isEqualTo("protected ok");
    }

    // --- server role: the lego HttpServerService, driven by curl ---------------

    @Test
    void testCurlGetIsServed() throws Exception {
        CurlResult result = curl(legoServer.port(), "/");

        assertThat(result.status()).isEqualTo(200);
        assertThat(result.body()).isEqualTo("lego service branch");
    }

    @Test
    void testCurlPostBodyIsEchoed() throws Exception {
        // curl's Content-Length body must arrive at the service server
        // COMPLETE (the readRequest CL-delimited read) and be echoed
        // exactly — a truncated body read would come back short.
        String body = "service-branch-interop-body-0123456789";
        CurlResult result = curl(legoServer.port(), "/echo",
                "-X", "POST", "-d", body);

        assertThat(result.status()).isEqualTo(200);
        assertThat(result.body()).isEqualTo(body);
    }

    @Test
    void testCurlGetUnknownPathIs404() throws Exception {
        CurlResult result = curl(legoServer.port(), "/definitely-not-here");

        assertThat(result.status()).isEqualTo(404);
        assertThat(result.body()).isEqualTo("Not Found");
    }

    // --- helpers -----------------------------------------------------------------

    /**
     * Runs one curl request against the lego service server and captures
     * status, headers and body (headers via {@code -D -}, body to a temp
     * file, status via {@code -w}) — the HttpAuthInteropTest pattern.
     */
    private static CurlResult curl(int port, String path, String... extraArgs) throws Exception {
        var bodyFile = java.nio.file.Files.createTempFile("http-svc-interop", ".body");
        var cmd = new java.util.ArrayList<String>();
        cmd.add("curl");
        cmd.add("-sS");
        cmd.add("--max-time");
        cmd.add("30");
        cmd.add("-D");
        cmd.add("-");
        cmd.add("-o");
        cmd.add(bodyFile.toString());
        cmd.add("-w");
        cmd.add("%{http_code}");
        for (String arg : extraArgs) {
            cmd.add(arg);
        }
        cmd.add("http://" + SERVER_HOST + ":" + port + path);
        try {
            var proc = new ProcessBuilder(cmd).redirectErrorStream(false).start();
            String stdout = readAll(proc.getInputStream());
            String curlError = readAll(proc.getErrorStream());
            boolean exited = proc.waitFor(10, TimeUnit.SECONDS);
            if (!exited) {
                proc.destroyForcibly();
                throw new AssertionError("curl did not exit within the budget");
            }
            String body = java.nio.file.Files.exists(bodyFile)
                    ? java.nio.file.Files.readString(bodyFile, StandardCharsets.UTF_8).trim()
                    : "";
            int sep = stdout.lastIndexOf('\n');
            String statusCode = (sep >= 0 ? stdout.substring(sep + 1) : stdout).trim();
            String headers = sep >= 0 ? stdout.substring(0, sep) : stdout;
            if (statusCode.length() != 3) {
                throw new AssertionError("curl failed (rc=" + proc.exitValue()
                        + "): " + curlError + " | stdout: " + stdout);
            }
            return new CurlResult(Integer.parseInt(statusCode), headers, body);
        } finally {
            java.nio.file.Files.deleteIfExists(bodyFile);
        }
    }

    private static String readAll(InputStream in) throws IOException {
        var out = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private record CurlResult(int status, String headers, String body) {
    }
}
