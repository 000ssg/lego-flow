package ssg.legoflow.database.redis.server;

import org.junit.jupiter.api.*;
import ssg.legoflow.database.redis.client.RedisClient;
import ssg.legoflow.database.redis.client.RedisSubscriber;
import ssg.legoflow.database.redis.protocol.RespType;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.*;

/**
 * Pub/sub (SUBSCRIBE/UNSUBSCRIBE/PSUBSCRIBE/PUNSUBSCRIBE/PUBLISH/PUBSUB)
 * between two loopback clients: one subscriber, one publisher.
 *
 * <p>Confirmation messages are read with the raw client (execute/receive);
 * the {@link RedisSubscriber} is used for the published messages. Note the
 * manager's count semantics: a confirmation carries the client's TOTAL
 * remaining subscriptions (channels + patterns) after the operation.
 *
 * <p>Load-tolerance scale (D-31/D-38): the teardown-state poll in
 * {@code @AfterEach} runs the 30 s scale and the class backstop
 * outlasts a single stall regime (run 132310500806).
 */
@Timeout(60)
class PubSubTest {

    private static RedisServer server;
    private RedisClient subClient;
    private RedisClient pubClient;
    private RedisSubscriber subscriber;

    @BeforeAll
    static void startServer() throws IOException {
        server = new RedisServer();
        server.start(0);
    }

    @AfterAll
    static void stopServer() { server.close(); }

    @BeforeEach
    void connect() throws IOException {
        subClient = new RedisClient("127.0.0.1", server.port());
        subClient.connect();
        pubClient = new RedisClient("127.0.0.1", server.port());
        pubClient.connect();
        subscriber = subClient.subscriber();
    }

    @AfterEach
    void disconnect() throws Exception {
        subClient.close();
        pubClient.close();
        // The server removes a closed client (and its pub/sub subscriptions)
        // on the session thread when it observes the closed transport —
        // asynchronously to the client-side close(). Under full-graph
        // --parallel CI load (D-38) that teardown can lag into the next
        // test, whose PUBLISH would then count the stale subscription
        // (run 132310500806: psubscribePatternDeliversPmessage expected
        // 1 but was 2). Wait for both sessions to be gone — 30 s policy
        // scale. The finally block removes pub/sub state before the
        // client leaves the tracked set, so connectedClients()==0
        // implies all subscriptions are gone.
        awaitUntil(() -> server.connectedClients() == 0, 30, TimeUnit.SECONDS);
    }

    /** Bounded teardown-state poll (D-38 30 s scale); fails on expiry. */
    private static void awaitUntil(BooleanSupplier condition, long timeout,
                                   TimeUnit unit) throws InterruptedException {
        var deadline = System.nanoTime() + unit.toNanos(timeout);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                fail("teardown condition not met within " + timeout + " " + unit);
            }
            LockSupport.parkNanos(1_000_000L); // 1 ms
        }
    }

    private static List<String> confirmation(RespType r) {
        return RedisClient.extractStringList((RespType.Array) r);
    }

    @Test
    void subscribeConfirmationAndPublish() throws IOException {
        assertThat(confirmation(subClient.execute("SUBSCRIBE", "news")))
                .containsExactly("subscribe", "news", "1");

        assertThat(RedisClient.extractLong(pubClient.execute("PUBLISH", "news", "hello"))).isEqualTo(1);

        var message = subscriber.nextMessage();
        assertThat(message).isNotNull();
        assertThat(message.type()).isEqualTo("message");
        assertThat(message.channel()).isEqualTo("news");
        assertThat(message.message()).isEqualTo("hello");
        // nextMessage also offers the message to the poll queue (dual delivery)
        assertThat(subscriber.poll()).isEqualTo(message);
        assertThat(subscriber.poll()).isNull();
    }

    @Test
    void publishWithoutSubscribersDeliversNothing() throws IOException {
        assertThat(RedisClient.extractLong(pubClient.execute("PUBLISH", "lonely", "x"))).isEqualTo(0);
    }

    @Test
    void multipleChannelsEachReceiveOnlyTheirs() throws IOException {
        assertThat(confirmation(subClient.execute("SUBSCRIBE", "a", "b"))).containsExactly("subscribe", "a", "1");
        assertThat(confirmation(subClient.receive())).containsExactly("subscribe", "b", "2");

        assertThat(RedisClient.extractLong(pubClient.execute("PUBLISH", "a", "to-a"))).isEqualTo(1);
        assertThat(RedisClient.extractLong(pubClient.execute("PUBLISH", "b", "to-b"))).isEqualTo(1);

        var m1 = subscriber.nextMessage();
        var m2 = subscriber.nextMessage();
        assertThat(m1.channel()).isEqualTo("a");
        assertThat(m1.message()).isEqualTo("to-a");
        assertThat(m2.channel()).isEqualTo("b");
        assertThat(m2.message()).isEqualTo("to-b");
    }

    @Test
    void psubscribePatternDeliversPmessage() throws IOException {
        assertThat(confirmation(subClient.execute("PSUBSCRIBE", "news.*")))
                .containsExactly("psubscribe", "news.*", "1");

        assertThat(RedisClient.extractLong(pubClient.execute("PUBLISH", "news.sports", "goal"))).isEqualTo(1);
        var message = subscriber.nextMessage();
        assertThat(message.type()).isEqualTo("pmessage");
        assertThat(message.pattern()).isEqualTo("news.*");
        assertThat(message.channel()).isEqualTo("news.sports");
        assertThat(message.message()).isEqualTo("goal");
    }

    @Test
    void unsubscribeWithChannelAndBareUnsubscribe() throws IOException {
        subClient.execute("SUBSCRIBE", "a", "b");
        subClient.receive(); // second confirmation

        // unsubscribe a: b remains -> total count 1
        assertThat(confirmation(subClient.execute("UNSUBSCRIBE", "a")))
                .containsExactly("unsubscribe", "a", "1");
        // bare unsubscribe: all remaining channels, one confirmation each, count 0
        assertThat(confirmation(subClient.execute("UNSUBSCRIBE")))
                .containsExactly("unsubscribe", "b", "0");
    }

    @Test
    void punsubscribeBareDrainsAllPatterns() throws IOException {
        subClient.execute("PSUBSCRIBE", "p1");
        subClient.execute("PSUBSCRIBE", "p2");

        // bare punsubscribe answers for EVERY remaining pattern, in order
        assertThat(confirmation(subClient.execute("PUNSUBSCRIBE"))).containsExactly("punsubscribe", "p1", "1");
        assertThat(confirmation(subClient.receive())).containsExactly("punsubscribe", "p2", "0");
    }

    @Test
    void pubsubNumsubChannelsAndNumpat() throws IOException {
        subClient.execute("SUBSCRIBE", "news");
        subClient.execute("PSUBSCRIBE", "news.*");

        var numsub = RedisClient.extractStringList((RespType.Array) pubClient.execute("PUBSUB", "NUMSUB", "news", "other"));
        assertThat(numsub).containsExactly("news", "1", "other", "0");

        assertThat(RedisClient.extractStringList((RespType.Array) pubClient.execute("PUBSUB", "CHANNELS"))).contains("news");
        assertThat(RedisClient.extractStringList((RespType.Array) pubClient.execute("PUBSUB", "CHANNELS", "new*"))).contains("news");
        assertThat(RedisClient.extractStringList((RespType.Array) pubClient.execute("PUBSUB", "CHANNELS", "zzz*"))).isEmpty();

        assertThat(RedisClient.extractLong(pubClient.execute("PUBSUB", "NUMPAT"))).isEqualTo(1);

        var unknown = (RespType.Error) pubClient.execute("PUBSUB", "BOGUS");
        assertThat(unknown.fullMessage()).contains("unknown PUBSUB subcommand");
    }

    @Test
    void onMessageHandlerReceivesPairs() throws IOException {
        var seen = new CopyOnWriteArrayList<String>();
        subscriber.onMessage((channel, message) -> seen.add(channel + "=" + message));

        subClient.execute("SUBSCRIBE", "h");
        pubClient.execute("PUBLISH", "h", "v");
        subscriber.nextMessage();

        assertThat(seen).containsExactly("h=v");
    }
}
