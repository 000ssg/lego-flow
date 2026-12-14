package ssg.legoflow.database.redis.server;

import org.junit.jupiter.api.*;
import ssg.legoflow.database.redis.client.RedisClient;
import ssg.legoflow.database.redis.protocol.RespType;

import java.io.IOException;
import java.util.List;

import static org.assertj.core.api.Assertions.*;

/**
 * Stream commands (XADD/XLEN/XRANGE/XREVRANGE/XREAD/XGROUP/XREADGROUP/XACK/
 * XPENDING/XCLAIM/XTRIM) against a self-started loopback server.
 */
class StreamCommandsTest {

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

    // ---- helpers ----

    private static RespType.Array entries(RespType response) {
        assertThat(response).isInstanceOf(RespType.Array.class);
        return (RespType.Array) response;
    }

    private static String entryId(RespType entry) {
        return RedisClient.extractString(((RespType.Array) entry).elements().get(0));
    }

    private static List<String> entryFields(RespType entry) {
        return RedisClient.extractStringList(((RespType.Array) entry).elements().get(1));
    }

    private String add(String key, String... fields) throws IOException {
        var args = new String[3 + fields.length];
        args[0] = "XADD";
        args[1] = key;
        args[2] = "*";
        System.arraycopy(fields, 0, args, 3, fields.length);
        return RedisClient.extractString(client.execute(args));
    }

    // ---- tests ----

    @Test
    void xaddReturnsEntryIdAndXlen() throws IOException {
        var id = add("s", "f1", "v1", "f2", "v2");
        assertThat(id).contains("-");
        assertThat(RedisClient.extractLong(client.execute("XLEN", "s"))).isEqualTo(1);
        var r = entries(client.execute("XRANGE", "s", "-", "+"));
        assertThat(r.elements()).hasSize(1);
        assertThat(entryId(r.elements().get(0))).isEqualTo(id);
        assertThat(entryFields(r.elements().get(0))).containsExactly("f1", "v1", "f2", "v2");
    }

    @Test
    void xaddExplicitId() throws IOException {
        assertThat(RedisClient.extractString(client.execute("XADD", "s", "1-1", "a", "b"))).isEqualTo("1-1");
        // a partial id (no sequence) resolves to <id>-0
        assertThat(RedisClient.extractString(client.execute("XADD", "s", "5", "a", "b"))).isEqualTo("5-0");
        assertThat(RedisClient.extractLong(client.execute("XLEN", "s"))).isEqualTo(2);
    }

    @Test
    void xaddNomkstreamArmIsAccepted() throws IOException {
        // NOMKSTREAM is parsed (the option arm) — the implementation creates the
        // stream regardless
        var id = RedisClient.extractString(client.execute("XADD", "missing", "NOMKSTREAM", "*", "f", "v"));
        assertThat(id).contains("-");
    }

    @Test
    void xaddMaxLenTrimsOldest() throws IOException {
        for (int i = 0; i < 5; i++) add("s", "n", String.valueOf(i));
        client.execute("XADD", "s", "MAXLEN", "3", "*", "n", "5");
        assertThat(RedisClient.extractLong(client.execute("XLEN", "s"))).isEqualTo(3);
        var r = entries(client.execute("XRANGE", "s", "-", "+"));
        // the three newest entries survive (3, 4, 5 in order)
        assertThat(((RespType.Array) r.elements().get(0)).elements()).hasSize(2);
        assertThat(entryFields(r.elements().get(0))).contains("3");
        assertThat(entryFields(r.elements().get(2))).contains("5");
    }

    @Test
    void xrangeWithCountAndOutOfRange() throws IOException {
        for (int i = 0; i < 3; i++) add("s", "n", String.valueOf(i));
        var all = entries(client.execute("XRANGE", "s", "-", "+"));
        assertThat(all.elements()).hasSize(3);
        var two = entries(client.execute("XRANGE", "s", "-", "+", "COUNT", "2"));
        assertThat(two.elements()).hasSize(2);
        var none = entries(client.execute("XRANGE", "s", "999999-9", "999999-10"));
        assertThat(none.elements()).isEmpty();
    }

    @Test
    void xrangeOnMissingStreamIsEmpty() throws IOException {
        var r = entries(client.execute("XRANGE", "missing", "-", "+"));
        assertThat(r.elements()).isEmpty();
    }

    @Test
    void xrevrangeReversesAndCounts() throws IOException {
        for (int i = 0; i < 3; i++) add("s", "n", String.valueOf(i));
        var all = entries(client.execute("XREVRANGE", "s", "+", "-"));
        assertThat(all.elements()).hasSize(3);
        // newest first
        assertThat(entryFields(all.elements().get(0))).contains("2");
        assertThat(entryFields(all.elements().get(2))).contains("0");
        var one = entries(client.execute("XREVRANGE", "s", "+", "-", "COUNT", "1"));
        assertThat(one.elements()).hasSize(1);
    }

    @Test
    void xreadStreamsFromBeginningAndFromLatest() throws IOException {
        add("s", "a", "1");
        add("s", "b", "2");
        // 0 -> everything
        var all = entries(client.execute("XREAD", "STREAMS", "s", "0"));
        var streamEntry = (RespType.Array) all.elements().get(0);
        assertThat(RedisClient.extractString(streamEntry.elements().get(0))).isEqualTo("s");
        assertThat(streamEntry.elements().get(1)).isInstanceOf(RespType.Array.class);
        assertThat(((RespType.Array) streamEntry.elements().get(1)).elements()).hasSize(2);
        // $ -> nothing newer
        var none = (RespType.Array) client.execute("XREAD", "STREAMS", "s", "$");
        assertThat(none.elements()).isNull();
    }

    @Test
    void xreadMultipleStreamsWithCount() throws IOException {
        add("s1", "a", "1");
        add("s2", "b", "2");
        add("s2", "c", "3");
        var r = entries(client.execute("XREAD", "COUNT", "1", "STREAMS", "s1", "s2", "0", "0"));
        assertThat(r.elements()).hasSize(2);
        assertThat(RedisClient.extractString(((RespType.Array) r.elements().get(0)).elements().get(0))).isEqualTo("s1");
        assertThat(((RespType.Array) ((RespType.Array) r.elements().get(1)).elements().get(1)).elements()).hasSize(1);
    }

    @Test
    void xgroupCreateMkstreamAndMissingStream() throws IOException {
        // MKSTREAM creates the stream when absent
        assertThat(RedisClient.extractString(client.execute("XGROUP", "CREATE", "s", "g", "0", "MKSTREAM")))
                .isEqualTo("OK");
        assertThat(RedisClient.extractLong(client.execute("XLEN", "s"))).isEqualTo(0);
        // duplicate create: the implementation ignores createGroup's false and
        // replies OK (real Redis replies BUSYGROUP)
        assertThat(RedisClient.extractString(client.execute("XGROUP", "CREATE", "s", "g", "0")))
                .isEqualTo("OK");
        // create without MKSTREAM on a missing stream -> error
        var err = (RespType.Error) client.execute("XGROUP", "CREATE", "missing", "g", "0");
        assertThat(err.fullMessage()).contains("requires the key to exist");
        // unknown subcommand
        var unknown = (RespType.Error) client.execute("XGROUP", "BOGUS");
        assertThat(unknown.fullMessage()).contains("unknown XGROUP subcommand");
    }

    @Test
    void xreadgroupDeliversNewThenPending() throws IOException {
        var id1 = add("s", "a", "1");
        var id2 = add("s", "b", "2");
        var id3 = add("s", "c", "3");
        client.execute("XGROUP", "CREATE", "s", "g", "0");

        // > delivers all three to consumer c1
        var fresh = entries(client.execute("XREADGROUP", "GROUP", "g", "c1", "STREAMS", "s", ">"));
        assertThat(fresh.elements()).hasSize(1);
        var delivered = ((RespType.Array) ((RespType.Array) fresh.elements().get(0)).elements().get(1)).elements();
        assertThat(delivered).hasSize(3);

        // ack one -> pending shrinks to two
        assertThat(RedisClient.extractLong(client.execute("XACK", "s", "g", id1))).isEqualTo(1);

        // XPENDING summary: count, min, max, per-consumer counts
        var pending = entries(client.execute("XPENDING", "s", "g"));
        assertThat(RedisClient.extractLong(pending.elements().get(0))).isEqualTo(2);
        assertThat(RedisClient.extractString(pending.elements().get(1))).isEqualTo(id2);
        assertThat(RedisClient.extractString(pending.elements().get(2))).isEqualTo(id3);
        var consumers = ((RespType.Array) pending.elements().get(3)).elements();
        var c1 = (RespType.Array) consumers.get(0);
        assertThat(RedisClient.extractString(c1.elements().get(0))).isEqualTo("c1");
        assertThat(RedisClient.extractString(c1.elements().get(1))).isEqualTo("2");

        // reading with 0 returns this consumer's pending entries
        var seen = entries(client.execute("XREADGROUP", "GROUP", "g", "c1", "STREAMS", "s", "0"));
        var pendingEntries = ((RespType.Array) ((RespType.Array) seen.elements().get(0)).elements().get(1)).elements();
        assertThat(pendingEntries).hasSize(2);

        // a second consumer with > gets nothing new -> null array
        var empty = (RespType.Array) client.execute("XREADGROUP", "GROUP", "g", "c2", "STREAMS", "s", ">");
        assertThat(empty.elements()).isNull();
    }

    @Test
    void xclaimMovesPendingToNewConsumer() throws IOException {
        var id1 = add("s", "a", "1");
        var id2 = add("s", "b", "2");
        client.execute("XGROUP", "CREATE", "s", "g", "0");
        client.execute("XREADGROUP", "GROUP", "g", "c1", "STREAMS", "s", ">");

        var claimed = entries(client.execute("XCLAIM", "s", "g", "c2", "0", id1, id2));
        assertThat(claimed.elements()).hasSize(2);
        assertThat(entryFields(claimed.elements().get(0))).contains("1");

        // both pending entries now belong to c2
        var pending = entries(client.execute("XPENDING", "s", "g"));
        var consumers = ((RespType.Array) pending.elements().get(3)).elements();
        assertThat(consumers).hasSize(1);
        var c2 = (RespType.Array) consumers.get(0);
        assertThat(RedisClient.extractString(c2.elements().get(0))).isEqualTo("c2");
        assertThat(RedisClient.extractString(c2.elements().get(1))).isEqualTo("2");
    }

    @Test
    void xgroupDestroyAndDelconsumer() throws IOException {
        add("s", "a", "1");
        client.execute("XGROUP", "CREATE", "s", "g", "0");
        client.execute("XREADGROUP", "GROUP", "g", "c1", "STREAMS", "s", ">");
        // delete the consumer -> its pending entries are removed
        assertThat(RedisClient.extractLong(client.execute("XGROUP", "DELCONSUMER", "s", "g", "c1"))).isEqualTo(1);
        // destroy the group
        assertThat(RedisClient.extractLong(client.execute("XGROUP", "DESTROY", "s", "g"))).isEqualTo(1);
        // destroying again / on a missing stream -> 0
        assertThat(RedisClient.extractLong(client.execute("XGROUP", "DESTROY", "s", "g"))).isEqualTo(0);
        assertThat(RedisClient.extractLong(client.execute("XGROUP", "DESTROY", "missing", "g"))).isEqualTo(0);
        assertThat(RedisClient.extractLong(client.execute("XGROUP", "DELCONSUMER", "missing", "g", "c1"))).isEqualTo(0);
    }

    @Test
    void xpendingEmptyAndMissing() throws IOException {
        add("s", "a", "1");
        client.execute("XGROUP", "CREATE", "s", "g", "0");
        var empty = entries(client.execute("XPENDING", "s", "g"));
        assertThat(RedisClient.extractLong(empty.elements().get(0))).isEqualTo(0);
        assertThat(empty.elements().get(1)).isInstanceOf(RespType.BulkString.class);
        assertThat(((RespType.BulkString) empty.elements().get(1)).value()).isNull();
        assertThat(((RespType.Array) empty.elements().get(3)).elements()).isEmpty();
        var missing = entries(client.execute("XPENDING", "missing", "g"));
        assertThat(missing.elements()).isEmpty();
    }

    @Test
    void xackOnMissingStreamIsZero() throws IOException {
        assertThat(RedisClient.extractLong(client.execute("XACK", "missing", "g", "1-1"))).isEqualTo(0);
    }

    @Test
    void xtrimMaxLenExactAndApproximate() throws IOException {
        for (int i = 0; i < 5; i++) add("s", "n", String.valueOf(i));
        assertThat(RedisClient.extractLong(client.execute("XTRIM", "s", "MAXLEN", "2"))).isEqualTo(3);
        assertThat(RedisClient.extractLong(client.execute("XLEN", "s"))).isEqualTo(2);
        // nothing to trim -> 0; the approximate "~" arm
        assertThat(RedisClient.extractLong(client.execute("XTRIM", "s", "MAXLEN", "~", "5"))).isEqualTo(0);
        // unknown strategy -> 0
        assertThat(RedisClient.extractLong(client.execute("XTRIM", "s", "MINID", "1-1"))).isEqualTo(0);
        // missing stream -> 0
        assertThat(RedisClient.extractLong(client.execute("XTRIM", "missing", "MAXLEN", "1"))).isEqualTo(0);
    }
}
