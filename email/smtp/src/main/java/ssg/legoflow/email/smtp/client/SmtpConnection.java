package ssg.legoflow.email.smtp.client;

import ssg.legoflow.email.smtp.auth.*;
import ssg.legoflow.email.smtp.protocol.*;
import ssg.legoflow.email.smtp.transport.SmtpTransport;
import ssg.legoflow.email.smtp.transport.SmtpTransportStreamAdapter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.*;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.*;
/**
 * Manages the lifecycle of a single SMTP connection.
 *
 * <p>Handles greeting, EHLO negotiation, optional STARTTLS upgrade, and
 * optional SASL authentication. After setup, the connection is ready for
 * mail transactions.
 *
 * <p>Two byte paths feed the same protocol logic (enforce_dpdf Phase 12):
 * the direct-socket branch (this class builds the {@link Socket}, with
 * bounded reads via SO_TIMEOUT and real in-path TLS) and the DP/DF service
 * branch (the transport seam — all I/O over a {@link SmtpTransport}'s
 * bounded stream view; TLS is unsupported there because the mid-stream
 * STARTTLS upgrade is socket-branch only, the documented R-4 gap).
 *
 * @since 0.1.0
 */
public final class SmtpConnection implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(SmtpConnection.class);

    private Socket socket;               // socket branch only (service branch: null)
    private SmtpTransport transport;     // service branch only (socket branch: null)
    private BufferedReader reader;
    private BufferedWriter writer;
    private OutputStream dataOut;        // BDAT raw path (unbuffered)
    private Map<SmtpExtension, String> extensions = Map.of();
    private boolean tlsActive = false;
    private boolean authenticated = false;
    private final SmtpClientConfig config;

    /**
     * Creates a connection with the given configuration (direct-socket branch).
     *
     * @param config the client configuration
     */
    public SmtpConnection(SmtpClientConfig config) {
        this.config = Objects.requireNonNull(config, "config");
    }

    /**
     * Creates an established connection over a shared {@link SmtpTransport}
     * (the DP/DF service branch, enforce_dpdf Phase 12). The transport must
     * already be connected; the greeting + EHLO + optional AUTH handshake
     * runs over the transport's bounded stream view. TLS is unsupported on
     * this seam (the mid-stream STARTTLS upgrade is socket-branch only —
     * the documented R-4 gap).
     *
     * @param transport the connected transport (the ring-backed pipeline transport)
     * @param config    the client configuration (TLS mode must be {@code NONE})
     * @throws IOException       if an I/O error occurs during the handshake
     * @throws SmtpException     if the server rejects any step
     * @throws SmtpAuthException if authentication fails
     */
    public SmtpConnection(SmtpTransport transport, SmtpClientConfig config)
            throws IOException, SmtpException, SmtpAuthException {
        this.config = Objects.requireNonNull(config, "config");
        this.transport = Objects.requireNonNull(transport, "transport");
        if (!transport.isOpen()) {
            throw new IllegalStateException("Transport is not open");
        }
        if (config.tlsMode() != SmtpClientConfig.TlsMode.NONE) {
            throw new IllegalStateException(
                    "TLS mode " + config.tlsMode() + " is not supported on the transport seam "
                            + "(mid-stream STARTTLS is socket-branch only)");
        }
        // The adapter's read-wait cap = the configured read timeout: parity
        // with the socket branch's SO_TIMEOUT bound on the same config.
        var adapter = new SmtpTransportStreamAdapter(transport, config.readTimeout().toMillis());
        reader = new BufferedReader(new InputStreamReader(adapter.getInputStream(), StandardCharsets.UTF_8));
        writer = new BufferedWriter(new OutputStreamWriter(adapter.getOutputStream(), StandardCharsets.UTF_8));
        dataOut = adapter.getOutputStream();
        handshake();
    }

    /**
     * Establishes the connection: TCP connect, greeting, EHLO, optional STARTTLS/AUTH.
     *
     * @throws IOException       if an I/O error occurs
     * @throws SmtpException     if the server rejects any step
     * @throws SmtpAuthException if authentication fails
     */
    public void connect() throws IOException, SmtpException, SmtpAuthException {
        // TCP connect
        if (config.tlsMode() == SmtpClientConfig.TlsMode.IMPLICIT) {
            SSLContext ctx = config.sslContext() != null ? config.sslContext() : getDefaultSslContext();
            SSLSocketFactory factory = ctx.getSocketFactory();
            socket = factory.createSocket();
            socket.connect(new InetSocketAddress(config.host(), config.port()),
                    (int) config.connectTimeout().toMillis());
            tlsActive = true;
        } else {
            socket = new Socket();
            socket.connect(new InetSocketAddress(config.host(), config.port()),
                    (int) config.connectTimeout().toMillis());
        }
        socket.setSoTimeout((int) config.readTimeout().toMillis());

        attachSocketStreams();
        handshake();
    }

    /**
     * Runs the protocol handshake over the attached streams: greeting,
     * EHLO, optional STARTTLS (socket branch only), optional AUTH.
     *
     * @throws IOException       if an I/O error occurs
     * @throws SmtpException     if the server rejects any step
     * @throws SmtpAuthException if authentication fails
     */
    private void handshake() throws IOException, SmtpException, SmtpAuthException {
        // Read greeting
        SmtpReply greeting = readReply();
        if (!greeting.isSuccess()) {
            throw new SmtpException("Server rejected connection", greeting);
        }

        // EHLO
        ehlo();

        // STARTTLS
        if (config.tlsMode() == SmtpClientConfig.TlsMode.STARTTLS && !tlsActive) {
            if (extensions.containsKey(SmtpExtension.STARTTLS)) {
                startTls();
                ehlo(); // Re-EHLO after TLS
            } else {
                throw new SmtpException("Server does not support STARTTLS",
                        SmtpReply.of(502, "STARTTLS not supported"));
            }
        }

        // AUTH
        if (config.hasAuth()) {
            authenticate();
        }
    }

    private void attachSocketStreams() throws IOException {
        reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
        writer = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
        dataOut = socket.getOutputStream();
    }

    /**
     * Sends EHLO and parses the extension list.
     *
     * @throws IOException   if an I/O error occurs
     * @throws SmtpException if the server rejects EHLO
     */
    public void ehlo() throws IOException, SmtpException {
        sendCommand(SmtpCommand.EHLO, config.localHostname());
        SmtpReply reply = readReply();
        if (!reply.isSuccess()) {
            // Fall back to HELO
            sendCommand(SmtpCommand.HELO, config.localHostname());
            reply = readReply();
            if (!reply.isSuccess()) {
                throw new SmtpException("Server rejected HELO", reply);
            }
            extensions = Map.of();
        } else {
            extensions = SmtpExtension.parseEhlo(reply.lines());
        }
    }

    /**
     * Upgrades the connection to TLS via STARTTLS.
     *
     * @throws IOException   if an I/O error occurs
     * @throws SmtpException if the server rejects STARTTLS
     */
    public void startTls() throws IOException, SmtpException {
        sendCommand(SmtpCommand.STARTTLS);
        SmtpReply reply = readReply();
        if (reply.code() != 220) {
            throw new SmtpException("STARTTLS failed", reply);
        }

        SSLContext ctx = config.sslContext() != null ? config.sslContext() : getDefaultSslContext();
        SSLSocket sslSocket = (SSLSocket) ctx.getSocketFactory()
                .createSocket(socket, config.host(), config.port(), true);
        sslSocket.setUseClientMode(true);
        sslSocket.startHandshake();

        socket = sslSocket;
        attachSocketStreams();
        tlsActive = true;
    }

    /**
     * Authenticates using the configured credentials.
     *
     * @throws IOException       if an I/O error occurs
     * @throws SmtpException     if the server rejects the auth
     * @throws SmtpAuthException if authentication fails
     */
    public void authenticate() throws IOException, SmtpException, SmtpAuthException {
        SmtpAuthenticator auth = selectAuthenticator();
        String initialResponse = auth.initialResponse();

        String authLine;
        if (initialResponse != null) {
            authLine = auth.mechanism() + " " + initialResponse;
        } else {
            authLine = auth.mechanism();
        }

        sendCommand(SmtpCommand.AUTH, authLine);
        SmtpReply reply = readReply();

        while (reply.isIntermediate() && !auth.isComplete()) {
            String response = auth.respond(reply.text());
            sendLine(response);
            reply = readReply();
        }

        if (reply.code() == 235) {
            authenticated = true;
        } else {
            throw new SmtpAuthException("Authentication failed: " + reply.code() + " " + reply.text());
        }
    }

    /**
     * Sends a raw SMTP command.
     *
     * @param command    the command
     * @param parameters the parameters (may be {@code null})
     * @throws IOException if an I/O error occurs
     */
    public void sendCommand(SmtpCommand command, String parameters) throws IOException {
        String encoded = SmtpCodec.encodeCommand(command, parameters);
        LOG.debug("C: {}", encoded.stripTrailing());
        writer.write(encoded);
        writer.flush();
    }

    /**
     * Sends a raw SMTP command without parameters.
     *
     * @param command the command
     * @throws IOException if an I/O error occurs
     */
    public void sendCommand(SmtpCommand command) throws IOException {
        sendCommand(command, null);
    }

    /**
     * Sends a raw line (for auth responses, data, etc.).
     *
     * @param line the line (without CRLF)
     * @throws IOException if an I/O error occurs
     */
    public void sendLine(String line) throws IOException {
        writer.write(line);
        writer.write("\r\n");
        writer.flush();
    }

    /**
     * Sends raw bytes (for BDAT chunks).
     *
     * @param data the data
     * @throws IOException if an I/O error occurs
     */
    public void sendData(byte[] data) throws IOException {
        dataOut.write(data);
        dataOut.flush();
    }

    /**
     * Reads a reply from the server.
     *
     * @return the reply
     * @throws IOException if an I/O error occurs
     */
    public SmtpReply readReply() throws IOException {
        SmtpReply reply = SmtpCodec.readReply(reader);
        LOG.debug("S: {}", reply);
        return reply;
    }

    /**
     * Returns the negotiated ESMTP extensions.
     *
     * @return unmodifiable map of extensions
     */
    public Map<SmtpExtension, String> extensions() {
        return extensions;
    }

    /**
     * Returns whether a specific extension is supported.
     *
     * @param extension the extension
     * @return true if supported
     */
    public boolean hasExtension(SmtpExtension extension) {
        return extensions.containsKey(extension);
    }

    /**
     * Returns whether TLS is active.
     *
     * @return true if TLS is active
     */
    public boolean isTlsActive() {
        return tlsActive;
    }

    /**
     * Returns whether the client is authenticated.
     *
     * @return true if authenticated
     */
    public boolean isAuthenticated() {
        return authenticated;
    }

    @Override
    public void close() {
        try {
            if (reader != null && isChannelOpen()) {
                sendCommand(SmtpCommand.QUIT);
                readReply();
            }
        } catch (IOException e) {
            LOG.debug("Error during QUIT", e);
        } finally {
            if (socket != null) {
                try {
                    socket.close();
                } catch (IOException e) {
                    LOG.debug("Error closing socket", e);
                }
            }
            if (transport != null) {
                transport.close();
            }
        }
    }

    private boolean isChannelOpen() {
        return socket != null ? !socket.isClosed() : (transport != null && transport.isOpen());
    }

    // ---- Private ----

    private SmtpAuthenticator selectAuthenticator() {
        String mechanism = config.authMechanism();
        if (mechanism == null) {
            // Auto-select based on server capabilities
            String authParams = extensions.get(SmtpExtension.AUTH);
            List<String> mechanisms = SmtpExtension.parseAuthMechanisms(authParams);

            // Prefer CRAM-MD5 > PLAIN > LOGIN
            if (mechanisms.contains("CRAM-MD5")) {
                mechanism = "CRAM-MD5";
            } else if (mechanisms.contains("PLAIN")) {
                mechanism = "PLAIN";
            } else if (mechanisms.contains("LOGIN")) {
                mechanism = "LOGIN";
            } else {
                mechanism = "PLAIN"; // default
            }
        }

        return switch (mechanism.toUpperCase()) {
            case "PLAIN" -> new PlainAuth(config.username(), config.password());
            case "LOGIN" -> new LoginAuth(config.username(), config.password());
            case "CRAM-MD5" -> new CramMd5Auth(config.username(), config.password());
            case "XOAUTH2" -> new XOAuth2Auth(config.username(), config.password());
            default -> new PlainAuth(config.username(), config.password());
        };
    }

    private SSLContext getDefaultSslContext() {
        try {
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, null, null);
            return ctx;
        } catch (Exception e) {
            throw new RuntimeException("Failed to create default SSLContext", e);
        }
    }
}
