package ssg.legoflow.ssh.server;

import ssg.legoflow.ssh.auth.AuthContext;
import ssg.legoflow.ssh.auth.AuthResult;
import ssg.legoflow.ssh.hostkey.HostKeyAlgorithm;
import ssg.legoflow.ssh.hostkey.SshKeyPair;
import ssg.legoflow.ssh.kex.KexInit;
import ssg.legoflow.ssh.scp.ScpServer;
import ssg.legoflow.ssh.sftp.SftpServer;
import ssg.legoflow.ssh.transport.SshTransport;
import ssg.legoflow.ssh.transport.SshTransportCodec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.*;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
/**
 * SSH server implementation supporting multiple concurrent connections.
 *
 * <p>Uses virtual threads for connection handling.
 *
 * @since 0.1.0
 */
public final class SshServer implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(SshServer.class);

    private final SshServerConfig config;
    private SshKeyPair hostKey;
    private AuthContext authContext;
    private ShellFactory shellFactory;
    private CommandFactory commandFactory;
    private ForwardingFilter forwardingFilter = ForwardingFilter.denyAll();
    private Path rootDirectory;
    private ServerSocket serverSocket;
    private ExecutorService executor;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicInteger connectionCount = new AtomicInteger(0);
    /** Latch for tests to wait until a new connection is accepted (signaled synchronously in accept loop). */
    private volatile CountDownLatch connectionLatch;
    private final ConcurrentHashMap<Integer, SshTransport> connections = new ConcurrentHashMap<>();

    /**
     * Creates a new SSH server with default configuration.
     */
    public SshServer() {
        this(SshServerConfig.defaults());
    }

    /**
     * Creates a new SSH server with the given configuration.
     *
     * @param config the server configuration
     */
    public SshServer(SshServerConfig config) {
        this.config = Objects.requireNonNull(config, "config");
    }

    /**
     * Sets the host key for this server.
     *
     * @param hostKey the host key pair
     * @return this server for chaining
     */
    public SshServer setHostKey(SshKeyPair hostKey) {
        this.hostKey = Objects.requireNonNull(hostKey, "hostKey");
        return this;
    }

    /**
     * Sets the authenticator.
     *
     * @param authContext the authentication context
     * @return this server for chaining
     */
    public SshServer setAuthenticator(AuthContext authContext) {
        this.authContext = Objects.requireNonNull(authContext, "authContext");
        return this;
    }

    /**
     * Sets the shell factory.
     *
     * @param shellFactory the shell factory
     * @return this server for chaining
     */
    public SshServer setShellFactory(ShellFactory shellFactory) {
        this.shellFactory = shellFactory;
        return this;
    }

    /**
     * Sets the command factory.
     *
     * @param commandFactory the command factory
     * @return this server for chaining
     */
    public SshServer setCommandFactory(CommandFactory commandFactory) {
        this.commandFactory = commandFactory;
        return this;
    }

    /**
     * Sets the forwarding filter.
     *
     * @param filter the forwarding filter
     * @return this server for chaining
     */
    public SshServer setForwardingFilter(ForwardingFilter filter) {
        this.forwardingFilter = Objects.requireNonNull(filter, "filter");
        return this;
    }

    /**
     * Sets the root directory for SFTP and SCP file operations.
     *
     * @param rootDirectory the root directory
     * @return this server for chaining
     */
    public SshServer setRootDirectory(Path rootDirectory) {
        this.rootDirectory = Objects.requireNonNull(rootDirectory, "rootDirectory");
        return this;
    }

    /**
     * Starts the SSH server and binds to the configured port.
     *
     * @throws IOException if binding fails
     */
    public void bind() throws IOException {
        bind(config.port());
    }

    /**
     * Starts the SSH server on the specified port.
     *
     * @param port the port to listen on
     * @throws IOException if binding fails
     */
    public void bind(int port) throws IOException {
        if (hostKey == null) {
            throw new IllegalStateException("Host key not set");
        }
        if (authContext == null) {
            throw new IllegalStateException("Authenticator not set");
        }

        serverSocket = new ServerSocket();
        serverSocket.setReuseAddress(true);
        serverSocket.bind(new InetSocketAddress(config.bindAddress(), port));
        running.set(true);
        executor = Executors.newVirtualThreadPerTaskExecutor();

        LOG.info("SSH server started on port {}", port);

        executor.submit(this::acceptLoop);
    }

    /**
     * Returns the actual port the server is listening on.
     *
     * @return the port number
     */
    public int port() {
        return serverSocket != null ? serverSocket.getLocalPort() : config.port();
    }

    /**
     * Starts connection handling WITHOUT binding a socket — the
     * DP/DF/service branch, where the service channel manager accepts
     * connections and hands each over through
     * {@link #handleExternalConnection(SshTransport, int)}.
     *
     * @throws IllegalStateException if the host key or authenticator is not set
     */
    public void startExternalAccept() {
        if (hostKey == null) {
            throw new IllegalStateException("Host key not set");
        }
        if (authContext == null) {
            throw new IllegalStateException("Authenticator not set");
        }
        if (!running.compareAndSet(false, true)) {
            throw new IllegalStateException("Server already running");
        }
        executor = Executors.newVirtualThreadPerTaskExecutor();
        LOG.info("SSH server started (external accept)");
    }

    /**
     * Handles a connection accepted externally (service branch). Reserves a
     * connection slot — the connection is refused when the server is stopped
     * or at capacity — and runs the protocol on the server's virtual-thread
     * executor.
     *
     * @param transport the established transport (server role)
     * @param connId    the connection identifier
     */
    public void handleExternalConnection(SshTransport transport, int connId) {
        if (!running.get() || connectionCount.incrementAndGet() > config.maxConcurrentConnections()) {
            connectionCount.decrementAndGet();
            try { transport.close(); } catch (IOException ignored) {}
            return;
        }
        executor.submit(() -> handleConnection(transport, connId));
    }

    /**
     * Returns whether the server is running.
     *
     * @return true if running
     */
    public boolean isRunning() { return running.get(); }

    /**
     * Returns the number of active connections.
     *
     * @return connection count
     */
    public int connectionCount() { return connectionCount.get(); }

    /** Reset the connection latch so tests can await the next accepted connection. */
    public void resetConnectionLatch() {
        this.connectionLatch = new CountDownLatch(1);
    }

    /** Await a single connection to be accepted by the server, up to timeoutMs. */
    public boolean awaitConnection(long timeoutMs) throws InterruptedException {
        var latch = this.connectionLatch;
        if (latch == null) {
            return false;
        }
        return latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    @Override
    public void close() throws IOException {
        running.set(false);
        if (serverSocket != null && !serverSocket.isClosed()) {
            serverSocket.close();
        }
        for (SshTransport transport : connections.values()) {
            try { transport.close(); } catch (IOException ignored) {}
        }
        connections.clear();
        if (executor != null) {
            executor.shutdownNow();
        }
        LOG.info("SSH server stopped");
    }

    private void acceptLoop() {
        while (running.get()) {
            try {
                Socket clientSocket = serverSocket.accept();
                // Increment count and signal latch synchronously in the accept thread
                // to avoid virtual-thread scheduling delays on CI runners.
                int connId = connectionCount.incrementAndGet();
                if (connectionLatch != null) {
                    connectionLatch.countDown();
                    connectionLatch = null;
                }
                if (connId > config.maxConcurrentConnections()) {
                    connectionCount.decrementAndGet();
                    clientSocket.close();
                    continue;
                }
                executor.submit(() -> handleConnection(clientSocket, connId));
            } catch (IOException e) {
                if (running.get()) {
                    LOG.error("Error accepting connection", e);
                }
            }
        }
    }

    private void handleConnection(Socket clientSocket, int connId) {
        try {
            SshTransport transport = new SshTransport(clientSocket, true);
            try {
                handleConnection(transport, connId);
            } finally {
                try { clientSocket.close(); } catch (IOException ignored) {}
            }
        } catch (IOException e) {
            connections.remove(connId);
            connectionCount.decrementAndGet();
            try { clientSocket.close(); } catch (IOException ignored) {}
            LOG.error("Error creating transport for connection {}", connId, e);
        }
    }

    /**
     * Handles a connection over an already-established transport — the
     * DP/DF/service branch, where the channel is owned by the service
     * channel manager and the bytes arrive through a stream view of the
     * pipeline transport. Runs the identical protocol path as the socket
     * branch (version exchange, KEX, authentication, connection protocol)
     * on the calling (virtual) thread.
     *
     * <p>The caller must have reserved a connection slot (the accept loop
     * in the socket branch, {@link #handleExternalConnection(SshTransport, int)}
     * in the service branch); this method releases the slot on exit.
     *
     * @param transport the established transport (server role)
     * @param connId    the connection identifier
     */
    public void handleConnection(SshTransport transport, int connId) {
        try {
            connections.put(connId, transport);

            // Version exchange
            transport.exchangeVersions();

            // Read client KEXINIT
            byte[] clientKexPayload = transport.readPacket();
            KexInit clientKexInit = KexInit.decode(clientKexPayload);
            transport.setRemoteKexInitBytes(clientKexPayload);

            // Send server KEXINIT with the server's configured preferences
            // (normal padding per finding #5). Using KexInit.defaultKexInit()
            // here is wrong: that list is tuned for the CLIENT side (client
            // preference order), and per RFC 4253 §7.1 the negotiated algorithm
            // is the first in the CLIENT's list the server also supports — an
            // out-of-order server list causes peers that prefer curve25519 to
            // negotiate a different KEX than this server computes.
            // Advertise ONLY the host key algorithm the server actually holds.
            // The server signs KEX_ECDH_REPLY with this single key (RFC 4253
            // §7.2: the reply must carry a public host key of the negotiated
            // type), so advertising algorithms without matching keys makes
            // peers whose preference order ranks them higher (e.g. MINA
            // prefers ecdsa-sha2-nistp256 over ssh-ed25519) negotiate a type
            // the server cannot honor — it would reply with a different key
            // type than the client selected, and the client rejects the KEX.
            KexInit serverKexInit = KexInit.serverKexInit(
                    config.preferredKexAlgorithms(),
                    java.util.List.of(hostKey.algorithm()),
                    config.preferredCiphers(),
                    config.preferredMacs());
            transport.sendKexInit(serverKexInit);

            // Negotiate
            transport.negotiateAlgorithms(serverKexInit, clientKexInit);

            // Set server host key and perform key exchange (DH + applyNewKeys + NEWKEYS)
            transport.setServerHostKey(hostKey);
            transport.performKeyExchange(
                transport.remoteVersion().toString(),
                transport.localVersion().toString());
            // Handle service request for ssh-userauth
            byte[] serviceReq = transport.readPacket();
            if (serviceReq.length == 0 || (serviceReq[0] & 0xFF) != 5) {
                LOG.debug("Unexpected first post-KEX message: {}",
                        serviceReq.length > 0 ? serviceReq[0] & 0xFF : "EOF");
                return;
            }
            transport.sendServiceAccept("ssh-userauth");

            // Handle authentication. RFC 4252: the client sends ONE
            // USERAUTH_REQUEST per attempt and typically tries several methods
            // in sequence (none -> publickey query -> publickey signature, or
            // password). A USERAUTH_FAILURE response must NOT close the
            // connection — the client continues with the next method.
            String authenticatedUser = null;
            int attempt = 0;
            while (attempt < config.maxAuthAttempts() && authenticatedUser == null) {
                byte[] authReq;
                try {
                    authReq = transport.readPacket();
                } catch (java.net.SocketTimeoutException e) {
                    // Idle client (e.g. waiting on user input). OpenSSH sshd has
                    // no default auth inactivity limit — keep waiting without
                    // consuming an auth attempt.
                    continue;
                }
                attempt++;
                if (authReq.length == 0) break;
                int authMsgType = authReq[0] & 0xFF;
                if (authMsgType == 1) return; // SSH_MSG_DISCONNECT
                if (authMsgType != 50) {
                    LOG.debug("Ignoring non-USERAUTH_REQUEST during auth: {}", authMsgType);
                    continue;
                }
                authenticatedUser = handleAuth(transport, authReq);
            }
            if (authenticatedUser == null) {
                return; // auth failed after all attempts
            }
            LOG.info("Client '{}' authenticated, connection {}", authenticatedUser, connId);

            // [FREEZE-F8] RFC 4252 §1: after authentication the client MAY
            // request the "ssh-connection" service, but is not required to.
            // OpenSSH (verified: 8.9p1 server + 10.3 client, 2026-12-02) does
            // NOT send the service request — it starts the connection protocol
            // (CHANNEL_OPEN, 90) directly after USERAUTH_SUCCESS. The server
            // therefore must accept connection-layer packets immediately; the
            // (rare) explicit service request is handled inside the loop.
            processConnectionPackets(transport, connId, authenticatedUser);

        } catch (Exception e) {
            e.printStackTrace();
            LOG.error("Connection {} error: {}", connId, e.getMessage(), e);
        } finally {
            connections.remove(connId);
            connectionCount.decrementAndGet();
            try { transport.close(); } catch (IOException ignored) {}
        }
    }

    private String handleAuth(SshTransport transport, byte[] authReq) throws IOException {
        if (authReq.length == 0) return null;
        ByteBuffer buf = ByteBuffer.wrap(authReq);
        buf.get(); // skip message type (50)
        String username = SshTransportCodec.readString(buf);
        String serviceName = SshTransportCodec.readString(buf);
        String method = SshTransportCodec.readString(buf);
        LOG.debug("Auth request: username={} service={} method={}", username, serviceName, method);

        // RFC 4252 §5.2: the "none" method is reserved and MUST be rejected
        // (unless no authentication is required). Clients send it to learn the
        // list of supported methods — respond with USERAUTH_FAILURE + list.
        if ("none".equals(method)) {
            sendAuthFailure(transport, authContext != null ? authContext.allowedMethods() : java.util.List.of());
            return null; // not authenticated, but the connection CONTINUES
        }

        if ("password".equals(method) && authContext != null) {
            SshTransportCodec.readBoolean(buf); // skip 'new password' flag
            String password = SshTransportCodec.readString(buf);
            AuthResult result = authContext.authenticatePassword(username, password);
            if (result instanceof AuthResult.Success) {
                transport.sendPacket(new byte[]{52}); // SSH_MSG_USERAUTH_SUCCESS
                return username;
            } else {
                // Send SSH_MSG_USERAUTH_FAILURE with allowed methods
                var failure = (AuthResult.Failure) result;
                ByteBuffer failureBuf = ByteBuffer.allocate(256);
                failureBuf.put((byte) 51); // SSH_MSG_USERAUTH_FAILURE
                SshTransportCodec.writeNameList(failureBuf, failure.authMethodsThatCanContinue());
                failureBuf.put((byte) (failure.partialSuccess() ? 1 : 0));
                failureBuf.flip();
                byte[] failureData = new byte[failureBuf.remaining()];
                failureBuf.get(failureData);
                transport.sendPacket(failureData);
                return null; // Auth failed
            }
        }

        // Handle keyboard-interactive if auth context supports it
        if ("keyboard-interactive".equals(method) && authContext != null) {
            String submethods = SshTransportCodec.readString(buf);
            SshTransportCodec.readUint32(buf); // language tag length
            byte[] langTag = SshTransportCodec.readBinary(buf);
            // For now, respond with failure since keyboard-interactive is not fully implemented
            ByteBuffer failureBuf = ByteBuffer.allocate(256);
            failureBuf.put((byte) 51); // SSH_MSG_USERAUTH_FAILURE
            SshTransportCodec.writeNameList(failureBuf, java.util.List.copyOf(authContext.allowedMethods()));
            failureBuf.put((byte) 0); // no partial success
            failureBuf.flip();
            byte[] failureData = new byte[failureBuf.remaining()];
            failureBuf.get(failureData);
            transport.sendPacket(failureData);
            return null;
        }

        // RFC 4252 §7: publickey auth has two phases.
        //  Query:      [key type][boolean FALSE]        -> SSH_MSG_USERAUTH_PK_OK (60)
        //  Signature:  [key type][boolean TRUE][sig]    -> verify, then SUCCESS (52)
        if ("publickey".equals(method) && authContext != null) {
            // Wire order (RFC 4252 §7): boolean, THEN key type, THEN key blob
            // (and the signature in the signature phase).
            boolean haveSignature = SshTransportCodec.readBoolean(buf);
            String keyType = SshTransportCodec.readString(buf);
            byte[] publicKeyBlob = SshTransportCodec.readBinary(buf);

            AuthResult keyCheck = authContext.authenticatePublicKey(username, publicKeyBlob);
            boolean keyAccepted = keyCheck instanceof AuthResult.Success;

            if (!haveSignature) {
                // Query phase: tell the client whether this key would be accepted.
                if (keyAccepted) {
                    ByteBuffer ok = ByteBuffer.allocate(1 + 4 + keyType.length() + 4 + publicKeyBlob.length);
                    ok.put((byte) 60); // SSH_MSG_USERAUTH_PK_OK
                    SshTransportCodec.writeString(ok, keyType);
                    SshTransportCodec.writeBinary(ok, publicKeyBlob);
                    ok.flip();
                    byte[] okData = new byte[ok.remaining()];
                    ok.get(okData);
                    transport.sendPacket(okData);
                } else {
                    sendAuthFailure(transport, authContext.allowedMethods());
                }
                return null; // not authenticated yet, connection continues
            }

            byte[] signature = SshTransportCodec.readBinary(buf);

            // RFC 4252 §7: the signature covers
            //   string session_id || byte 50 || string user || string service
            //   || string "publickey" || boolean TRUE || string key type || string key blob
            boolean signatureValid = false;
            try {
                byte[] toSign = buildPublickeyAuthData(
                        transport.sessionId(), username, serviceName, keyType, publicKeyBlob);
                HostKeyAlgorithm hka = HostKeyAlgorithm.create(keyType);
                signatureValid = hka != null && hka.verify(publicKeyBlob, toSign, signature);
            } catch (Exception e) {
                LOG.error("Signature verification failed for {} ({})", username, keyType, e);
            }

            if (keyAccepted && signatureValid) {
                transport.sendPacket(new byte[]{52}); // SSH_MSG_USERAUTH_SUCCESS
                return username;
            }
            sendAuthFailure(transport, authContext.allowedMethods());
            return null; // Auth failed
        }

        // No matching auth method or no auth context configured — reject, but
        // keep the connection alive (the client may try another method).
        sendAuthFailure(transport, authContext != null ? authContext.allowedMethods() : java.util.List.of());
        return null;
    }

    /**
     * Sends SSH_MSG_USERAUTH_FAILURE (51) with the list of methods the server
     * is willing to accept.
     */
    private void sendAuthFailure(SshTransport transport, java.util.Collection<String> methods) throws IOException {
        ByteBuffer failureBuf = ByteBuffer.allocate(64 + 4 * methods.size());
        failureBuf.put((byte) 51); // SSH_MSG_USERAUTH_FAILURE
        SshTransportCodec.writeNameList(failureBuf, new java.util.ArrayList<>(methods));
        failureBuf.put((byte) 0); // no partial success
        failureBuf.flip();
        byte[] failureData = new byte[failureBuf.remaining()];
        failureBuf.get(failureData);
        transport.sendPacket(failureData);
    }

    /**
     * Builds the data a publickey auth signature is computed over (RFC 4252 §7).
     */
    private static byte[] buildPublickeyAuthData(byte[] sessionId, String user, String service,
                                                  String keyType, byte[] keyBlob) {
        int size = (sessionId != null ? 4 + sessionId.length : 0)
                + 1
                + 4 + user.getBytes(StandardCharsets.UTF_8).length
                + 4 + service.getBytes(StandardCharsets.UTF_8).length
                + 4 + 11 // "publickey"
                + 1
                + 4 + keyType.getBytes(StandardCharsets.UTF_8).length
                + 4 + keyBlob.length;
        ByteBuffer b = ByteBuffer.allocate(size);
        if (sessionId != null) {
            SshTransportCodec.writeBinary(b, sessionId);
        }
        b.put((byte) 50); // SSH_MSG_USERAUTH_REQUEST
        SshTransportCodec.writeString(b, user);
        SshTransportCodec.writeString(b, service);
        SshTransportCodec.writeString(b, "publickey");
        b.put((byte) 1); // boolean TRUE
        SshTransportCodec.writeString(b, keyType);
        SshTransportCodec.writeBinary(b, keyBlob);
        b.flip();
        byte[] out = new byte[b.remaining()];
        b.get(out);
        return out;
    }
    private void processConnectionPackets(SshTransport transport, int connId, String user) throws IOException {
        // Track server-side channels: channelId -> piped streams for communication
        ConcurrentHashMap<Integer, ChannelState> channels = new ConcurrentHashMap<>();
        AtomicInteger nextChannelId = new AtomicInteger(0);

        while (!transport.isClosed()) {
            byte[] packet;
            try {
                packet = transport.readPacket();
            } catch (java.net.SocketTimeoutException e) {
                // Idle connection (client between packets, interactive session).
                // OpenSSH sshd defaults to IdleTimeout 0 — keep waiting.
                continue;
            }
            try {
                if (packet.length == 0) continue;
                int msgType = packet[0] & 0xFF;

                switch (msgType) {
                    case 1 -> { return; } // SSH_MSG_DISCONNECT
                    case 5 -> { // SSH_MSG_SERVICE_REQUEST (rare: OpenSSH does not send it)
                        java.nio.ByteBuffer svcBuf = java.nio.ByteBuffer.wrap(packet);
                        svcBuf.get(); // skip type
                        String service = SshTransportCodec.readString(svcBuf);
                        if ("ssh-connection".equals(service)) {
                            transport.sendServiceAccept("ssh-connection");
                        } else {
                            // RFC 4253: rejected service request -> DISCONNECT and disconnect
                            LOG.debug("Unknown service request: {}", service);
                            transport.disconnect(8, "Unknown service " + service); // SSH_DISCONNECT_BY_APPLICATION (RFC 4251 §11.1)
                            return;
                        }
                    }
                    case 90 -> handleChannelOpen(transport, packet, channels, nextChannelId);
                    case 94 -> handleChannelData(transport, packet, channels);
                    case 96 -> handleChannelEof(transport, packet, channels);
                    case 97 -> handleChannelClose(transport, packet, channels);
                    case 98 -> handleChannelRequest(transport, packet, channels, user);
                    default -> LOG.debug("Server ignoring message type: {}", msgType);
                }
            } catch (IOException e) {
                break;
            }
        }
    }

    private void handleChannelOpen(SshTransport transport, byte[] packet,
                                   ConcurrentHashMap<Integer, ChannelState> channels,
                                   AtomicInteger nextChannelId) throws IOException {
        ByteBuffer buf = ByteBuffer.wrap(packet);
        buf.get(); // skip type
        String channelType = SshTransportCodec.readString(buf);
        int senderChannel = buf.getInt();
        long initialWindow = SshTransportCodec.readUint32(buf);
        long maxPacket = SshTransportCodec.readUint32(buf);

        int localId = nextChannelId.getAndIncrement();
        ChannelState state = new ChannelState(localId, senderChannel);
        channels.put(localId, state);

        if ("direct-tcpip".equals(channelType)) {
            // Parse direct-tcpip extra data
            String targetHost = SshTransportCodec.readString(buf);
            int targetPort = buf.getInt();
            String originatorAddress = SshTransportCodec.readString(buf);
            int originatorPort = buf.getInt();

            // Check forwarding filter
            if (forwardingFilter != null && !forwardingFilter.allow("", targetHost, targetPort)) {
                sendChannelOpenFailure(transport, senderChannel, 1, "Forwarding denied");
                channels.remove(localId);
                return;
            }
        }

        // Send channel open confirmation
        ByteBuffer reply = ByteBuffer.allocate(256);
        reply.put((byte) 91); // SSH_MSG_CHANNEL_OPEN_CONFIRMATION
        reply.putInt(senderChannel);
        reply.putInt(localId);
        reply.putInt(2 * 1024 * 1024); // initial window 2MB
        reply.putInt(32 * 1024); // max packet 32KB
        reply.flip();
        byte[] payload = new byte[reply.remaining()];
        reply.get(payload);
        transport.sendPacket(payload);

        LOG.debug("Opened channel {} (type={}, remote={})", localId, channelType, senderChannel);
    }

    private void handleChannelRequest(SshTransport transport, byte[] packet,
                                      ConcurrentHashMap<Integer, ChannelState> channels,
                                      String user)
            throws IOException {
        ByteBuffer buf = ByteBuffer.wrap(packet);
        buf.get(); // skip type
        int recipientChannel = buf.getInt();
        String requestType = SshTransportCodec.readString(buf);
        boolean wantReply = SshTransportCodec.readBoolean(buf);

        ChannelState state = findByRemoteId(channels, recipientChannel);
        if (state == null) {
            if (wantReply) sendChannelFailure(transport, recipientChannel);
            return;
        }

        LOG.debug("Channel request: type={}, channel={}", requestType, recipientChannel);

        switch (requestType) {
            case "exec" -> {
                String command = SshTransportCodec.readString(buf);

                // Handle SCP commands
                if (command.startsWith("scp ")) {
                    if (wantReply) sendChannelSuccess(transport, state.remoteId);
                    handleScpCommand(transport, state, command, channels);
                } else if (commandFactory != null) {
                    // Register the stdin data/EOF handlers BEFORE replying
                    // CHANNEL_SUCCESS: the client may only send CHANNEL_DATA
                    // after receiving that reply (RFC 4254 §5.1), so this
                    // ordering guarantees the first data packet cannot race
                    // the async command task and be dropped.
                    CommandPipes pipes = prepareCommandPipes(state);
                    if (pipes == null) {
                        if (wantReply) sendChannelFailure(transport, state.remoteId);
                    } else {
                        if (wantReply) sendChannelSuccess(transport, state.remoteId);
                        executeCommand(transport, state, user, command, pipes);
                    }
                } else {
                    if (wantReply) sendChannelSuccess(transport, state.remoteId);
                    // Echo back the command
                    String result = "Executed: " + command + "\n";
                    sendChannelData(transport, state.remoteId,
                            result.getBytes(StandardCharsets.UTF_8));
                    sendChannelEof(transport, state.remoteId);
                    sendChannelClose(transport, state.remoteId);
                }
            }
            case "shell" -> {
                if (wantReply) sendChannelSuccess(transport, state.remoteId);

                if (shellFactory != null) {
                    executeShell(transport, state, channels);
                } else {
                    sendChannelData(transport, state.remoteId,
                            "No shell configured\n".getBytes(StandardCharsets.UTF_8));
                    sendChannelEof(transport, state.remoteId);
                    sendChannelClose(transport, state.remoteId);
                }
            }
            case "pty-req" -> {
                // Accept PTY request
                if (wantReply) sendChannelSuccess(transport, state.remoteId);
            }
            case "subsystem" -> {
                String subsystem = SshTransportCodec.readString(buf);
                if ("sftp".equals(subsystem)) {
                    if (wantReply) sendChannelSuccess(transport, state.remoteId);
                    state.sftpMode = true;
                    state.sftpServer = new SftpServer(
                            rootDirectory != null ? rootDirectory : Path.of(System.getProperty("java.io.tmpdir")));
                } else {
                    if (wantReply) sendChannelFailure(transport, state.remoteId);
                }
            }
            default -> {
                if (wantReply) sendChannelSuccess(transport, state.remoteId);
            }
        }
    }

    private void handleChannelData(SshTransport transport, byte[] packet,
                                   ConcurrentHashMap<Integer, ChannelState> channels)
            throws IOException {
        ByteBuffer buf = ByteBuffer.wrap(packet);
        buf.get(); // skip type
        int recipientChannel = buf.getInt();
        byte[] data = SshTransportCodec.readBinary(buf);

        ChannelState state = findByRemoteId(channels, recipientChannel);
        if (state == null) return;

        if (state.sftpMode && state.sftpServer != null) {
            // Forward to SFTP server
            byte[] response = state.sftpServer.handlePacket(data);
            sendChannelData(transport, state.remoteId, response);
        } else if (state.dataHandler != null) {
            state.dataHandler.accept(data);
        } else {
            LOG.debug("Channel data dropped (no data handler) for channel {}", recipientChannel);
        }
    }

    private void handleChannelEof(SshTransport transport, byte[] packet,
                                  ConcurrentHashMap<Integer, ChannelState> channels)
            throws IOException {
        ByteBuffer buf = ByteBuffer.wrap(packet);
        buf.get(); // skip type
        int recipientChannel = buf.getInt();
        LOG.debug("Channel EOF received for {}", recipientChannel);

        // RFC 4254 §5.3: the sender has no more data to send. Close the backing
        // process's stdin so stdin-bound commands (e.g. `cat`) can terminate.
        ChannelState state = findByRemoteId(channels, recipientChannel);
        if (state != null && state.stdinClose != null) {
            state.stdinClose.run();
            state.stdinClose = null;
        }
    }

    private void handleChannelClose(SshTransport transport, byte[] packet,
                                    ConcurrentHashMap<Integer, ChannelState> channels)
            throws IOException {
        ByteBuffer buf = ByteBuffer.wrap(packet);
        buf.get(); // skip type
        int recipientChannel = buf.getInt();

        ChannelState state = findByRemoteId(channels, recipientChannel);
        if (state != null) {
            // The client has ended the channel: also close the command's stdin
            // so stdin-bound commands (e.g. `cat`) terminate even when the
            // client closed without a prior CHANNEL_EOF.
            if (state.stdinClose != null) {
                state.stdinClose.run();
                state.stdinClose = null;
            }
            // Send close back
            sendChannelClose(transport, state.remoteId);
            channels.remove(state.localId);
            LOG.debug("Channel {} closed", state.localId);
        }
    }

    /**
     * Creates the per-command pipes and registers the stdin handlers on the
     * channel state. Called synchronously on the handler thread BEFORE the
     * CHANNEL_SUCCESS reply is sent (see the "exec" case), so client data
     * cannot arrive before the handlers exist.
     */
    private CommandPipes prepareCommandPipes(ChannelState state) {
        try {
            PipedOutputStream cmdOut = new PipedOutputStream();
            PipedInputStream cmdOutRead = new PipedInputStream(cmdOut);
            PipedOutputStream cmdErr = new PipedOutputStream();
            PipedInputStream cmdInRead = new PipedInputStream();
            PipedOutputStream cmdInWrite = new PipedOutputStream(cmdInRead);

            // Forward client CHANNEL_DATA to the command's stdin
            state.dataHandler = data -> {
                try {
                    cmdInWrite.write(data);
                    cmdInWrite.flush();
                } catch (IOException ignored) {
                    // process exited — its stdin is gone
                }
            };
            // Client CHANNEL_EOF (or CHANNEL_CLOSE) closes the command's stdin
            state.stdinClose = () -> {
                try {
                    cmdInWrite.close();
                } catch (IOException ignored) {}
            };
            return new CommandPipes(cmdInRead, cmdOut, cmdOutRead, cmdErr);
        } catch (IOException e) {
            LOG.debug("Channel pipe setup failed: {}", e.getMessage());
            state.dataHandler = null;
            state.stdinClose = null;
            return null;
        }
    }

    private void executeCommand(SshTransport transport, ChannelState state, String user, String command,
                                CommandPipes pipes) {
        executor.submit(() -> {
            try {
                // Reader thread for stdout
                executor.submit(() -> {
                    try {
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = pipes.outRead().read(buf)) != -1) {
                            byte[] chunk = new byte[n];
                            System.arraycopy(buf, 0, chunk, 0, n);
                            sendChannelData(transport, state.remoteId, chunk);
                        }
                    } catch (IOException ignored) {}
                });

                // The factory call blocks until the command exits and returns
                // its exit status. It must return at process exit — NOT later,
                // e.g. when the client's stdin closes — so the exit-status
                // request reaches the client promptly (OpenSSH sshd semantics:
                // the child is reaped independently of channel teardown).
                int exitCode = commandFactory.executeCommand(user, pipes.inRead(), command, pipes.out(), pipes.err());
                pipes.out().close();
                pipes.err().close();

                Thread.sleep(50); // Allow reader thread to flush

                // Send exit status, EOF, then close the channel
                // (OpenSSH sshd order: exit-status request -> EOF -> CHANNEL_CLOSE)
                sendExitStatus(transport, state.remoteId, exitCode);
                sendChannelEof(transport, state.remoteId);
                sendChannelClose(transport, state.remoteId);
            } catch (Exception e) {
                LOG.debug("Command execution error: {}", e.getMessage());
            }
        });
    }

    private void executeShell(SshTransport transport, ChannelState state,
                              ConcurrentHashMap<Integer, ChannelState> channels) {
        PipedOutputStream shellInWrite;
        try {
            PipedInputStream shellIn = new PipedInputStream();
            shellInWrite = new PipedOutputStream(shellIn);
            PipedOutputStream shellOut = new PipedOutputStream();
            PipedInputStream shellOutRead = new PipedInputStream(shellOut);
            PipedOutputStream shellErr = new PipedOutputStream();

            // Set up data handler to forward client data to shell stdin
            state.dataHandler = data -> {
                try {
                    shellInWrite.write(data);
                    shellInWrite.flush();
                } catch (IOException ignored) {}
            };
            state.stdinClose = () -> {
                try {
                    shellInWrite.close();
                } catch (IOException ignored) {}
            };

            // Start reader thread for shell stdout
            executor.submit(() -> {
                try {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = shellOutRead.read(buf)) != -1) {
                        byte[] chunk = new byte[n];
                        System.arraycopy(buf, 0, chunk, 0, n);
                        sendChannelData(transport, state.remoteId, chunk);
                    }
                } catch (IOException ignored) {}
            });

            // Run shell on a separate thread
            executor.submit(() -> {
                try {
                    shellFactory.createShell(shellIn, shellOut, shellErr);
                    shellOut.close();
                    shellErr.close();
                } catch (Exception e) {
                    LOG.debug("Shell error: {}", e.getMessage());
                }
            });
        } catch (IOException e) {
            LOG.debug("Shell setup error: {}", e.getMessage());
        }
    }

    private void handleScpCommand(SshTransport transport, ChannelState state, String command,
                                  ConcurrentHashMap<Integer, ChannelState> channels) {
        Path scpRoot = rootDirectory != null ? rootDirectory : Path.of(System.getProperty("java.io.tmpdir"));
        ScpServer scpServer = new ScpServer(scpRoot);

        // Parse SCP command: scp [flags] <path>, where flags are any
        // combination/combination-abbreviations of -r -p -t -f (e.g. "-rt",
        // "-tp", "-rpt"). 't' = sink (upload), 'f' = source (download);
        // the first non-flag token is the remote path.
        boolean sink = false;
        boolean source = false;
        String path = null;
        for (String token : command.substring(4).trim().split("\\s+")) {
            if (token.startsWith("-")) {
                if (token.indexOf('t') >= 0) sink = true;
                if (token.indexOf('f') >= 0) source = true;
            } else if (path == null) {
                path = token;
            }
        }
        if (path == null) {
            LOG.debug("SCP command without path: {}", command);
            return;
        }
        final boolean isSink = sink;
        final boolean isSource = source;
        final String remotePath = path;

        // Set up piped streams for SCP protocol communication
        PipedOutputStream scpInWrite;
        try {
            PipedInputStream scpIn = new PipedInputStream(65536);
            scpInWrite = new PipedOutputStream(scpIn);
            PipedOutputStream scpOut = new PipedOutputStream();
            PipedInputStream scpOutRead = new PipedInputStream(scpOut, 65536);

            // Forward client data to SCP stdin
            state.dataHandler = data -> {
                try {
                    scpInWrite.write(data);
                    scpInWrite.flush();
                } catch (IOException ignored) {}
            };
            state.stdinClose = () -> {
                try {
                    scpInWrite.close();
                } catch (IOException ignored) {}
            };

            // Reader thread: SCP stdout -> channel data to client
            executor.submit(() -> {
                try {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = scpOutRead.read(buf)) != -1) {
                        byte[] chunk = new byte[n];
                        System.arraycopy(buf, 0, chunk, 0, n);
                        sendChannelData(transport, state.remoteId, chunk);
                    }
                } catch (IOException ignored) {}
            });

            // Run SCP handler on a separate thread
            executor.submit(() -> {
                try {
                    if (isSink) {
                        scpServer.handleSink(remotePath, scpIn, scpOut);
                    } else if (isSource) {
                        scpServer.handleSource(remotePath, scpIn, scpOut);
                    }
                    scpOut.close();
                    Thread.sleep(50);
                    sendChannelEof(transport, state.remoteId);
                } catch (Exception e) {
                    LOG.debug("SCP error: {}", e.getMessage());
                }
            });
        } catch (IOException e) {
            LOG.debug("SCP setup error: {}", e.getMessage());
        }
    }

    // --- Packet helpers ---

    private void sendChannelData(SshTransport transport, int remoteId, byte[] data) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(9 + data.length);
        buf.put((byte) 94); // SSH_MSG_CHANNEL_DATA
        buf.putInt(remoteId);
        SshTransportCodec.writeBinary(buf, data);
        buf.flip();
        byte[] payload = new byte[buf.remaining()];
        buf.get(payload);
        transport.sendPacket(payload);
    }

    private void sendChannelEof(SshTransport transport, int remoteId) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(5);
        buf.put((byte) 96); // SSH_MSG_CHANNEL_EOF
        buf.putInt(remoteId);
        transport.sendPacket(buf.array());
    }

    private void sendChannelClose(SshTransport transport, int remoteId) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(5);
        buf.put((byte) 97); // SSH_MSG_CHANNEL_CLOSE
        buf.putInt(remoteId);
        transport.sendPacket(buf.array());
    }

    private void sendChannelSuccess(SshTransport transport, int remoteId) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(5);
        buf.put((byte) 99); // SSH_MSG_CHANNEL_SUCCESS
        buf.putInt(remoteId);
        transport.sendPacket(buf.array());
    }

    private void sendChannelFailure(SshTransport transport, int remoteId) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(5);
        buf.put((byte) 100); // SSH_MSG_CHANNEL_FAILURE
        buf.putInt(remoteId);
        transport.sendPacket(buf.array());
    }

    private void sendChannelOpenFailure(SshTransport transport, int remoteId, int reason,
                                        String description) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(256);
        buf.put((byte) 92); // SSH_MSG_CHANNEL_OPEN_FAILURE
        buf.putInt(remoteId);
        buf.putInt(reason);
        SshTransportCodec.writeString(buf, description);
        SshTransportCodec.writeString(buf, "en");
        buf.flip();
        byte[] payload = new byte[buf.remaining()];
        buf.get(payload);
        transport.sendPacket(payload);
    }

    private void sendExitStatus(SshTransport transport, int remoteId, int exitCode) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(64);
        buf.put((byte) 98); // SSH_MSG_CHANNEL_REQUEST
        buf.putInt(remoteId);
        SshTransportCodec.writeString(buf, "exit-status");
        SshTransportCodec.writeBoolean(buf, false);
        buf.putInt(exitCode);
        buf.flip();
        byte[] payload = new byte[buf.remaining()];
        buf.get(payload);
        transport.sendPacket(payload);
    }

    private ChannelState findByRemoteId(ConcurrentHashMap<Integer, ChannelState> channels,
                                        int remoteId) {
        for (ChannelState state : channels.values()) {
            if (state.remoteId == remoteId) return state;
        }
        return null;
    }

    /**
     * Tracks server-side channel state.
     */
    private static final class ChannelState {
        final int localId;
        final int remoteId;
        volatile boolean sftpMode;
        volatile SftpServer sftpServer;
        /** Forwards client CHANNEL_DATA to the backing process's stdin. */
        volatile java.util.function.Consumer<byte[]> dataHandler;
        /** Invoked once when the client sends CHANNEL_EOF (closes process stdin). */
        volatile Runnable stdinClose;

        ChannelState(int localId, int remoteId) {
            this.localId = localId;
            this.remoteId = remoteId;
        }
    }

    /**
     * Per-command pipe endpoints. Created on the handler thread (before the
     * CHANNEL_SUCCESS reply) and consumed by the async command task.
     */
    private record CommandPipes(PipedInputStream inRead,
                                PipedOutputStream out, PipedInputStream outRead,
                                PipedOutputStream err) {}
}
