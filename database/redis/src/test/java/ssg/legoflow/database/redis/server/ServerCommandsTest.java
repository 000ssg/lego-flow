package ssg.legoflow.database.redis.server;

import org.junit.jupiter.api.*;
import ssg.legoflow.database.redis.client.RedisClient;
import ssg.legoflow.database.redis.protocol.RespType;

import java.io.IOException;

import static org.assertj.core.api.Assertions.*;

/**
 * Connection/server commands (PING, ECHO, INFO, DBSIZE, FLUSH*, SELECT,
 * COMMAND, CLIENT, CONFIG, DEBUG, HELLO, QUIT, RESET, EVAL*, CLUSTER)
 * against a self-started loopback server.
 */
class ServerCommandsTest {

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

    private static String bulk(RespType r) {
        return RedisClient.extractString(r);
    }

    @Test
    void pingNoArgAndWithMessage() throws IOException {
        assertThat(bulk(client.execute("PING"))).isEqualTo("PONG");
        assertThat(bulk(client.execute("PING", "hello"))).isEqualTo("hello");
    }

    @Test
    void echo() throws IOException {
        assertThat(bulk(client.execute("ECHO", "legoflow"))).isEqualTo("legoflow");
    }

    @Test
    void infoSections() throws IOException {
        var all = bulk(client.execute("INFO"));
        assertThat(all).contains("# Server", "redis_version:", "# Keyspace", "# Clients", "# Memory");
        var memory = bulk(client.execute("INFO", "memory"));
        assertThat(memory).contains("# Memory").doesNotContain("# Server");
        // keyspace reflects the current db after a SET
        client.execute("SET", "k", "v");
        assertThat(bulk(client.execute("INFO", "keyspace"))).contains("db0:keys=");
        // an unknown section matches nothing -> empty bulk
        assertThat(bulk(client.execute("INFO", "bogus"))).isEmpty();
    }

    @Test
    void dbsizeAndFlushdb() throws IOException {
        client.execute("SET", "a", "1");
        client.execute("SET", "b", "2");
        assertThat(RedisClient.extractLong(client.execute("DBSIZE"))).isEqualTo(2);
        assertThat(bulk(client.execute("FLUSHDB"))).isEqualTo("OK");
        assertThat(RedisClient.extractLong(client.execute("DBSIZE"))).isEqualTo(0);
    }

    @Test
    void selectDatabasesAndOutOfRange() throws IOException {
        assertThat(bulk(client.execute("SELECT", "2"))).isEqualTo("OK");
        client.execute("SET", "only", "here");
        assertThat(RedisClient.extractLong(client.execute("DBSIZE"))).isEqualTo(1);
        assertThat(bulk(client.execute("SELECT", "0"))).isEqualTo("OK");
        assertThat(RedisClient.extractLong(client.execute("DBSIZE"))).isEqualTo(0);
        var hi = (RespType.Error) client.execute("SELECT", "16");
        assertThat(hi.fullMessage()).contains("out of range");
        var lo = (RespType.Error) client.execute("SELECT", "-1");
        assertThat(lo.fullMessage()).contains("out of range");
    }

    @Test
    void clientSurface() throws IOException {
        var id = RedisClient.extractLong(client.execute("CLIENT", "ID"));
        assertThat(id).isPositive();
        assertThat(bulk(client.execute("CLIENT", "SETNAME", "probe"))).isEqualTo("OK");
        assertThat(bulk(client.execute("CLIENT", "GETNAME"))).isEqualTo("probe");
        var list = bulk(client.execute("CLIENT", "LIST"));
        assertThat(list).contains("id=" + id, "addr=", "name=probe", "db=0");
        var unknown = (RespType.Error) client.execute("CLIENT", "BOGUS");
        assertThat(unknown.fullMessage()).contains("unknown CLIENT subcommand");
        // GETNAME before any SETNAME -> null bulk
        var fresh = new RedisClient("127.0.0.1", server.port());
        fresh.connect();
        assertThat(((RespType.BulkString) fresh.execute("CLIENT", "GETNAME")).value()).isNull();
        fresh.close();
    }

    @Test
    void configGetSetAndUnknown() throws IOException {
        var get = (RespType.Array) client.execute("CONFIG", "GET", "save");
        assertThat(RedisClient.extractStringList(get)).containsExactly("save", "");
        var star = RedisClient.extractStringList((RespType.Array) client.execute("CONFIG", "GET", "*"));
        assertThat(star).containsExactly("save", "", "databases", "16");
        assertThat(bulk(client.execute("CONFIG", "SET", "save", ""))).isEqualTo("OK");
        assertThat(bulk(client.execute("CONFIG", "RESETSTAT"))).isEqualTo("OK");
        var unknown = (RespType.Error) client.execute("CONFIG", "BOGUS");
        assertThat(unknown.fullMessage()).contains("unknown CONFIG subcommand");
    }

    @Test
    void debugSleepAndNoop() throws IOException {
        assertThat(bulk(client.execute("DEBUG", "SLEEP", "0.01"))).isEqualTo("OK");
        assertThat(bulk(client.execute("DEBUG", "SOMETHING"))).isEqualTo("OK");
    }

    @Test
    void helloResp2And3() throws IOException {
        // RESP2 -> flat array: server redis version 7.0.0-legoflow proto 2 id ...
        var r2 = RedisClient.extractStringList((RespType.Array) client.execute("HELLO"));
        assertThat(r2.get(0)).isEqualTo("server");
        assertThat(r2.get(1)).isEqualTo("redis");
        assertThat(r2.get(5)).isEqualTo("2");
        // the RESP3 response is a map
        var map = (RespType.RespMap) client.execute("HELLO", "3");
        assertThat(map.entries().get(new RespType.SimpleString("proto"))).isEqualTo(new RespType.Integer(3));
        assertThat(map.entries().get(new RespType.SimpleString("server"))).isEqualTo(new RespType.SimpleString("redis"));
        // HELLO 3 SETNAME sets the client name
        client.execute("HELLO", "3", "SETNAME", "hello-name");
        assertThat(bulk(client.execute("CLIENT", "GETNAME"))).isEqualTo("hello-name");
        // unsupported protocol version
        var bad = (RespType.Error) client.execute("HELLO", "4");
        assertThat(bad.fullMessage()).contains("unsupported protocol version");
    }

    @Test
    void resetRestoresSessionState() throws IOException {
        client.execute("CLIENT", "SETNAME", "doomed");
        client.execute("SELECT", "3");
        assertThat(client.execute("RESET")).isEqualTo(new RespType.SimpleString("RESET"));
        // back on db 0, no client name
        assertThat(bulk(client.execute("CLIENT", "GETNAME"))).isNull();
    }

    @Test
    void evalAndEvalshaReportUnsupported() throws IOException {
        var eval = (RespType.Error) client.execute("EVAL", "return 1", "0");
        assertThat(eval.fullMessage()).contains("Lua");
        var evalsha = (RespType.Error) client.execute("EVALSHA", "abc123", "0");
        assertThat(evalsha.fullMessage()).contains("NOSCRIPT");
    }

    @Test
    void commandListingAndSubcommands() throws IOException {
        var all = (RespType.Array) client.execute("COMMAND");
        assertThat(all.elements().size()).isGreaterThan(10);
        // each entry: name, arity, flags, first, last, step
        assertThat(((RespType.Array) all.elements().get(0)).elements()).hasSize(6);
        var count = RedisClient.extractLong(client.execute("COMMAND", "COUNT"));
        assertThat(count).isEqualTo(all.elements().size());
        var docs = (RespType.Array) client.execute("COMMAND", "DOCS");
        assertThat(docs.elements()).isEmpty();
        var unknown = (RespType.Error) client.execute("COMMAND", "BOGUS");
        assertThat(unknown.fullMessage()).contains("unknown COMMAND subcommand");
    }

    @Test
    void clusterSubcommands() throws IOException {
        assertThat(bulk(client.execute("CLUSTER", "INFO"))).contains("cluster_enabled:0", "cluster_state:ok");
        assertThat(bulk(client.execute("CLUSTER", "MYID"))).isEqualTo("legoflow-node-0001");
        assertThat(bulk(client.execute("CLUSTER", "NODES"))).contains("myself,master", "127.0.0.1:" + server.port());
        var range = (RespType.Array) ((RespType.Array) client.execute("CLUSTER", "SLOTS")).elements().get(0);
        assertThat(RedisClient.extractLong(range.elements().get(0))).isEqualTo(0);
        assertThat(RedisClient.extractLong(range.elements().get(1))).isEqualTo(16383);
        // hash tags: {user}:name and {user} land in the same slot
        var tagged = RedisClient.extractLong(client.execute("CLUSTER", "KEYSLOT", "{user}:pref"));
        var bare = RedisClient.extractLong(client.execute("CLUSTER", "KEYSLOT", "user"));
        assertThat(tagged).isEqualTo(bare);
        assertThat(tagged).isBetween(0L, 16383L);
        var unknown = (RespType.Error) client.execute("CLUSTER", "BOGUS");
        assertThat(unknown.fullMessage()).contains("unknown CLUSTER subcommand");
    }

    @Test
    void quitReturnsOk() throws IOException {
        assertThat(bulk(client.execute("QUIT"))).isEqualTo("OK");
    }
}
