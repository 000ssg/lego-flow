package ssg.legoflow.interop.http;

import org.junit.jupiter.api.*;
import ssg.legoflow.http.auth.AuthContext;
import ssg.legoflow.http.auth.AuthFilter;
import ssg.legoflow.http.auth.AuthMiddleware;
import ssg.legoflow.http.auth.AuthSchemeRegistry;
import ssg.legoflow.http.auth.basic.BasicAuthScheme;
import ssg.legoflow.http.auth.basic.InMemoryUserStore;
import ssg.legoflow.http.client.HttpClient;
import ssg.legoflow.http.config.ClientConfig;
import ssg.legoflow.http.config.StandardProfiles;
import ssg.legoflow.http.core.HttpHeaders;
import ssg.legoflow.http.core.HttpMethod;
import ssg.legoflow.http.core.HttpRequest;
import ssg.legoflow.http.core.HttpResponse;
import ssg.legoflow.http.core.HttpStatus;
import ssg.legoflow.http.server.HttpServerHost;
import ssg.legoflow.http.server.HttpRouter;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Interoperability test: HTTP Basic authentication (RFC 7617) in BOTH
 * roles against reference stacks.
 *
 * <p><b>Server role</b> — the lego socket-bound server
 * ({@link HttpServerHost} + {@link AuthMiddleware} + {@link
 * BasicAuthScheme}) is driven by the reference client <b>curl</b>:
 * the 401 + {@code WWW-Authenticate: Basic} challenge (RFC 7235 §3),
 * the authenticated 200 round trip (RFC 7617 §2), rejection of wrong
 * credentials, and the path-exclusion bypass.</p>
 *
 * <p><b>Client role</b> — the lego {@link HttpClient} (real socket
 * transport) presents {@code Authorization: Basic} credentials to the
 * reference server <b>nginx</b> ({@code auth_basic} + htpasswd fixture):
 * the nginx 401 challenge, the authenticated 200, and rejection of a
 * wrong password.</p>
 *
 * @since 0.2.0
 */
@Tag("interop-web")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HttpAuthInteropTest {

    private static final String NGINX_HOST = "127.0.0.1";
    private static final int NGINX_PORT = Integer.getInteger("interop.nginx.port", 8080);
    private static final String SERVER_HOST = "127.0.0.1";
    private static final Duration BUDGET = Duration.ofSeconds(30);

    private static final String USER = "legouser";
    private static final String PASSWORD = "legopass";

    private HttpClient client;

    @BeforeAll
    void setUp() throws Exception {
        var config = new ClientConfig(StandardProfiles.clientMinimal());
        config.setConnectTimeout(Duration.ofSeconds(10));
        config.setReadTimeout(BUDGET);
        this.client = new HttpClient(config);

        // readiness: the nginx service of this compose group must answer
        long deadline = System.nanoTime() + BUDGET.toNanos();
        String last = "not reached";
        while (System.nanoTime() < deadline) {
            try {
                var proc = new ProcessBuilder(
                        "curl", "-s", "--max-time", "5",
                        "http://" + NGINX_HOST + ":" + NGINX_PORT + "/health")
                        .redirectErrorStream(true).start();
                String body = readAll(proc.getInputStream());
                if (proc.waitFor(10, TimeUnit.SECONDS) && body.contains("\"status\":\"ok\"")) {
                    return;
                }
                last = "unhealthy: " + body;
            } catch (IOException e) {
                last = "unreachable: " + e.getMessage();
            }
            Thread.sleep(500);
        }
        throw new AssertionError("nginx origin not ready on " + NGINX_HOST + ":"
                + NGINX_PORT + " within 30 s (" + last + "). Start it with: "
                + "docker compose -f interop-tests/docker-compose.web.yml up -d");
    }

    @AfterAll
    void tearDown() throws IOException {
        if (client != null) {
            client.close();
        }
    }

    // --- server role: lego HttpServerHost + AuthMiddleware, driven by curl ---

    /**
     * Starts the lego server: a router with a protected /data route and
     * an excluded /public route, wrapped in the Basic-auth middleware.
     */
    private ServerRig startAuthedServer() {
        var store = new InMemoryUserStore();
        store.addUser(USER, PASSWORD, Set.of("user"));
        var scheme = new BasicAuthScheme(store);
        var registry = new AuthSchemeRegistry().register(scheme);
        var authContext = AuthContext.ofRealm("lego-interop-auth");
        var filter = new AuthFilter(registry, authContext, "basic");

        var router = new HttpRouter();
        router.get("/data", (ctx, request) -> HttpResponse.of(HttpStatus.OK, "protected data"));
        router.get("/public", (ctx, request) -> HttpResponse.of(HttpStatus.OK, "public data"));
        var middleware = new AuthMiddleware(
                router::dispatch, filter, Set.of("/public"), Set.of());

        var server = new HttpServerHost(SERVER_HOST, 0, middleware);
        try {
            server.start();
        } catch (IOException e) {
            throw new AssertionError("Failed to start the authed server: " + e.getMessage(), e);
        }
        return new ServerRig(server);
    }

    @Test
    void testUnauthenticatedGets401WithBasicChallenge() throws Exception {
        try (var rig = startAuthedServer()) {
            CurlResult result = curl(rig.port(), "/data");

            assertThat(result.status()).isEqualTo(401);
            // RFC 7235 §3 / RFC 7617 — the challenge names the scheme and realm
            assertThat(result.headers().toLowerCase())
                    .contains("www-authenticate: basic realm=\"lego-interop-auth\"");
            // the protected body must not leak
            assertThat(result.body()).doesNotContain("protected data");
        }
    }

    @Test
    void testAuthenticatedRequestPasses() throws Exception {
        try (var rig = startAuthedServer()) {
            CurlResult result = curl(rig.port(), "/data",
                    "--user", USER + ":" + PASSWORD);

            assertThat(result.status()).isEqualTo(200);
            assertThat(result.body()).isEqualTo("protected data");
        }
    }

    @Test
    void testWrongPasswordGets401() throws Exception {
        try (var rig = startAuthedServer()) {
            CurlResult result = curl(rig.port(), "/data",
                    "--user", USER + ":wrongpassword");

            assertThat(result.status()).isEqualTo(401);
            assertThat(result.body()).doesNotContain("protected data");
        }
    }

    @Test
    void testExcludedPathIsServedWithoutAuth() throws Exception {
        try (var rig = startAuthedServer()) {
            CurlResult result = curl(rig.port(), "/public");

            assertThat(result.status()).isEqualTo(200);
            assertThat(result.body()).isEqualTo("public data");
            assertThat(result.headers().toLowerCase()).doesNotContain("www-authenticate");
        }
    }

    // --- client role: lego HttpClient -> nginx auth_basic ---------------------

    @Test
    void testClientUnauthenticatedGets401FromNginx() throws Exception {
        var response = client.send(NGINX_HOST, NGINX_PORT,
                HttpRequest.of(HttpMethod.GET, "/protected"));

        assertThat(response.getStatus().code()).isEqualTo(401);
        assertThat(response.getHeaders().get(HttpHeaders.WWW_AUTHENTICATE))
                .isEqualTo("Basic realm=\"Lego Interop\"");
        assertThat(response.getBodyAsString()).doesNotContain("protected ok");
    }

    @Test
    void testClientAuthenticatedGets200FromNginx() throws Exception {
        var request = HttpRequest.of(HttpMethod.GET, "/protected");
        // the client-side encoding the middleware's scheme also provides
        request.getHeaders().set(HttpHeaders.AUTHORIZATION,
                BasicAuthScheme.encodeCredentials(USER, PASSWORD));

        var response = client.send(NGINX_HOST, NGINX_PORT, request);

        assertThat(response.getStatus().code()).isEqualTo(200);
        assertThat(response.getBodyAsString().trim()).isEqualTo("protected ok");
    }

    @Test
    void testClientWrongPasswordGets401FromNginx() throws Exception {
        var request = HttpRequest.of(HttpMethod.GET, "/protected");
        request.getHeaders().set(HttpHeaders.AUTHORIZATION,
                BasicAuthScheme.encodeCredentials(USER, "wrongpassword"));

        var response = client.send(NGINX_HOST, NGINX_PORT, request);

        assertThat(response.getStatus().code()).isEqualTo(401);
        assertThat(response.getBodyAsString()).doesNotContain("protected ok");
    }

    // --- helpers -----------------------------------------------------------------

    /**
     * Runs one curl request against the lego server and captures status,
     * headers and body (headers via {@code -D -}, body to a temp file,
     * status via {@code -w}).
     */
    private static CurlResult curl(int port, String path, String... extraArgs) throws Exception {
        var bodyFile = java.nio.file.Files.createTempFile("auth-interop", ".body");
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
                    ? java.nio.file.Files.readString(bodyFile, java.nio.charset.StandardCharsets.UTF_8).trim()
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
        return out.toString(java.nio.charset.StandardCharsets.UTF_8);
    }

    private record CurlResult(int status, String headers, String body) {
    }

    private record ServerRig(HttpServerHost server) implements AutoCloseable {
        int port() {
            return server.getPort();
        }

        @Override
        public void close() {
            server.close();
        }
    }
}
