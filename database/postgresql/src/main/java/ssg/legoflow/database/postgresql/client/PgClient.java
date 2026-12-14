package ssg.legoflow.database.postgresql.client;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ssg.legoflow.database.postgresql.protocol.*;
import ssg.legoflow.database.postgresql.transport.PipelinePgTransport;
import ssg.legoflow.database.postgresql.transport.PgTransport;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * PostgreSQL client supporting simple query, extended query, COPY, and LISTEN/NOTIFY.
 *
 * @since 0.1.0
 */
public final class PgClient implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(PgClient.class);
    private static final AtomicInteger STATEMENT_COUNTER = new AtomicInteger();

    private final PgConnection connection;
    private final PgTransport transport;
    private final InputStream in;
    private final OutputStream out;
    private final List<Consumer<BackendMessage.NotificationResponse>> notificationListeners =
            new CopyOnWriteArrayList<>();

    /**
     * Attaches a client to an established connection and transport (the
     * service branch constructs both in its {@code doConnect}).
     *
     * @param connection the established connection (handshake already run)
     * @param transport  the transport the connection is attached to
     */
    public PgClient(PgConnection connection, PgTransport transport) {
        this.connection = connection;
        this.transport = transport;
        this.in = connection.inputStream();
        this.out = connection.outputStream();
    }

    /**
     * Connects to a PostgreSQL server.
     *
     * @param host     the server host
     * @param port     the server port
     * @param database the database name
     * @param username the username
     * @param password the password (null for trust auth)
     * @return the connected client
     * @throws IOException if the connection fails
     */
    public static PgClient connect(String host, int port, String database,
                                   String username, String password) throws IOException {
        SocketChannel channel = SocketChannel.open();
        channel.connect(new InetSocketAddress(host, port));
        channel.configureBlocking(true);
        var transport = new SocketChannelPgTransportWrapper(channel);
        var conn = new PgConnection(transport);
        conn.startup(username, database, password);
        return new PgClient(conn, transport);
    }

    /**
     * Returns the underlying connection.
     *
     * @return the connection
     */
    public PgConnection connection() {
        return connection;
    }

    /**
     * Returns the transport.
     *
     * @return the PostgreSQL transport, or null if using legacy socket connection
     */
    public PgTransport transport() {
        return transport;
    }

    // ======== Simple Query Protocol ========

    /**
     * Executes a simple query.
     *
     * @param sql the SQL query
     * @return the query result
     * @throws IOException if an I/O error occurs
     */
    public PgResult query(String sql) throws IOException {
        PgCodec.write(out, PgCodec.encodeFrontend(new FrontendMessage.Query(sql)));

        List<BackendMessage.ColumnDescription> columns = new ArrayList<>();
        List<byte[][]> rows = new ArrayList<>();
        String tag = null;

        while (true) {
            BackendMessage msg = PgCodec.decodeBackend(in);
            switch (msg) {
                case BackendMessage.RowDescription rd -> columns = rd.columns();
                case BackendMessage.DataRow dr -> rows.add(dr.values());
                case BackendMessage.CommandComplete cc -> tag = cc.tag();
                case BackendMessage.EmptyQueryResponse eq -> tag = "";
                case BackendMessage.ErrorResponse er ->
                        throw new IOException("Query error: " + er.message() + " [" + er.sqlState() + "]");
                case BackendMessage.NoticeResponse nr ->
                        LOG.info("Notice: {}", nr.message());
                case BackendMessage.NotificationResponse notif -> dispatchNotification(notif);
                case BackendMessage.ReadyForQuery rq -> {
                    return new PgResult(columns, rows, tag);
                }
                default -> LOG.debug("Unexpected message: {}", msg.getClass().getSimpleName());
            }
        }
    }

    /**
     * Executes a SQL command that returns no result set (INSERT, UPDATE, DELETE, DDL).
     *
     * @param sql the SQL command
     * @return the number of affected rows
     * @throws IOException if an I/O error occurs
     */
    public int execute(String sql) throws IOException {
        PgResult result = query(sql);
        return result.affectedRows();
    }

    // ======== Extended Query Protocol ========

    /**
     * Creates a prepared statement using the extended query protocol.
     *
     * @param sql            the SQL query with $1, $2, ... parameter placeholders
     * @param parameterTypes the parameter type OIDs (use 0 for unspecified)
     * @return the prepared statement handle
     * @throws IOException if an I/O error occurs
     */
    public PgStatement prepare(String sql, int... parameterTypes) throws IOException {
        String name = "stmt_" + STATEMENT_COUNTER.incrementAndGet();

        PgCodec.write(out, PgCodec.encodeFrontend(
                new FrontendMessage.Parse(name, sql, parameterTypes)));
        PgCodec.write(out, PgCodec.encodeFrontend(
                new FrontendMessage.Describe((byte) 'S', name)));
        PgCodec.write(out, PgCodec.encodeFrontend(new FrontendMessage.Sync()));

        List<BackendMessage.ColumnDescription> columns = null;
        while (true) {
            BackendMessage msg = PgCodec.decodeBackend(in);
            switch (msg) {
                case BackendMessage.ParseComplete pc -> {}
                case BackendMessage.ParameterDescription pd -> {}
                case BackendMessage.RowDescription rd -> columns = rd.columns();
                case BackendMessage.NoData nd -> columns = List.of();
                case BackendMessage.ErrorResponse er ->
                        throw new IOException("Prepare error: " + er.message());
                case BackendMessage.ReadyForQuery rq -> {
                    return new PgStatement(name, in, out, columns);
                }
                default -> {}
            }
        }
    }

    // ======== COPY ========

    /**
     * Executes a COPY FROM STDIN command and sends the given data.
     *
     * @param copyCommand the COPY ... FROM STDIN command
     * @param rows        the data rows to send
     * @return the result
     * @throws IOException if an I/O error occurs
     */
    public PgResult copyIn(String copyCommand, List<String> rows) throws IOException {
        PgCodec.write(out, PgCodec.encodeFrontend(new FrontendMessage.Query(copyCommand)));

        BackendMessage msg = PgCodec.decodeBackend(in);
        if (!(msg instanceof BackendMessage.CopyInResponse)) {
            throw new IOException("Expected CopyInResponse, got: " + msg.getClass().getSimpleName());
        }

        PgCopyStream copyStream = new PgCopyStream(in, out);
        copyStream.writeCopyData(rows);

        // Read result
        List<BackendMessage.ColumnDescription> columns = new ArrayList<>();
        List<byte[][]> dataRows = new ArrayList<>();
        String tag = null;

        while (true) {
            msg = PgCodec.decodeBackend(in);
            switch (msg) {
                case BackendMessage.CommandComplete cc -> tag = cc.tag();
                case BackendMessage.ErrorResponse er ->
                        throw new IOException("COPY error: " + er.message());
                case BackendMessage.ReadyForQuery rq -> {
                    return new PgResult(columns, dataRows, tag);
                }
                default -> {}
            }
        }
    }

    /**
     * Executes a COPY TO STDOUT command and reads the data.
     *
     * @param copyCommand the COPY ... TO STDOUT command
     * @return the COPY data rows
     * @throws IOException if an I/O error occurs
     */
    public List<String> copyOut(String copyCommand) throws IOException {
        PgCodec.write(out, PgCodec.encodeFrontend(new FrontendMessage.Query(copyCommand)));

        BackendMessage msg = PgCodec.decodeBackend(in);
        if (!(msg instanceof BackendMessage.CopyOutResponse)) {
            throw new IOException("Expected CopyOutResponse, got: " + msg.getClass().getSimpleName());
        }

        PgCopyStream copyStream = new PgCopyStream(in, out);
        List<String> rows = copyStream.readCopyData();

        // Read CommandComplete and ReadyForQuery
        while (true) {
            msg = PgCodec.decodeBackend(in);
            if (msg instanceof BackendMessage.ReadyForQuery) break;
        }

        return rows;
    }

    // ======== LISTEN/NOTIFY ========

    /**
     * Subscribes to notifications on a channel.
     *
     * @param channel  the channel name
     * @param listener the notification listener
     * @throws IOException if an I/O error occurs
     */
    public void listen(String channel, Consumer<BackendMessage.NotificationResponse> listener) throws IOException {
        notificationListeners.add(listener);
        query("LISTEN " + channel);
    }

    /**
     * Sends a notification on a channel.
     *
     * @param channel the channel name
     * @param payload the notification payload
     * @throws IOException if an I/O error occurs
     */
    public void notify(String channel, String payload) throws IOException {
        query("NOTIFY " + channel + ", '" + payload + "'");
    }

    /**
     * Adds a notification listener.
     *
     * @param listener the listener
     */
    public void addNotificationListener(Consumer<BackendMessage.NotificationResponse> listener) {
        notificationListeners.add(listener);
    }

    private void dispatchNotification(BackendMessage.NotificationResponse notif) {
        for (var listener : notificationListeners) {
            listener.accept(notif);
        }
    }

    // ======== Connection ========

    /**
     * Returns whether the client is connected.
     *
     * @return true if connected
     */
    public boolean isConnected() {
        return connection.isConnected();
    }

    @Override
    public void close() throws IOException {
        connection.close();
    }

    /**
     * A simple PgTransport wrapper around a SocketChannel for TCP connections.
     *
     * <p>Reads park in the kernel and are bounded by the socket's SO_TIMEOUT
     * (60 s, mysql D-25 parity): a silent peer surfaces as a timeout — the
     * transport stays OPEN and the stream adapter retries up to its own cap
     * — while a clean peer close surfaces immediately as EOF (enforce_dpdf
     * Phase 10: this wrapper previously busy-polled until the SPI deadline
     * and reported that timeout as 0, which the adapter mapped to a fake
     * disconnect).
     */
    private static class SocketChannelPgTransportWrapper implements PgTransport {
        private static final long SO_TIMEOUT_MS = 60_000;

        private final SocketChannel channel;
        private volatile boolean open = true;

        SocketChannelPgTransportWrapper(SocketChannel channel) throws IOException {
            this.channel = channel;
            channel.configureBlocking(true);
            channel.socket().setSoTimeout((int) SO_TIMEOUT_MS);
        }

        @Override
        public void send(ByteBuffer data) {
            try {
                channel.write(data);
            } catch (IOException e) {
                open = false;
            }
        }

        @Override
        public int receiveWithTimeout(ByteBuffer buffer, long timeout, java.util.concurrent.TimeUnit unit) {
            try {
                // Parks in the kernel until data, EOF, or SO_TIMEOUT_MS.
                // The SPI timeout parameters are superseded by the socket
                // timeout so that an idle connection neither spins nor dies.
                int n = channel.read(buffer);
                if (n < 0) {
                    open = false; // clean peer close: true EOF
                    return -1;
                }
                return n; // blocking channel: n > 0 here
            } catch (java.net.SocketTimeoutException e) {
                // Timeout is NOT EOF: the transport stays open; the stream
                // adapter retries up to its own cap.
                return -1;
            } catch (IOException e) {
                open = false;
                return -1;
            }
        }

        @Override
        public void close() {
            open = false;
            try {
                channel.close();
            } catch (IOException ignored) {}
        }

        @Override
        public boolean isOpen() {
            return open && channel.isOpen();
        }
    }
}
