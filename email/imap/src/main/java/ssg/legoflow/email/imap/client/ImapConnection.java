package ssg.legoflow.email.imap.client;

import ssg.legoflow.email.imap.protocol.*;
import ssg.legoflow.email.imap.transport.ImapTransport;
import ssg.legoflow.email.imap.transport.ImapTransportStreamAdapter;
import ssg.legoflow.email.imap.transport.SocketImapTransport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
/**
 * Manages the TCP connection lifecycle for an IMAP client.
 *
 * <p>Handles connecting, sending commands, reading responses,
 * and capability negotiation. Provides low-level protocol I/O
 * used by {@link ImapClient}.
 *
 * <p>Transport-agnostic (enforce_dpdf Phase 13): all I/O goes through
 * an {@link ImapTransport} via the bounded stream view. The
 * direct-socket branch's {@link #connect()} wraps a new
 * {@link SocketImapTransport}; the DP/DF service branch passes its
 * {@code PipelineImapTransport} to {@link #ImapConnection(ImapTransport,
 * ImapClientConfig)}. A silent peer is not EOF — the stream view retries
 * until its read-wait cap (the socket client's readTimeout), then fails
 * with a timeout; the cap is re-armable at runtime
 * ({@link #setReadWaitMs(long)}) for the IDLE accommodation (RFC 2177).
 *
 * @since 0.1.0
 */
public final class ImapConnection implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(ImapConnection.class);

    private final ImapClientConfig config;
    private final ImapTag tagGenerator = new ImapTag();
    private ImapTransport transport;
    private ImapTransportStreamAdapter adapter; // bounded stream view (IDLE toggle)
    private BufferedReader reader;
    private PrintWriter writer;
    private volatile boolean connected = false;
    private List<String> capabilities = new CopyOnWriteArrayList<>();
    private String greeting;

    /**
     * Creates a connection for the given configuration (the socket branch:
     * call {@link #connect()} to open the socket).
     *
     * @param config the client configuration
     */
    public ImapConnection(ImapClientConfig config) {
        this.config = Objects.requireNonNull(config);
    }

    /**
     * Creates a connection over a shared {@link ImapTransport} (the DP/DF
     * service branch, enforce_dpdf Phase 13): the transport is already
     * connected, and the server greeting is read immediately (the read
     * parks on the transport's bounded stream view; the channel manager's
     * selector feeds it).
     *
     * @param transport the connected client transport
     * @param config    the client configuration (readTimeout drives the
     *                  stream view's read-wait cap)
     * @throws IOException if the greeting cannot be read
     */
    public ImapConnection(ImapTransport transport, ImapClientConfig config) throws IOException {
        this.config = Objects.requireNonNull(config);
        this.transport = Objects.requireNonNull(transport, "transport");
        if (!transport.isOpen()) {
            throw new IllegalStateException("Transport is not open");
        }
        attachStreams();
        readGreeting();
        connected = true;
    }

    /**
     * Connects to the IMAP server (the socket branch): opens a
     * {@link SocketImapTransport} (connect budget = config.connectTimeout,
     * silence bound = config.readTimeout) and reads the greeting.
     *
     * @throws IOException if the connection fails
     */
    public void connect() throws IOException {
        this.transport = new SocketImapTransport(config.host(), config.port(),
                config.connectTimeout().toMillis(), config.readTimeout().toMillis());
        attachStreams();
        readGreeting();
        connected = true;
        LOG.debug("Connected to {}:{}", config.host(), config.port());
    }

    private void attachStreams() {
        // Both branches read through the bounded stream view: a silent
        // peer fails at the cap instead of looking closed, and the IDLE
        // accommodation re-arms the same cap.
        adapter = new ImapTransportStreamAdapter(transport, config.readTimeout().toMillis());
        reader = new BufferedReader(new InputStreamReader(adapter.getInputStream(), StandardCharsets.UTF_8));
        writer = new PrintWriter(new OutputStreamWriter(adapter.getOutputStream(), StandardCharsets.UTF_8), true);
    }

    private void readGreeting() throws IOException {
        greeting = reader.readLine();
        if (greeting != null) {
            ImapResponse resp = ImapResponse.parse(greeting);
            // Extract capabilities from greeting if present
            if (resp.responseCode() != null && resp.responseCode().startsWith("CAPABILITY")) {
                String capStr = resp.responseCode().substring("CAPABILITY".length()).trim();
                capabilities.addAll(List.of(capStr.split("\\s+")));
            }
        }
    }

    /**
     * Sends a command and collects all responses until the tagged response.
     *
     * @param command the command
     * @param args    the command arguments
     * @return the list of responses (untagged + final tagged)
     * @throws IOException if an I/O error occurs
     */
    public List<ImapResponse> executeCommand(ImapCommand command, String... args) throws IOException {
        String tag = tagGenerator.next();
        String line = ImapCodec.encodeCommand(tag, command, args);
        return sendAndCollect(tag, line);
    }

    /**
     * Sends a raw command string and collects responses.
     *
     * @param commandLine the full command line (tag + command + args)
     * @return the list of responses
     * @throws IOException if an I/O error occurs
     */
    public List<ImapResponse> executeRaw(String commandLine) throws IOException {
        String tag = commandLine.split("\\s+")[0];
        writer.print(commandLine);
        if (!commandLine.endsWith("\r\n")) {
            writer.print("\r\n");
        }
        writer.flush();
        return collectResponses(tag);
    }

    /**
     * Sends a command and returns only the tagged (final) response.
     *
     * @param command the command
     * @param args    the command arguments
     * @return the tagged response
     * @throws IOException if an I/O error occurs
     */
    public ImapResponse executeForStatus(ImapCommand command, String... args) throws IOException {
        List<ImapResponse> responses = executeCommand(command, args);
        return responses.stream()
                .filter(ImapResponse::isTagged)
                .findFirst()
                .orElseThrow(() -> new IOException("No tagged response received"));
    }

    /**
     * Generates the next tag.
     *
     * @return the next tag
     */
    public String nextTag() {
        return tagGenerator.next();
    }

    /**
     * Sends a raw line to the server.
     *
     * @param line the line to send (CRLF appended automatically)
     */
    public void sendLine(String line) {
        writer.print(line + "\r\n");
        writer.flush();
    }

    /**
     * Reads a single response line from the server.
     *
     * @return the parsed response, or null on EOF
     * @throws IOException if an I/O error occurs
     */
    public ImapResponse readResponse() throws IOException {
        String line = reader.readLine();
        if (line == null) return null;
        return ImapResponse.parse(line);
    }

    /**
     * Returns the server greeting.
     *
     * @return the greeting line
     */
    public String greeting() { return greeting; }

    /**
     * Returns the server capabilities.
     *
     * @return the capability list
     */
    public List<String> capabilities() { return Collections.unmodifiableList(capabilities); }

    /**
     * Returns true if the server supports the given capability.
     *
     * @param capability the capability name
     * @return true if the server supports the capability
     */
    public boolean hasCapability(String capability) {
        return capabilities.stream().anyMatch(c -> c.equalsIgnoreCase(capability));
    }

    /**
     * Updates capabilities from a capability response.
     *
     * @param capLine the capability line
     */
    public void updateCapabilities(String capLine) {
        capabilities.clear();
        capabilities.addAll(List.of(capLine.split("\\s+")));
    }

    /** Returns true if connected. */
    public boolean isConnected() { return connected; }

    /** Returns the underlying reader for IDLE and literal operations. */
    BufferedReader reader() { return reader; }

    /**
     * Returns the transport (the IDLE accommodation re-arms its read
     * bound at runtime).
     *
     * @return the transport, or null before connect
     */
    public ImapTransport getTransport() { return transport; }

    /**
     * Re-arms the silence bound for reads (the IDLE accommodation, RFC
     * 2177): the IdleManager raises it while waiting for notifications
     * and restores the read budget on exit. {@code 0} = unbounded.
     *
     * @param waitMs the new read-wait cap in milliseconds (0 = unbounded)
     */
    public void setReadWaitMs(long waitMs) {
        if (adapter != null) {
            adapter.setReadWaitMs(waitMs);
        }
    }

    /**
     * Returns the current read-wait cap in milliseconds (0 = unbounded);
     * the IdleManager saves and restores it around the IDLE wait.
     *
     * @return the current cap (0 before connect or if unbounded)
     */
    public long readWaitMs() {
        return adapter != null ? adapter.readWaitMs() : 0;
    }

    private List<ImapResponse> sendAndCollect(String tag, String commandLine) throws IOException {
        writer.print(commandLine);
        writer.flush();
        return collectResponses(tag);
    }

    private List<ImapResponse> collectResponses(String tag) throws IOException {
        List<ImapResponse> responses = new ArrayList<>();
        while (true) {
            String line = reader.readLine();
            if (line == null) {
                throw new IOException("Connection closed by server");
            }
            ImapResponse response = ImapResponse.parse(line);
            responses.add(response);

            // Update capabilities if we see a CAPABILITY response
            if (response.isUntagged() && response.text() != null
                    && response.text().startsWith("CAPABILITY ")) {
                updateCapabilities(response.text().substring("CAPABILITY ".length()));
            }

            if (response.isTagged() && response.tag().equals(tag)) {
                break;
            }
        }
        return responses;
    }

    @Override
    public void close() throws IOException {
        connected = false;
        if (transport != null) {
            transport.close();
        }
    }
}
