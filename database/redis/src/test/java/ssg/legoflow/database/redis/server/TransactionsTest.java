package ssg.legoflow.database.redis.server;

import org.junit.jupiter.api.*;
import ssg.legoflow.database.redis.client.RedisClient;
import ssg.legoflow.database.redis.protocol.RespType;

import java.io.IOException;
import java.util.List;

import static org.assertj.core.api.Assertions.*;

/**
 * Transactions (MULTI/EXEC/DISCARD/WATCH/UNWATCH) with WATCH-based
 * optimistic locking, between two loopback clients.
 */
class TransactionsTest {

    private static RedisServer server;
    private RedisClient client;

    @BeforeAll
    static void startServer() throws IOException {
        server = new RedisServer();
        server.start(0);
    }

    @AfterAll
    static void stopServer() { server.close(); }

    @BeforeEach
    void connect() throws IOException {
        client = new RedisClient("127.0.0.1", server.port());
        client.connect();
        client.execute("FLUSHALL");
    }

    @AfterEach
    void disconnect() { client.close(); }

    private static List<RespType> execResults(RespType r) {
        assertThat(r).isInstanceOf(RespType.Array.class);
        var arr = (RespType.Array) r;
        assertThat(arr.elements()).isNotNull();
        return arr.elements();
    }

    @Test
    void multiExecRoundTrip() throws IOException {
        assertThat(RedisClient.extractString(client.execute("MULTI"))).isEqualTo("OK");
        assertThat(RedisClient.extractString(client.execute("SET", "k", "v"))).isEqualTo("QUEUED");
        assertThat(RedisClient.extractString(client.execute("GET", "k"))).isEqualTo("QUEUED");
        var results = execResults(client.execute("EXEC"));
        assertThat(results).hasSize(2);
        assertThat(results.get(0)).isEqualTo(new RespType.SimpleString("OK"));
        assertThat(RedisClient.extractString(results.get(1))).isEqualTo("v");
        // outside the transaction again
        assertThat(RedisClient.extractString(client.execute("GET", "k"))).isEqualTo("v");
    }

    @Test
    void execAndDiscardWithoutMultiAreErrors() throws IOException {
        var exec = (RespType.Error) client.execute("EXEC");
        assertThat(exec.fullMessage()).contains("EXEC without MULTI");
        var discard = (RespType.Error) client.execute("DISCARD");
        assertThat(discard.fullMessage()).contains("DISCARD without MULTI");
    }

    @Test
    void nestedMultiAndWatchInsideMultiAreErrors() throws IOException {
        client.execute("MULTI");
        var nested = (RespType.Error) client.execute("MULTI");
        assertThat(nested.fullMessage()).contains("can not be nested");
        var watch = (RespType.Error) client.execute("WATCH", "k");
        assertThat(watch.fullMessage()).contains("WATCH inside MULTI is not allowed");
        client.execute("DISCARD");
    }

    @Test
    void discardRollsBackQueuedCommands() throws IOException {
        client.execute("MULTI");
        client.execute("SET", "k", "v");
        assertThat(RedisClient.extractString(client.execute("DISCARD"))).isEqualTo("OK");
        assertThat(RedisClient.extractString(client.execute("GET", "k"))).isNull();
    }

    @Test
    void watchConflictAbortsExec() throws IOException {
        client.execute("SET", "shared", "1");
        client.execute("WATCH", "shared");

        // another client modifies the watched key
        var other = new RedisClient("127.0.0.1", server.port());
        other.connect();
        other.execute("SET", "shared", "2");
        other.close();

        client.execute("MULTI");
        client.execute("SET", "shared", "3");
        var aborted = (RespType.Array) client.execute("EXEC");
        // watch validation failed -> null array
        assertThat(aborted.elements()).isNull();
        // the queued write never ran
        assertThat(RedisClient.extractString(client.execute("GET", "shared"))).isEqualTo("2");
    }

    @Test
    void watchWithoutConflictExecutes() throws IOException {
        client.execute("SET", "stable", "1");
        client.execute("WATCH", "stable");
        client.execute("MULTI");
        client.execute("SET", "stable", "2");
        var results = execResults(client.execute("EXEC"));
        assertThat(results).hasSize(1);
        assertThat(RedisClient.extractString(client.execute("GET", "stable"))).isEqualTo("2");
    }

    @Test
    void unwatchClearsWatchedKeys() throws IOException {
        client.execute("SET", "k", "1");
        client.execute("WATCH", "k");
        var other = new RedisClient("127.0.0.1", server.port());
        other.connect();
        other.execute("SET", "k", "2");
        other.close();
        client.execute("UNWATCH");
        client.execute("MULTI");
        client.execute("SET", "k", "3");
        var results = execResults(client.execute("EXEC"));
        assertThat(results).hasSize(1);
        assertThat(RedisClient.extractString(client.execute("GET", "k"))).isEqualTo("3");
    }
}
