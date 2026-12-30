package ssg.legoflow.database.postgresql.server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import ssg.legoflow.database.postgresql.common.SqlState;
import ssg.legoflow.database.postgresql.protocol.BackendMessage;
import ssg.legoflow.database.postgresql.protocol.FrontendMessage;
import ssg.legoflow.database.postgresql.protocol.PgCodec;
import ssg.legoflow.database.postgresql.protocol.PgType;
import ssg.legoflow.database.postgresql.transport.InMemoryPgTransport;
import ssg.legoflow.database.postgresql.transport.PgTransportStreamAdapter;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Map;
import static org.assertj.core.api.Assertions.*;

/**
 * The extended query protocol's Describe, pinned at the RAW WIRE level.
 *
 * <p>The protocol-flow spec (extended query) is the source of truth: the
 * statement variant answers a ParameterDescription, followed by a
 * RowDescription "describing the rows that will be returned when the
 * statement is eventually executed" (or NoData; the RowDescription's format
 * codes are zeroes); the portal variant answers RowDescription/NoData only.
 * Neither variant EXECUTES the statement — Describe must have no side
 * effects. The old server executed at Describe time (a dummy "NULL"
 * parameter on the statement variant, the real bound parameters on the
 * portal variant — a bound DML portal ran twice: at Describe and at
 * Execute) and swallowed describe failures as a lying NoData.
 *
 * <p>Rig: an in-memory transport pair — the server side is handed to
 * {@link PgServer#handleConnection(PgTransport)}; this test drives the
 * client side with raw frontend bytes and asserts the exact backend
 * sequence on the wire (the bytes are the oracle, not a same-codebase
 * round trip).
 */
class DescribeProtocolTest {

    /** Bounded read-wait cap on the test side (a stalled server fails fast). */
    private static final long READ_WAIT_MS = 30_000;

    private PgServer server;
    private InMemoryPgTransport clientSide;
    private Wire wire;

    @BeforeEach
    void setUp() {
        server = new PgServer();
        var pair = InMemoryPgTransport.createPair();
        clientSide = pair[1];
        wire = new Wire(clientSide);
        server.handleConnection(pair[0]);
    }

    @AfterEach
    void tearDown() {
        try {
            wire.send(new FrontendMessage.Terminate());
        } catch (Exception e) {
            // the session may already be gone; the closes below are the backstop
        }
        server.close();
        clientSide.close();
    }

    // ======== Statement variant ========

    /**
     * Describe 'S' on a row-producing statement: ParameterDescription + a
     * RowDescription with the EXACT column names/types the execution will
     * return (spec: the rows "that will be returned when the statement is
     * eventually executed"), format codes zeroed (no Bind has set formats).
     * The subsequent Execute returns the same columns — the description and
     * the execution agree because neither fabricated the other.
     */
    @Test
    void testDescribeStatementVariantReturnsExactRowDescription() throws Exception {
        startup();
        query("CREATE TABLE users (id int4, name varchar)");
        query("INSERT INTO users VALUES (1, 'Alice')");
        query("INSERT INTO users VALUES (2, 'Bob')");

        wire.send(new FrontendMessage.Parse("s1", "SELECT * FROM users WHERE id = $1",
                new int[]{PgType.INT4.oid()}));
        wire.expect(BackendMessage.ParseComplete.class);
        wire.send(new FrontendMessage.Bind("p1", "s1", new short[0],
                new byte[][]{"1".getBytes(java.nio.charset.StandardCharsets.UTF_8)}, new short[0]));
        wire.expect(BackendMessage.BindComplete.class);
        wire.send(new FrontendMessage.Describe((byte) 'S', "s1"));

        // ParameterDescription: the statement's declared parameter OIDs
        var paramDesc = (BackendMessage.ParameterDescription) wire.next();
        assertThat(paramDesc.parameterOids()).containsExactly(PgType.INT4.oid());

        // RowDescription: the exact columns the execution will return
        var rowDesc = (BackendMessage.RowDescription) wire.next();
        assertThat(rowDesc.columns()).hasSize(2);
        assertThat(rowDesc.columns().get(0).name()).isEqualTo("id");
        assertThat(rowDesc.columns().get(0).typeOid()).isEqualTo(PgType.INT4.oid());
        assertThat(rowDesc.columns().get(0).formatCode()).isEqualTo((short) 0);
        assertThat(rowDesc.columns().get(1).name()).isEqualTo("name");
        assertThat(rowDesc.columns().get(1).typeOid()).isEqualTo(PgType.VARCHAR.oid());

        // Execute then returns exactly the described columns and rows
        wire.send(new FrontendMessage.Execute("p1", 0));
        var dataRow = (BackendMessage.DataRow) wire.next();
        assertThat(dataRow.values().length)
                .as("the row carries the described column count")
                .isEqualTo(2);
        wire.expect(BackendMessage.CommandComplete.class);
        wire.send(new FrontendMessage.Sync());
        wire.expect(BackendMessage.ReadyForQuery.class);
    }

    /**
     * Describe 'S' on a row-less command: ParameterDescription + NoData —
     * and the command is NOT executed (the insert happens at Execute,
     * exactly once).
     */
    @Test
    void testDescribeStatementVariantOfRowlessCommandReturnsNoDataWithoutExecuting() throws Exception {
        startup();
        query("CREATE TABLE users (id int4, name varchar)");

        wire.send(new FrontendMessage.Parse("s1", "INSERT INTO users VALUES ($1, $2)",
                new int[]{PgType.INT4.oid(), PgType.VARCHAR.oid()}));
        wire.expect(BackendMessage.ParseComplete.class);
        wire.send(new FrontendMessage.Bind("p1", "s1", new short[0],
                new byte[][]{
                        "1".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        "Alice".getBytes(java.nio.charset.StandardCharsets.UTF_8)},
                new short[0]));
        wire.expect(BackendMessage.BindComplete.class);
        wire.send(new FrontendMessage.Describe((byte) 'S', "s1"));

        var paramDesc = (BackendMessage.ParameterDescription) wire.next();
        assertThat(paramDesc.parameterOids()).containsExactly(PgType.INT4.oid(), PgType.VARCHAR.oid());
        wire.expect(BackendMessage.NoData.class);

        // The Describe must not have run the insert
        assertThat(server.database().rowCount("users")).isZero();

        // Execute runs it, exactly once
        wire.send(new FrontendMessage.Execute("p1", 0));
        wire.expect(BackendMessage.CommandComplete.class);
        wire.send(new FrontendMessage.Sync());
        wire.expect(BackendMessage.ReadyForQuery.class);
        assertThat(server.database().rowCount("users")).isEqualTo(1);
    }

    /**
     * A statement that cannot be described surfaces as an ErrorResponse —
     * the old code answered NoData (a lie: the client would then execute
     * and discover the error one message too late, having been told the
     * statement returns no rows).
     */
    @Test
    void testDescribeSurfacesUndescribableStatementAsErrorNotNoData() throws Exception {
        startup();
        query("CREATE TABLE users (id int4)");

        wire.send(new FrontendMessage.Parse("s1", "SELECT no_such_col FROM users",
                new int[0]));
        wire.expect(BackendMessage.ParseComplete.class);
        wire.send(new FrontendMessage.Describe((byte) 'S', "s1"));

        // The statement variant answers ParameterDescription first (always),
        // then the description result — here an ErrorResponse, not a
        // lying NoData (the old behavior)
        wire.expect(BackendMessage.ParameterDescription.class);
        var error = (BackendMessage.ErrorResponse) wire.next();
        assertThat(error.fields().get((byte) 'C'))
                .isEqualTo(SqlState.UNDEFINED_COLUMN.code());
    }

    // ======== Portal variant ========

    /**
     * Describe 'P': RowDescription/NoData only (no ParameterDescription) —
     * and the portal is NOT executed. The regression this pins: the old
     * portal branch ran the statement with its bound parameters at Describe
     * time, so a bound DML portal executed TWICE (Describe + Execute).
     */
    @Test
    void testDescribePortalVariantDoesNotExecuteThePortal() throws Exception {
        startup();
        query("CREATE TABLE users (id int4, name varchar)");

        wire.send(new FrontendMessage.Parse("s1", "INSERT INTO users VALUES ($1, $2)",
                new int[]{PgType.INT4.oid(), PgType.VARCHAR.oid()}));
        wire.expect(BackendMessage.ParseComplete.class);
        wire.send(new FrontendMessage.Bind("p1", "s1", new short[0],
                new byte[][]{
                        "1".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        "Alice".getBytes(java.nio.charset.StandardCharsets.UTF_8)},
                new short[0]));
        wire.expect(BackendMessage.BindComplete.class);
        wire.send(new FrontendMessage.Describe((byte) 'P', "p1"));

        // Portal variant: NoData for a row-less statement, and NO
        // ParameterDescription (the spec reserves it for the statement variant)
        wire.expect(BackendMessage.NoData.class);

        // The Describe must not have run the bound insert
        assertThat(server.database().rowCount("users")).isZero();

        // Execute runs it, exactly once
        wire.send(new FrontendMessage.Execute("p1", 0));
        wire.expect(BackendMessage.CommandComplete.class);
        wire.send(new FrontendMessage.Sync());
        wire.expect(BackendMessage.ReadyForQuery.class);
        assertThat(server.database().rowCount("users")).isEqualTo(1);
    }

    // ======== Helpers ========

    /** Trust-auth startup, consuming the banner up to ReadyForQuery. */
    private void startup() throws Exception {
        wire.send(new FrontendMessage.StartupMessage(
                FrontendMessage.StartupMessage.PROTOCOL_VERSION_30,
                Map.of("user", "testuser", "database", "testdb")));
        wire.expect(BackendMessage.AuthenticationOk.class);
        boolean ready = false;
        while (!ready) {
            ready = wire.next() instanceof BackendMessage.ReadyForQuery;
        }
    }

    /** A simple query through to its ReadyForQuery. */
    private void query(String sql) throws Exception {
        wire.send(new FrontendMessage.Query(sql));
        // a row-less command answers CommandComplete; tolerate RowDescription(s)
        boolean done = false;
        while (!done) {
            var msg = wire.next();
            if (msg instanceof BackendMessage.CommandComplete
                    || msg instanceof BackendMessage.ErrorResponse) {
                done = true;
            }
        }
        wire.expect(BackendMessage.ReadyForQuery.class);
    }

    /**
     * Raw-wire client view over one side of an in-memory transport pair:
     * sends encoded frontend messages, reads decoded backend messages.
     */
    private static final class Wire {
        private final InMemoryPgTransport transport;
        private final InputStream in;
        private final OutputStream out;

        Wire(InMemoryPgTransport transport) {
            this.transport = transport;
            var adapter = new PgTransportStreamAdapter(transport, READ_WAIT_MS);
            this.in = new BufferedInputStream(adapter.getInputStream());
            this.out = new BufferedOutputStream(adapter.getOutputStream());
        }

        void send(FrontendMessage msg) throws Exception {
            out.write(PgCodec.encodeFrontend(msg));
            out.flush();
        }

        BackendMessage next() throws Exception {
            return PgCodec.decodeBackend(in);
        }

        void expect(Class<? extends BackendMessage> type) throws Exception {
            var msg = next();
            assertThat(msg)
                    .as("next backend message (expected %s)", type.getSimpleName())
                    .isInstanceOf(type);
        }
    }
}
