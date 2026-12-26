package ssg.legoflow.http.demo;

import ssg.legoflow.http.client.HttpClientService;
import ssg.legoflow.http.core.HttpMethod;
import ssg.legoflow.http.core.HttpRequest;
import ssg.legoflow.http.core.HttpResponse;
import ssg.legoflow.http.core.HttpStatus;
import ssg.legoflow.http.server.HttpRouter;
import ssg.legoflow.http.server.HttpServerService;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * Service-branch HTTP demo: the DP/DF/service branch of the HTTP module —
 * the {@link HttpServerService} (the channel manager's accept path, a
 * per-connection {@code PipelineHttpTransport}) serving the
 * {@link HttpClientService} (a per-exchange channel on the same manager,
 * the branch-neutral {@code HttpExchangeCore} exchange logic both sides
 * share) over loopback TCP.
 *
 * <p>Demonstrates the manager-driven datapath end to end: a GET round
 * trip, a POST body round trip, and the 404 routing — on the selector /
 * ring / parked-reader machinery, not on raw sockets.</p>
 *
 * @since 0.3.0
 */
public class ServiceBranchServerClientDemo {

    private static final Logger LOG = LoggerFactory.getLogger(ServiceBranchServerClientDemo.class);

    /** The demo's read budget (the D-38/D-39 scale — the demo runs in
     *  the full-graph part job under the documented 5–15 s dispatch
     *  regime, so a 30 s positive-path budget would read a healthy but
     *  stalled exchange as failed). */
    private static final long READ_TIMEOUT_MS = 90_000;

    /** Result of the demo run. */
    public record Result(boolean getOk, String getBody,
                         boolean postEchoed, String echoedBody,
                         boolean notFound, long requestCount) {
    }

    /**
     * Runs the demo: starts the manager rig + service server + service
     * client, performs a GET, a POST with a body, and an unmatched
     * route, then tears the rig down (clients before the server, the
     * manager last).
     *
     * @return the results summary
     * @since 0.3.0
     */
    public Result run() {
        var ctx = new DefaultServiceContext(ServiceUser.anonymous());
        var manager = new SelectableChannelManager(ctx, 8192, 50);
        ctx.setAttribute("channelManager", manager);
        manager.startEventLoop();

        var router = new HttpRouter()
                .get("/", (c, r) -> HttpResponse.of(HttpStatus.OK, "Hello, service branch!"))
                .post("/echo", (c, r) -> HttpResponse.of(HttpStatus.OK, r.getBodyAsString()));
        var server = HttpServerService.builder("127.0.0.1", 0, router::dispatch)
                .name("demo-http-server")
                .build();
        server.connect(ctx);

        var client = HttpClientService.builder("127.0.0.1", server.port())
                .name("demo-http-client")
                .readTimeout(READ_TIMEOUT_MS)
                .build();
        client.connect(ctx);

        try {
            // 1. GET round trip
            var get = client.send(HttpRequest.of(HttpMethod.GET, "/"));
            LOG.info("GET / -> {} ({})", get.getStatus().code(), get.getBodyAsString());

            // 2. POST body round trip
            var post = HttpRequest.of(HttpMethod.POST, "/echo");
            post.setBody(ByteBuffer.wrap(
                    "service branch body".getBytes(StandardCharsets.UTF_8)));
            var postResponse = client.send(post);
            LOG.info("POST /echo -> {} ({})", postResponse.getStatus().code(),
                    postResponse.getBodyAsString());

            // 3. Unmatched route -> 404
            var missing = client.send(HttpRequest.of(HttpMethod.GET, "/definitely-not-here"));
            LOG.info("GET /definitely-not-here -> {}", missing.getStatus().code());

            // The request count is taken on the exchange vthread and can
            // trail the client's read — wait for it (30 s scale, the
            // dispatch regime).
            long countDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
            while (server.getRequestCount() < 3 && System.nanoTime() < countDeadline) {
                Thread.sleep(10);
            }

            return new Result(
                    get.getStatus() == HttpStatus.OK,
                    get.getBodyAsString(),
                    postResponse.getStatus() == HttpStatus.OK
                            && "service branch body".equals(postResponse.getBodyAsString()),
                    postResponse.getBodyAsString(),
                    missing.getStatus() == HttpStatus.NOT_FOUND,
                    server.getRequestCount());
        } catch (Exception e) {
            throw new RuntimeException("Service-branch HTTP demo failed", e);
        } finally {
            try {
                if (client.isConnected()) {
                    client.disconnect(ctx);
                }
            } catch (Exception ignored) {
            }
            try {
                server.disconnect(ctx);
            } catch (Exception ignored) {
            }
            manager.stopEventLoop();
            manager.close();
        }
    }

    /**
     * The entry point: runs the demo and prints the summary.
     *
     * @param args unused
     * @since 0.3.0
     */
    public static void main(String[] args) {
        var result = new ServiceBranchServerClientDemo().run();
        System.out.println("GET / -> " + result.getOk() + " (" + result.getBody() + ")");
        System.out.println("POST /echo -> " + result.postEchoed() + " (" + result.echoedBody() + ")");
        System.out.println("404 routing -> " + result.notFound());
        System.out.println("Requests served: " + result.requestCount());
    }
}
