package ssg.legoflow.email.imap.server;

import ssg.legoflow.email.imap.transport.ImapTransport;
import ssg.legoflow.email.imap.transport.ImapTransportStreamAdapter;
import ssg.legoflow.email.imap.transport.SocketImapTransport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
/**
 * IMAP4rev2 server accepting TCP connections and dispatching to per-client sessions.
 *
 * <p>Uses virtual threads for scalable concurrency: the accept loop and each
 * client session run on dedicated virtual threads (no shared executor). Each
 * client connection is handled by an {@link ImapSession} reached through the
 * transport-agnostic serve seam {@link #handleConnection(ImapTransport, long,
 * Runnable)} — the direct-socket branch wraps each accepted socket in a
 * {@link SocketImapTransport}; the DP/DF service branch passes its channel
 * transport (enforce_dpdf Phase 13).
 *
 * @since 0.1.0
 */
public final class ImapServer implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(ImapServer.class);

    /**
     * Session silence bound for server-branch sessions (parity with the
     * service branch's per-read session budget, the D-13c silent-client
     * bound): a client silent beyond this ends the session — EXCEPT while
     * idling, where the IDLE force-termination cap applies (RFC 2177 §3).
     */
    public static final long SESSION_SO_TIMEOUT_MS = 600_000;

    private final String host;
    private final int port;
    private final MailStore store;
    private final IdleNotifier idleNotifier;
    private final NamespaceConfig namespaceConfig;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Map<ImapTransportStreamAdapter, ImapSession> sessions = new ConcurrentHashMap<>();
    private final AtomicLong sessionCounter = new AtomicLong();

    private volatile ServerSocket serverSocket;
    private volatile int boundPort;

    /**
     * Creates an IMAP server.
     *
     * @param host  the bind address
     * @param port  the port (0 for ephemeral)
     * @param store the mail store
     */
    public ImapServer(String host, int port, MailStore store) {
        this.host = Objects.requireNonNull(host);
        this.port = port;
        this.store = Objects.requireNonNull(store);
        this.idleNotifier = new IdleNotifier();
        this.namespaceConfig = NamespaceConfig.defaultConfig(store.delimiter());
    }

    /**
     * Creates an IMAP server with custom namespace configuration.
     *
     * @param host            the bind address
     * @param port            the port
     * @param store           the mail store
     * @param namespaceConfig the namespace configuration
     */
    public ImapServer(String host, int port, MailStore store, NamespaceConfig namespaceConfig) {
        this.host = Objects.requireNonNull(host);
        this.port = port;
        this.store = Objects.requireNonNull(store);
        this.idleNotifier = new IdleNotifier();
        this.namespaceConfig = Objects.requireNonNull(namespaceConfig);
    }

    /**
     * Starts the server and begins accepting connections.
     *
     * @throws IOException if binding fails
     */
    public void start() throws IOException {
        if (!running.compareAndSet(false, true)) {
            throw new IllegalStateException("Server already running");
        }

        serverSocket = new ServerSocket();
        serverSocket.setReuseAddress(true);
        serverSocket.bind(new InetSocketAddress(host, port));
        boundPort = serverSocket.getLocalPort();

        LOG.info("IMAP server listening on {}:{}", host, boundPort);

        Thread.ofVirtual().name("imap-accept").start(this::acceptLoop);
    }

    private void acceptLoop() {
        while (running.get()) {
            try {
                Socket clientSocket = serverSocket.accept();
                LOG.debug("Accepted connection from {}", clientSocket.getRemoteSocketAddress());
                handleConnection(new SocketImapTransport(clientSocket, SESSION_SO_TIMEOUT_MS),
                        SESSION_SO_TIMEOUT_MS);
            } catch (IOException e) {
                if (running.get()) {
                    LOG.error("Error accepting connection", e);
                }
            }
        }
    }

    /**
     * Serves a client connection over a shared transport (the serve seam,
     * enforce_dpdf Phase 13 — both transport branches funnel here): builds
     * the bounded stream view and the session, registers it, and spawns the
     * session's virtual thread.
     *
     * @param transport          the client transport (already connected)
     * @param sessionReadWaitMs  the session silence bound (the silent-client
     *                           end-of-session bound outside IDLE)
     */
    public void handleConnection(ImapTransport transport, long sessionReadWaitMs) {
        handleConnection(transport, sessionReadWaitMs, null);
    }

    /**
     * Serves a client connection with a session-end callback (the service
     * branch's channel handler uses it to tear down per-client state; the
     * session fires it exactly once, idempotently, on the session thread).
     *
     * @param transport          the client transport (already connected)
     * @param sessionReadWaitMs  the session silence bound
     * @param onSessionEnd       callback fired when the session exits (may be null)
     */
    public void handleConnection(ImapTransport transport, long sessionReadWaitMs,
                                 Runnable onSessionEnd) {
        var adapter = new ImapTransportStreamAdapter(transport, sessionReadWaitMs);
        // The adapter is the registry key — the session's end callback can
        // reference it without a declaration cycle.
        var session = new ImapSession(adapter, store, idleNotifier, namespaceConfig,
                sessionReadWaitMs, () -> {
                    sessions.remove(adapter);
                    if (onSessionEnd != null) {
                        onSessionEnd.run();
                    }
                });
        sessions.put(adapter, session);
        Thread.ofVirtual().name("imap-session-" + sessionCounter.incrementAndGet()).start(session);
    }

    /**
     * Returns the port the server is bound to.
     *
     * @return the bound port
     */
    public int port() {
        return boundPort;
    }

    /**
     * Returns the idle notifier for this server.
     *
     * @return the idle notifier
     */
    public IdleNotifier idleNotifier() {
        return idleNotifier;
    }

    /** Returns the number of active client sessions. */
    public int sessionCount() {
        return sessions.size();
    }

    /**
     * Returns true if the server is running.
     *
     * @return true if running
     */
    public boolean isRunning() {
        return running.get();
    }

    @Override
    public void close() {
        running.set(false);
        try {
            if (serverSocket != null && !serverSocket.isClosed()) {
                serverSocket.close();
            }
        } catch (IOException e) {
            LOG.debug("Error closing server socket", e);
        }
        // End active sessions so no parked session thread outlives the server:
        // closing each session's transport wakes its parked read (EOF), the
        // session thread fires its end callback and exits.
        sessions.values().forEach(ImapSession::close);
        sessions.clear();
    }
}
