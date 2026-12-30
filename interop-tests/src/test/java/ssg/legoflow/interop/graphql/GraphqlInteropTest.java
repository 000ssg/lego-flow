package ssg.legoflow.interop.graphql;

import org.junit.jupiter.api.*;
import ssg.legoflow.http.server.HttpRouter;
import ssg.legoflow.http.server.HttpServerService;
import ssg.legoflow.rpc.graphql.execution.ExecutionResult;
import ssg.legoflow.rpc.graphql.schema.*;
import ssg.legoflow.rpc.graphql.transport.http.GraphQLHttpClient;
import ssg.legoflow.rpc.graphql.transport.websocket.GraphQLWebSocketClient;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Interoperability test: Lego Flow GraphQL client &amp; server ↔ the
 * graphql-yoga / graphql-ws reference stacks.
 *
 * <p>Reference stack: the {@code graphql-server} container
 * (graphql-yoga 5.24.6 + graphql-ws 5.16.2, built from
 * {@code docker/graphql-server}, listening on the standard port 4000
 * internally, published as custom host port 8400 — the container keeps
 * the reference-side port standard, the host-side mapping moves per the
 * standard-published-port coupling lesson of CI 139393713886). One
 * canonical executable schema is served on one port through the two
 * de-facto reference stacks of their protocols:
 * <ul>
 *   <li><b>GraphQL over HTTP</b> — graphql-yoga (the maintained
 *       reference implementation of the spec) on POST /graphql;</li>
 *   <li><b>subscriptions</b> — graphql-ws (the spec authors' reference
 *       implementation of the graphql-transport-ws protocol), because
 *       yoga 5.x carries NO websocket transport at all (verified live:
 *       the whole 5.24.6 dependency tree has no transport-ws
 *       implementation; yoga 4.0.5 / 3.9.2 checked the same way).</li>
 * </ul>
 *
 * <p>Three legs:
 * <ol>
 *   <li><b>Client role</b> — the lego {@link GraphQLHttpClient} (a real
 *       socket via java.net.http) queries the yoga endpoint: nested
 *       selections, arguments, variables, fragments, mutation, the
 *       field-error shape, the validation-error message, introspection.</li>
 *   <li><b>Server role</b> — the lego {@link ssg.legoflow.rpc.graphql.transport.http.GraphQLHttpHandler}
 *       (previously exercised only against in-memory objects) served on a
 *       real socket by the service-branch {@link HttpServerService},
 *       driven by curl: POST application/json, POST application/graphql,
 *       GET query params, the mutation + throwing-resolver error shape.</li>
 *   <li><b>Subscription role</b> — the lego {@link GraphQLWebSocketClient}
 *       (java.net.http.WebSocket, graphql-transport-ws) against
 *       graphql-ws: the fixed three-tick sequence, the one-shot query
 *       over WS, and the error message.</li>
 * </ol>
 *
 * <p>Reference behavior was verified live before pinning (evidence
 * gate): yoga REDACTS internal resolver messages ("Unexpected error." +
 * extensions.code, not the exception text) and answers content-type
 * {@code application/json; charset=utf-8}; graphql-ws answers one-shot
 * queries with next+complete and validation failures with an {@code
 * error} message whose payload is a LIST of errors. The lego server
 * role surfaces the FULL resolver message (its engine's documented
 * behavior) — each leg asserts its own reference's shape.
 *
 * <p>Order independence (region ownership, the filetransfer one-login
 * lesson): the reference store is append-only — the single
 * {@code createUser} mutation (client AND server role, each on its own
 * store) is owned by exactly one test per leg, and every list
 * assertion asserts the STABLE PREFIX (the seed users in insertion
 * order), never an exact tail, so an appended user can never flip a
 * read test.
 *
 * <p>Configuration via system properties:
 *   interop.graphql.host (default: localhost)
 *   interop.graphql.port (default: 8400 — the custom host port the
 *   compose file publishes; the container stays on 4000 internally)
 */
@Tag("interop-rpc")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GraphqlInteropTest {

    private static final String SERVER_HOST = "127.0.0.1";

    private final String host = System.getProperty("interop.graphql.host", "localhost");
    private final int port = Integer.parseInt(System.getProperty("interop.graphql.port", "8400"));

    // --- client role: lego -> yoga
    private GraphQLHttpClient client;

    // --- server role: curl -> lego (the channel-manager rig)
    private DefaultServiceContext ctx;
    private SelectableChannelManager manager;
    private HttpServerService legoServer;
    private int legoPort;

    // --- subscription role: lego WS -> graphql-ws
    private GraphQLWebSocketClient wsClient;

    @BeforeAll
    void setUp() throws Exception {
        // readiness: the reference must answer a real GraphQL round trip
        // (the published leg verified FROM THE HOST)
        String endpoint = "http://" + host + ":" + port + "/graphql";
        boolean ready = false;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        String last = "not reached";
        while (System.nanoTime() < deadline) {
            try {
                var proc = new ProcessBuilder(
                        "curl", "-s", "--max-time", "5", "-X", "POST",
                        "-H", "content-type: application/json",
                        "-d", "{\"query\":\"{ __typename }\"}", endpoint)
                        .redirectErrorStream(true).start();
                String body = readAll(proc.getInputStream());
                if (proc.waitFor(10, TimeUnit.SECONDS) && body.contains("\"Query\"")) {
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
            throw new AssertionError("graphql reference not ready on " + endpoint + " within 30 s ("
                    + last + "). Start it with: docker compose -f interop-tests/docker-compose.rpc.yml up -d");
        }

        // client role
        this.client = new GraphQLHttpClient(endpoint);

        // server role: the lego handler on the service-branch server
        ctx = new DefaultServiceContext(ServiceUser.anonymous());
        manager = new SelectableChannelManager(ctx, 8192, 50);
        ctx.setAttribute("channelManager", manager);
        manager.startEventLoop();
        var handler = new ssg.legoflow.rpc.graphql.transport.http.GraphQLHttpHandler(
                buildReferenceSchema(SEED_USERS, NEXT_ID));
        var router = new HttpRouter()
                .get("/graphql", handler)
                .post("/graphql", handler);
        legoServer = HttpServerService.builder(SERVER_HOST, 0, router::dispatch)
                .name("interop-graphql-server")
                .build();
        legoServer.connect(ctx);
        this.legoPort = legoServer.port();

        // subscription role: the handshake blocks until connection_ack
        wsClient = new GraphQLWebSocketClient("ws://" + host + ":" + port + "/graphql");
        wsClient.connect();
        assertThat(wsClient.isConnected()).isTrue();
    }

    @AfterAll
    void tearDown() {
        if (wsClient != null) {
            try { wsClient.close(); } catch (Exception ignored) {}
        }
        if (legoServer != null) {
            try { legoServer.disconnect(ctx); } catch (Exception ignored) {}
        }
        if (manager != null) {
            manager.stopEventLoop();
            manager.close();
        }
    }

    // ── client role: the lego GraphQLHttpClient → yoga ──

    @Test
    void testQueryWithArgumentAndNestedSelections() {
        var result = client.execute(
                "{ user(id: \"1\") { name email friends { name } } }", null, null);
        assertThat(result.hasErrors()).isFalse();
        @SuppressWarnings("unchecked")
        var data = (Map<String, Object>) result.getData();
        @SuppressWarnings("unchecked")
        var user = (Map<String, Object>) data.get("user");
        assertThat(user.get("name")).isEqualTo("ada");
        assertThat(user.get("email")).isEqualTo("ada@example.com");
        @SuppressWarnings("unchecked")
        var friends = (List<Map<String, Object>>) user.get("friends");
        assertThat(friends).hasSize(2);
        assertThat(friends.get(0).get("name")).isEqualTo("grant");
        assertThat(friends.get(1).get("name")).isEqualTo("linus");
    }

    @Test
    void testQueryWithVariables() {
        var result = client.execute(
                "query GetUser($id: ID!) { user(id: $id) { name email } }",
                "GetUser", Map.of("id", "2"));
        assertThat(result.hasErrors()).isFalse();
        @SuppressWarnings("unchecked")
        var data = (Map<String, Object>) result.getData();
        @SuppressWarnings("unchecked")
        var user = (Map<String, Object>) data.get("user");
        assertThat(user.get("name")).isEqualTo("grant");
        assertThat(user.get("email")).isEqualTo("grant@example.com");
    }

    @Test
    void testQueryWithFragment() {
        var result = client.execute(
                "{ users { ...F } } fragment F on User { id name }", null, null);
        assertThat(result.hasErrors()).isFalse();
        @SuppressWarnings("unchecked")
        var data = (Map<String, Object>) result.getData();
        @SuppressWarnings("unchecked")
        var users = (List<Map<String, Object>>) data.get("users");
        // the stable prefix: the seed users in insertion order. The
        // createUser mutation (a different test) appends — asserting the
        // prefix, not the tail, keeps this test order-independent.
        assertThat(users).hasSizeGreaterThanOrEqualTo(3);
        assertThat(users.get(0)).containsEntry("id", "1").containsEntry("name", "ada");
        assertThat(users.get(1)).containsEntry("id", "2").containsEntry("name", "grant");
        assertThat(users.get(2)).containsEntry("id", "3").containsEntry("name", "linus");
    }

    @Test
    void testMutationCreateUser() {
        // owns the ONLY createUser write against the reference store —
        // the seed ids are 1..3, so the created id is deterministically 4
        var result = client.execute(
                "mutation { createUser(name: \"marie\", email: \"marie@example.com\") { id name email } }",
                null, null);
        assertThat(result.hasErrors()).isFalse();
        @SuppressWarnings("unchecked")
        var data = (Map<String, Object>) result.getData();
        @SuppressWarnings("unchecked")
        var user = (Map<String, Object>) data.get("createUser");
        assertThat(user.get("id")).isEqualTo("4");
        assertThat(user.get("name")).isEqualTo("marie");
        assertThat(user.get("email")).isEqualTo("marie@example.com");
    }

    @Test
    void testFieldErrorShapeWithPartialData() {
        var result = client.execute("{ boom users { name } }", null, null);
        assertThat(result.hasErrors()).isTrue();
        assertThat(result.getErrors().get(0).message()).isEqualTo("Unexpected error.");
        // yoga REDACTS the internal resolver message (verified live: the
        // reference answers "Unexpected error." + extensions.code
        // INTERNAL_SERVER_ERROR, not the exception text)
        @SuppressWarnings("unchecked")
        var data = (Map<String, Object>) result.getData();
        assertThat(data.get("boom")).as("the failed field").isNull();
        assertThat(data.get("users")).as("partial data survives the field error").isNotNull();
    }

    @Test
    void testValidationErrorMessage() {
        var result = client.execute("{ user(id: \"1\") { bogus } }", null, null);
        assertThat(result.hasErrors()).isTrue();
        assertThat(result.getErrors().get(0).message())
                .startsWith("Cannot query field \"bogus\" on type \"User\"");
    }

    @Test
    void testIntrospection() {
        var result = client.execute(
                "{ __schema { queryType { name } mutationType { name } subscriptionType { name } } }",
                null, null);
        assertThat(result.hasErrors()).isFalse();
        @SuppressWarnings("unchecked")
        var data = (Map<String, Object>) result.getData();
        @SuppressWarnings("unchecked")
        var schema = (Map<String, Object>) data.get("__schema");
        assertThat(schema.get("queryType")).isEqualTo(Map.of("name", "Query"));
        assertThat(schema.get("mutationType")).isEqualTo(Map.of("name", "Mutation"));
        assertThat(schema.get("subscriptionType")).isEqualTo(Map.of("name", "Subscription"));
    }

    // ── server role: curl → the lego GraphQLHttpHandler (real socket) ──

    @Test
    void testCurlPostJsonQuery() throws Exception {
        var result = curl(legoPort, "/graphql",
                "-X", "POST",
                "-H", "content-type: application/json",
                "-d", "{\"query\":\"query U($id: ID!) { user(id: $id) { id name friends } }\","
                        + "\"variables\":{\"id\":\"1\"}}");
        assertThat(result.status()).isEqualTo(200);
        assertThat(result.body())
                .isEqualTo("{\"data\":{\"user\":{\"id\":\"1\",\"name\":\"ada\",\"friends\":[\"grant\",\"linus\"]}}}");
    }

    @Test
    void testCurlPostGraphqlContentType() throws Exception {
        // the application/graphql content type: the RAW query body, no JSON
        var result = curl(legoPort, "/graphql",
                "-X", "POST",
                "-H", "content-type: application/graphql",
                "-d", "{ user(id: \"1\") { id name } }");
        assertThat(result.status()).isEqualTo(200);
        assertThat(result.body()).isEqualTo("{\"data\":{\"user\":{\"id\":\"1\",\"name\":\"ada\"}}}");
    }

    @Test
    void testCurlGetWithQueryParams() throws Exception {
        // query: { user(id: "1") { id name } } — URL-encoded
        var result = curl(legoPort, "/graphql?query=%7B%20user%28id%3A%20%221%22%29%20%7B%20id%20name%20%7D%20%7D");
        assertThat(result.status()).isEqualTo(200);
        assertThat(result.body()).isEqualTo("{\"data\":{\"user\":{\"id\":\"1\",\"name\":\"ada\"}}}");
    }

    @Test
    void testCurlMutationAndFieldError() throws Exception {
        // owns the ONLY createUser write against the LEGO store (separate
        // from the reference store) — created id deterministically "4"
        var mutation = curl(legoPort, "/graphql",
                "-X", "POST",
                "-H", "content-type: application/json",
                "-d", "{\"query\":\"mutation C($n: String!) { createUser(name: $n) { id name email } }\","
                        + "\"variables\":{\"n\":\"neo\"}}");
        assertThat(mutation.status()).isEqualTo(200);
        assertThat(mutation.body())
                .isEqualTo("{\"data\":{\"createUser\":{\"id\":\"4\",\"name\":\"neo\",\"email\":null}}}");

        // the lego engine surfaces the FULL resolver message (its
        // documented behavior — the opposite of yoga's redaction)
        var error = curl(legoPort, "/graphql",
                "-X", "POST",
                "-H", "content-type: application/json",
                "-d", "{\"query\":\"{ boom users { name } }\"}");
        assertThat(error.status()).isEqualTo(200);
        assertThat(error.body()).contains("\"message\":\"boom field exploded\"");
        assertThat(error.body()).contains("\"boom\":null");
        assertThat(error.body()).contains("ada");
    }

    // ── subscription role: the lego GraphQLWebSocketClient → graphql-ws ──

    @Test
    void testSubscriptionReceivesAllEvents() throws Exception {
        // the reference tick is a fixed three-event sequence (1, 2, 3)
        // that then completes — 3 × 250 ms in the reference
        var events = new CopyOnWriteArrayList<Object>();
        var latch = new CountDownLatch(3);
        String id = wsClient.subscribe("subscription { tick }", null, null,
                r -> {
                    assertThat(r.hasErrors()).isFalse();
                    @SuppressWarnings("unchecked")
                    var data = (Map<String, Object>) r.getData();
                    events.add(data.get("tick"));
                    latch.countDown();
                });
        assertThat(latch.await(30, TimeUnit.SECONDS))
                .as("three tick events within the 30 s budget (D-38 scale)").isTrue();
        assertThat(events).containsExactly(1, 2, 3);
        wsClient.unsubscribe(id);
    }

    @Test
    void testWsOneShotQuery() {
        // a one-shot query over the WS leg: the reference answers next +
        // complete (verified live)
        var result = wsClient.execute("{ user(id: \"2\") { name } }", null, null);
        assertThat(result.hasErrors()).isFalse();
        @SuppressWarnings("unchecked")
        var data = (Map<String, Object>) result.getData();
        assertThat(data.get("user")).isEqualTo(Map.of("name", "grant"));
    }

    @Test
    void testWsQueryErrorSurfacesErrorResult() {
        // the reference answers a validation failure with an `error`
        // message whose payload is a LIST of errors (verified live)
        var result = wsClient.execute("{ bogusField }", null, null);
        assertThat(result.hasErrors()).isTrue();
        assertThat(result.getErrors().get(0).message())
                .startsWith("Cannot query field \"bogusField\" on type \"Query\"");
    }

    // ── helpers ─────────────────────────────────────────────────────────

    /**
     * The lego server-role store: the same seed data as the reference
     * (names instead of nested friend objects — the default Map.get
     * data fetcher serves it without a custom fetcher).
     */
    private static final List<Map<String, Object>> SEED_USERS = new ArrayList<>(List.of(
            user(1, "ada", "ada@example.com", "grant", "linus"),
            user(2, "grant", "grant@example.com", "ada"),
            user(3, "linus", null, "ada", "grant")));
    private static final AtomicInteger NEXT_ID = new AtomicInteger(4);

    private static Map<String, Object> user(int id, String name, String email, String... friends) {
        var u = new LinkedHashMap<String, Object>();
        u.put("id", String.valueOf(id));
        u.put("name", name);
        u.put("email", email);
        u.put("friends", Arrays.asList(friends));
        return u;
    }

    private static GraphQLSchema buildReferenceSchema(List<Map<String, Object>> users, AtomicInteger nextId) {
        var userType = ObjectType.of("User", List.of(
                FieldDefinition.of("id", NonNullType.of(ScalarType.ID)),
                FieldDefinition.of("name", NonNullType.of(ScalarType.STRING)),
                FieldDefinition.of("email", ScalarType.STRING),
                FieldDefinition.of("friends", NonNullType.of(ListType.of(NonNullType.of(ScalarType.STRING))))));

        var userField = FieldDefinition.of("user", userType,
                List.of(ArgumentDefinition.of("id", NonNullType.of(ScalarType.ID))));
        userField.dataFetcher(env -> {
            // two-step on purpose: inlining String.valueOf(env.getArgument(..))
            // makes javac infer T=char[] for the generic getArgument (the
            // more specific String.valueOf(char[]) overload) and emit a
            // checkcast char[] on the String value — a live-verified CCE
            var idArg = env.getArgument("id");
            var id = String.valueOf(idArg);
            return users.stream().filter(u -> id.equals(u.get("id"))).findFirst().orElse(null);
        });

        var usersField = FieldDefinition.of("users",
                NonNullType.of(ListType.of(NonNullType.of(userType))));
        usersField.dataFetcher(env -> new ArrayList<>(users));

        // throws on purpose — the field-error shape the tests assert
        var boomField = FieldDefinition.of("boom", ScalarType.STRING);
        boomField.dataFetcher(env -> {
            throw new IllegalStateException("boom field exploded");
        });

        var queryType = ObjectType.of("Query", List.of(userField, usersField, boomField));

        var createField = FieldDefinition.of("createUser", NonNullType.of(userType), List.of(
                ArgumentDefinition.of("name", NonNullType.of(ScalarType.STRING)),
                ArgumentDefinition.of("email", ScalarType.STRING)));
        createField.dataFetcher(env -> {
            // two-step String.valueOf: see the user fetcher's comment
            var nameArg = env.getArgument("name");
            var created = user(nextId.getAndIncrement(),
                    String.valueOf(nameArg),
                    (String) env.getArgument("email"));
            users.add(created);
            return created;
        });

        // throws on purpose — the mutation error shape
        var failField = FieldDefinition.of("fail", ScalarType.STRING);
        failField.dataFetcher(env -> {
            throw new IllegalStateException("mutation always fails");
        });

        var mutationType = ObjectType.of("Mutation", List.of(createField, failField));

        return GraphQLSchema.newSchema()
                .query(queryType)
                .mutation(mutationType)
                .build();
    }

    /**
     * Runs one curl request against the lego service server and captures
     * status and body (the HttpServiceBranchInteropTest pattern; 30 s
     * max-time + 10 s process budget — the D-38 scale).
     */
    private record CurlResult(int status, String body) {}

    private static CurlResult curl(int port, String path, String... extraArgs) throws Exception {
        var bodyFile = java.nio.file.Files.createTempFile("graphql-interop", ".body");
        var cmd = new ArrayList<String>();
        cmd.add("curl");
        cmd.add("-sS");
        cmd.add("--max-time");
        cmd.add("30");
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
            String statusCode = stdout.trim();
            if (statusCode.length() != 3) {
                throw new AssertionError("curl failed (rc=" + proc.exitValue()
                        + "): " + curlError + " | stdout: " + stdout);
            }
            return new CurlResult(Integer.parseInt(statusCode), body);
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
}
