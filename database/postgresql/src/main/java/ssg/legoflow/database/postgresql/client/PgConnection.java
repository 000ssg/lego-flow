package ssg.legoflow.database.postgresql.client;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ssg.legoflow.database.postgresql.auth.Md5Auth;
import ssg.legoflow.database.postgresql.auth.ScramSha256;
import ssg.legoflow.database.postgresql.protocol.*;
import ssg.legoflow.database.postgresql.transport.PgTransport;
import ssg.legoflow.database.postgresql.transport.PgTransportStreamAdapter;
import java.io.*;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Manages the connection lifecycle and authentication negotiation with a PostgreSQL server.
 *
 * @since 0.1.0
 */
public final class PgConnection implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(PgConnection.class);

    private final PgTransport transport;
    private final InputStream in;
    private final OutputStream out;
    private final Map<String, String> serverParameters = new LinkedHashMap<>();
    private int processId;
    private int secretKey;
    private TransactionStatus transactionStatus;

    /**
     * Creates a new connection using a transport (default 60 s read-wait cap).
     *
     * @param transport the transport to use
     * @throws IOException if an I/O error occurs
     */
    public PgConnection(PgTransport transport) throws IOException {
        this(transport, PgTransportStreamAdapter.DEFAULT_MAX_READ_WAIT_MS);
    }

    /**
     * Creates a new connection using a transport with a custom read-wait cap
     * (the service branch passes its configurable per-read budget).
     *
     * @param transport     the transport to use
     * @param maxReadWaitMs cap on a single stream read's wait for the next byte
     * @throws IOException if an I/O error occurs
     */
    public PgConnection(PgTransport transport, long maxReadWaitMs) throws IOException {
        this.transport = transport;
        var adapter = new PgTransportStreamAdapter(transport, maxReadWaitMs);
        this.in = new BufferedInputStream(adapter.getInputStream());
        this.out = new BufferedOutputStream(adapter.getOutputStream());
    }

    /**
     * Creates a new connection using a socket (legacy).
     *
     * @param socket the connected socket
     * @throws IOException if an I/O error occurs
     */
    PgConnection(Socket socket) throws IOException {
        this(new SocketChannelPgTransportWrapper(socket));
    }

    /**
     * Returns the input stream from the server.
     *
     * @return the input stream
     */
    InputStream inputStream() {
        return in;
    }

    /**
     * Returns the output stream to the server.
     *
     * @return the output stream
     */
    OutputStream outputStream() {
        return out;
    }

    /**
     * Performs the startup handshake with the server.
     *
     * @param username the username
     * @param database the database name
     * @param password the password (may be null for trust auth)
     * @throws IOException if the connection or authentication fails
     */
    public void startup(String username, String database, String password) throws IOException {
        // Send StartupMessage
        Map<String, String> params = new LinkedHashMap<>();
        params.put("user", username);
        params.put("database", database);
        params.put("client_encoding", "UTF8");

        PgCodec.write(out, PgCodec.encodeFrontend(
                new FrontendMessage.StartupMessage(
                        FrontendMessage.StartupMessage.PROTOCOL_VERSION_30, params)));

        // Process server responses
        while (true) {
            BackendMessage msg = PgCodec.decodeBackend(in);
            switch (msg) {
                case BackendMessage.AuthenticationOk ok -> LOG.debug("Authentication OK");

                case BackendMessage.AuthenticationCleartextPassword cp -> {
                    if (password == null) throw new IOException("Password required");
                    PgCodec.write(out, PgCodec.encodeFrontend(
                            new FrontendMessage.PasswordMessage(password)));
                }

                case BackendMessage.AuthenticationMD5Password md5 -> {
                    if (password == null) throw new IOException("Password required");
                    String md5Hash = Md5Auth.computeMd5(password, username, md5.salt());
                    PgCodec.write(out, PgCodec.encodeFrontend(
                            new FrontendMessage.PasswordMessage(md5Hash)));
                }

                case BackendMessage.AuthenticationSASL sasl -> {
                    if (password == null) throw new IOException("Password required");
                    handleSASL(sasl, username, password);
                }

                case BackendMessage.ParameterStatus ps ->
                        serverParameters.put(ps.name(), ps.value());

                case BackendMessage.BackendKeyData bkd -> {
                    processId = bkd.processId();
                    secretKey = bkd.secretKey();
                }

                case BackendMessage.ReadyForQuery rq -> {
                    transactionStatus = rq.status();
                    return;
                }

                case BackendMessage.ErrorResponse er ->
                        throw new IOException("Server error: " + er.message()
                                + " [" + er.sqlState() + "]");

                case BackendMessage.NoticeResponse nr ->
                        LOG.info("Server notice: {}", nr.message());

                default -> LOG.debug("Unexpected message during startup: {}", msg.getClass().getSimpleName());
            }
        }
    }

    private void handleSASL(BackendMessage.AuthenticationSASL sasl, String username, String password) throws IOException {
        if (!sasl.mechanisms().contains(ScramSha256.MECHANISM)) {
            throw new IOException("Server requires unsupported SASL mechanism: " + sasl.mechanisms());
        }

        var session = new ScramSha256.ClientSession(username, password);
        String clientFirstMessage = session.createClientFirstMessage();

        PgCodec.write(out, PgCodec.encodeFrontend(
                new FrontendMessage.SASLInitialResponse(
                        ScramSha256.MECHANISM,
                        clientFirstMessage.getBytes(StandardCharsets.UTF_8))));

        BackendMessage continueMsg = PgCodec.decodeBackend(in);
        if (!(continueMsg instanceof BackendMessage.AuthenticationSASLContinue saslContinue)) {
            throw new IOException("Expected SASL continue, got: " + continueMsg.getClass().getSimpleName());
        }

        String serverFirstMessage = new String(saslContinue.data(), StandardCharsets.UTF_8);
        String clientFinalMessage = session.processServerFirst(serverFirstMessage);

        PgCodec.write(out, PgCodec.encodeFrontend(
                new FrontendMessage.SASLResponse(clientFinalMessage.getBytes(StandardCharsets.UTF_8))));

        BackendMessage finalMsg = PgCodec.decodeBackend(in);
        if (finalMsg instanceof BackendMessage.AuthenticationSASLFinal saslFinal) {
            String serverFinalMessage = new String(saslFinal.data(), StandardCharsets.UTF_8);
            if (!session.verifyServerFinal(serverFinalMessage)) {
                throw new IOException("Server signature verification failed");
            }
        } else if (finalMsg instanceof BackendMessage.ErrorResponse er) {
            throw new IOException("SASL authentication failed: " + er.message());
        } else {
            throw new IOException("Expected SASL final, got: " + finalMsg.getClass().getSimpleName());
        }
    }

    /**
     * Returns the server parameters received during startup.
     *
     * @return the server parameters
     */
    public Map<String, String> serverParameters() {
        return Collections.unmodifiableMap(serverParameters);
    }

    /**
     * Returns the backend process ID.
     *
     * @return the process ID
     */
    public int processId() {
        return processId;
    }

    /**
     * Returns the secret key for cancel requests.
     *
     * @return the secret key
     */
    public int secretKey() {
        return secretKey;
    }

    /**
     * Returns the current transaction status.
     *
     * @return the transaction status
     */
    public TransactionStatus transactionStatus() {
        return transactionStatus;
    }

    /**
     * Returns whether the connection is open.
     *
     * @return true if connected
     */
    public boolean isConnected() {
        return transport != null && transport.isOpen();
    }

    @Override
    public void close() throws IOException {
        try {
            PgCodec.write(out, PgCodec.encodeFrontend(new FrontendMessage.Terminate()));
        } catch (IOException e) {
            // ignore
        }
        if (transport != null) {
            transport.close();
        }
    }

    /**
     * A simple PgTransport wrapper around a Socket for TCP connections.
     *
     * <p>Reads park in the kernel and are bounded by the socket's SO_TIMEOUT
     * (60 s, mysql D-25 parity): a silent peer surfaces as a timeout — the
     * transport stays OPEN and the stream adapter retries up to its own cap
     * — while a clean peer close surfaces immediately as EOF (enforce_dpdf
     * Phase 10: a closed peer previously left {@code open} true, which the
     * fixed adapter would have surfaced as a timeout instead of EOF).
     */
    private static class SocketChannelPgTransportWrapper implements PgTransport {
        private static final long SO_TIMEOUT_MS = 60_000;

        private final Socket socket;
        private volatile boolean open = true;

        SocketChannelPgTransportWrapper(Socket socket) {
            this.socket = socket;
            try {
                socket.setSoTimeout((int) SO_TIMEOUT_MS);
            } catch (IOException ignored) {
                // best effort — the read path below handles errors per call
            }
        }

        @Override
        public void send(ByteBuffer data) {
            try {
                var out = socket.getOutputStream();
                byte[] bytes = new byte[data.remaining()];
                data.get(bytes);
                out.write(bytes);
                out.flush();
            } catch (IOException e) {
                open = false;
            }
        }

        @Override
        public int receiveWithTimeout(ByteBuffer buffer, long timeout, java.util.concurrent.TimeUnit unit) {
            try {
                // Parks in the kernel until data, EOF, or SO_TIMEOUT_MS.
                var in = socket.getInputStream();
                int n = in.read(buffer.array(), buffer.position(), buffer.remaining());
                if (n > 0) {
                    buffer.position(buffer.position() + n);
                    return n;
                }
                // n < 0: clean peer close — true EOF, transport no longer open.
                open = false;
                return -1;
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
                socket.close();
            } catch (IOException ignored) {}
        }

        @Override
        public boolean isOpen() {
            return open && !socket.isClosed();
        }
    }
}
