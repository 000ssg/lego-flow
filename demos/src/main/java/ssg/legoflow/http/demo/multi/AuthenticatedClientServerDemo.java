package ssg.legoflow.http.demo.multi;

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
import ssg.legoflow.http.proxy.auth.BasicProxyAuth;
import ssg.legoflow.http.proxy.forward.ForwardProxy;
import ssg.legoflow.http.proxy.forward.ForwardProxyConfig;
import ssg.legoflow.http.proxy.forward.ForwardProxyServer;
import ssg.legoflow.http.server.HttpServerHost;
import ssg.legoflow.http.server.HttpRouter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.time.Duration;
import java.util.Set;

/**
 * Demo of the HTTP add-ons coupled with the HTTP core on REAL sockets:
 * the lego {@link HttpClient} (socket transport) talks to the lego
 * {@link HttpServerHost} carrying the http-auth add-on
 * ({@link AuthMiddleware} + {@link BasicAuthScheme}), directly and
 * through the http-proxy add-on ({@link ForwardProxyServer} with
 * {@link BasicProxyAuth}).
 *
 * <h2>Scenarios demonstrated</h2>
 * <ol>
 *   <li><b>Direct, unauthenticated</b> — the server answers 401 with a
 *       {@code WWW-Authenticate: Basic} challenge (RFC 7235 §3), never
 *       the protected body.</li>
 *   <li><b>Direct, authenticated</b> — the client presents
 *       {@code Authorization: Basic} (RFC 7617) and receives the
 *       protected body.</li>
 *   <li><b>Direct, wrong password</b> — rejected with 401.</li>
 *   <li><b>Excluded path</b> — a configured public path bypasses
 *       authentication entirely.</li>
 *   <li><b>Via the proxy, no proxy credentials</b> — the proxy answers
 *       407 with a {@code Proxy-Authenticate: Basic} challenge before
 *       touching the origin (RFC 7235 §4.3).</li>
 *   <li><b>Via the proxy, proxy authenticated, origin unauthenticated</b>
 *       — the proxy forwards; the ORIGIN's 401 challenge comes back
 *       through the proxy.</li>
 *   <li><b>Via the proxy, both credentials</b> — the full chain: proxy
 *       auth + origin auth, the protected body arrives.</li>
 * </ol>
 *
 * <p>Every exchange runs on loopback TCP — the client is the lego
 * socket transport and the servers are the lego socket hosts, so the
 * add-ons are demonstrated composing on the wire, not on in-memory
 * fakes.</p>
 *
 * @since 0.3.0
 */
public final class AuthenticatedClientServerDemo {

    private static final Logger LOG = LoggerFactory.getLogger(AuthenticatedClientServerDemo.class);

    private static final String HOST = "127.0.0.1";
    private static final String ORIGIN_USER = "demo-user";
    private static final String ORIGIN_PASSWORD = "demo-origin-pass";
    private static final String PROXY_USER = "proxy-user";
    private static final String PROXY_PASSWORD = "demo-proxy-pass";

    private AuthenticatedClientServerDemo() {}

    /**
     * Results of each demonstrated scenario.
     *
     * @param unauthenticatedChallenge  401 + Basic challenge, no body leak
     * @param authenticatedRoundTrip    200 + the protected body
     * @param wrongCredentialsRejected  401 on a wrong password
     * @param excludedPathBypass        public path served without credentials
     * @param proxyChallenge            407 + Proxy-Authenticate, origin untouched
     * @param proxyThenOriginChallenge  proxy passes, origin challenges (401)
     * @param fullChainAuthenticated    proxy + origin credentials → 200 + body
     * @since 0.3.0
     */
    public record Results(
            boolean unauthenticatedChallenge,
            boolean authenticatedRoundTrip,
            boolean wrongCredentialsRejected,
            boolean excludedPathBypass,
            boolean proxyChallenge,
            boolean proxyThenOriginChallenge,
            boolean fullChainAuthenticated
    ) {}

    /**
     * Runs every scenario and reports which ones behaved per spec.
     *
     * @return the per-scenario results
     * @throws Exception on infrastructure failure (bind, I/O)
     * @since 0.3.0
     */
    public static Results runAll() throws Exception {
        var origin = startOriginServer();
        try {
            var client = new HttpClient(new ClientConfig(StandardProfiles.clientStandard()));

            // --- direct client -> origin (http-auth add-on) ---------------
            var challenge = client.send(HOST, origin.port(),
                    HttpRequest.of(HttpMethod.GET, "/data"));
            boolean unauthenticated = challenge.getStatus().code() == 401
                    && String.valueOf(challenge.getHeaders().get(HttpHeaders.WWW_AUTHENTICATE))
                            .toLowerCase().startsWith("basic realm=")
                    && !challenge.getBodyAsString().contains("protected data");

            var authed = client.send(HOST, origin.port(),
                    withOriginCredentials(HttpRequest.of(HttpMethod.GET, "/data")));
            boolean authenticated = authed.getStatus().code() == 200
                    && authed.getBodyAsString().contains("protected data");

            var wrong = client.send(HOST, origin.port(),
                    withOriginCredentials(
                            HttpRequest.of(HttpMethod.GET, "/data"), "demo-origin-pass-wrong"));
            boolean wrongRejected = wrong.getStatus().code() == 401;

            var publicPath = client.send(HOST, origin.port(),
                    HttpRequest.of(HttpMethod.GET, "/public"));
            boolean excludedBypass = publicPath.getStatus().code() == 200
                    && publicPath.getBodyAsString().contains("public data");

            // --- client -> proxy -> origin (http-proxy + http-auth) -------
            var proxy = startProxy();
            try {
                var target = "http://" + HOST + ":" + origin.port();

                var proxyDenied = client.send(HOST, proxy.port(),
                        HttpRequest.of(HttpMethod.GET, target + "/data"));
                boolean proxyChallenge = proxyDenied.getStatus().code() == 407
                        && String.valueOf(proxyDenied.getHeaders()
                                .get("proxy-authenticate")).toLowerCase()
                                .startsWith("basic realm=");

                var originDenied = client.send(HOST, proxy.port(),
                        withProxyCredentials(
                                HttpRequest.of(HttpMethod.GET, target + "/data")));
                boolean proxyThenOrigin = originDenied.getStatus().code() == 401;

                var full = client.send(HOST, proxy.port(),
                        withProxyCredentials(
                                withOriginCredentials(
                                        HttpRequest.of(HttpMethod.GET, target + "/data"))));
                boolean fullChain = full.getStatus().code() == 200
                        && full.getBodyAsString().contains("protected data");

                LOG.info("Scenario results: unauthenticated={} authenticated={} wrong={} "
                                + "excluded={} proxyChallenge={} proxyThenOrigin={} fullChain={}",
                        unauthenticated, authenticated, wrongRejected, excludedBypass,
                        proxyChallenge, proxyThenOrigin, fullChain);
                return new Results(unauthenticated, authenticated, wrongRejected,
                        excludedBypass, proxyChallenge, proxyThenOrigin, fullChain);
            } finally {
                proxy.close();
            }
        } finally {
            origin.close();
        }
    }

    /**
     * Starts the origin server: protected /data + excluded /public,
     * Basic auth via the middleware.
     */
    private static OriginRig startOriginServer() throws Exception {
        var store = new InMemoryUserStore();
        store.addUser(ORIGIN_USER, ORIGIN_PASSWORD, Set.of("user"));
        var scheme = new BasicAuthScheme(store);
        var registry = new AuthSchemeRegistry().register(scheme);
        var authContext = AuthContext.ofRealm("lego-demo-auth");
        var filter = new AuthFilter(registry, authContext, "basic");

        var router = new HttpRouter();
        router.get("/data", (ctx, request) -> HttpResponse.of(HttpStatus.OK, "protected data"));
        router.get("/public", (ctx, request) -> HttpResponse.of(HttpStatus.OK, "public data"));
        var middleware = new AuthMiddleware(
                router::dispatch, filter, Set.of("/public"), Set.of());

        var server = new HttpServerHost(HOST, 0, middleware);
        server.start();
        LOG.info("Origin server with Basic auth listening on port {}", server.getPort());
        return new OriginRig(server);
    }

    /**
     * Starts the forward proxy with Basic proxy authentication in front
     * of the origin.
     */
    private static ProxyRig startProxy() throws Exception {
        var config = new ForwardProxyConfig();
        config.setProxyName("lego-demo-proxy");
        config.setAuthRequired(true);
        config.setConnectionTimeout(Duration.ofSeconds(10));
        config.setReadTimeout(Duration.ofSeconds(30));
        var proxy = new ForwardProxy(config);
        var auth = new BasicProxyAuth("lego-demo-proxy-auth");
        auth.addUser(PROXY_USER, PROXY_PASSWORD);
        proxy.setAuthenticator(auth);

        var server = new ForwardProxyServer(proxy, HOST, 0);
        server.start();
        LOG.info("Forward proxy with Basic auth listening on port {}", server.getPort());
        return new ProxyRig(server);
    }

    private static HttpRequest withOriginCredentials(HttpRequest request) {
        return withOriginCredentials(request, ORIGIN_PASSWORD);
    }

    private static HttpRequest withOriginCredentials(HttpRequest request, String password) {
        request.getHeaders().set(HttpHeaders.AUTHORIZATION,
                BasicAuthScheme.encodeCredentials(ORIGIN_USER, password));
        return request;
    }

    private static HttpRequest withProxyCredentials(HttpRequest request) {
        request.getHeaders().set("proxy-authorization",
                BasicAuthScheme.encodeCredentials(PROXY_USER, PROXY_PASSWORD));
        return request;
    }

    private record OriginRig(HttpServerHost server) implements AutoCloseable {
        int port() {
            return server.getPort();
        }

        @Override
        public void close() {
            server.close();
        }
    }

    private record ProxyRig(ForwardProxyServer server) implements AutoCloseable {
        int port() {
            return server.getPort();
        }

        @Override
        public void close() {
            server.close();
        }
    }

    public static void main(String[] args) throws Exception {
        var results = runAll();
        System.out.println("AuthenticatedClientServerDemo results:");
        System.out.println("  unauthenticated challenge : " + results.unauthenticatedChallenge());
        System.out.println("  authenticated round trip  : " + results.authenticatedRoundTrip());
        System.out.println("  wrong credentials rejected: " + results.wrongCredentialsRejected());
        System.out.println("  excluded path bypass      : " + results.excludedPathBypass());
        System.out.println("  proxy 407 challenge       : " + results.proxyChallenge());
        System.out.println("  proxy -> origin 401       : " + results.proxyThenOriginChallenge());
        System.out.println("  full chain authenticated  : " + results.fullChainAuthenticated());
    }
}
