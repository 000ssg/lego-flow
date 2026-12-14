package ssg.legoflow.ftp.service;

import ssg.legoflow.ftp.data.DataConnection;
import ssg.legoflow.service.Service;
import ssg.legoflow.service.channel.ByteTransportStreamAdapter;
import ssg.legoflow.service.channel.DataChannel;
import ssg.legoflow.service.channel.PipelineByteTransport;
import ssg.legoflow.service.channel.ServerDataChannel;
import ssg.legoflow.service.channel.TcpDataChannel;
import ssg.legoflow.service.manager.SelectableChannelManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The service-branch FTP data connection (enforce_dpdf Phase 4.6): a
 * per-transfer auxiliary {@link DataChannel} driven by the channel
 * manager's selector, streaming through a per-connection
 * {@link PipelineByteTransport} whose stream view
 * ({@link ByteTransportStreamAdapter}) feeds the same
 * {@code DataTransfer} core as the socket branch.
 *
 * <p>Two kinds, mirroring the dual-channel mapping:
 * <ul>
 *   <li><b>connect</b> (passive client, active server) — a connectable
 *       auxiliary channel; {@link #open()} registers it, starts the async
 *       connect, and waits on the connect latch (the manager fires
 *       {@code onConnect} — or {@code onDisconnect} on a refused peer).</li>
 *   <li><b>listener</b> (passive server, active client) — an auxiliary
 *       server channel bound in the constructor, so {@link #localPort()}
 *       is advertiseable immediately (PASV/EPSV reply, PORT argument);
 *       {@link #open()} waits on the accept latch the manager fires when
 *       the peer connects.</li>
 * </ul>
 *
 * <p>Teardown (D-12): {@link #close()} flushes the outbound queue before
 * closing the transport — a STOR that closes right after its last byte
 * must not discard it — then unregisters the auxiliary channel BEFORE any
 * primary registration of the owner (WIP.md Phase 4.5 teardown order).
 *
 * @since 0.3.0
 */
public final class ServiceDataConnection implements DataConnection {

    private static final Logger LOG = LoggerFactory.getLogger(ServiceDataConnection.class);

    /**
     * Connect-side open budget. The socket branch connects with 10 s on a
     * healthy loopback; under the full-graph CI load the JVM-wide stall
     * regime that broke the 5 s budgets elsewhere (D-31) also swallows a
     * 10 s wall-clock wait (CI run 130688521811: two service-branch data
     * connects failed with IOException while the same transfers passed
     * 12× under local 1-core emulation). 60 s matches the D-33
     * eval-exchange scale: the budget is a HANG DETECTOR, not a rate
     * limiter — a healthy loopback connect is ~ms, and the class-level
     * backstops (E2E @Timeout(300)) still catch a genuinely hung connect.
     */
    private static final long CONNECT_WAIT_MS = 60_000;
    /** Accept-side open budget (the socket branch accepts with a 30 s SO_TIMEOUT). */
    private static final long ACCEPT_WAIT_MS = 30_000;
    /** Per-read timeout on the data stream view (the socket branch data sockets use 30 s). */
    private static final long READ_TIMEOUT_MS = 30_000;
    /**
     * Drain budget for a teardown right after the last byte (D-12). 30 s
     * (was 5 s): the healthy drain is < 1 ms on loopback, so the budget
     * only ever burns when the selector is starved — and a timeout here
     * discards queued bytes (a silently short transfer), so it must
     * outlast the same stall regime as the open budgets.
     */
    private static final Duration FLUSH_TIMEOUT = Duration.ofSeconds(30);

    private enum Kind { CONNECT, LISTEN }

    private final Kind kind;
    private final Service<?, ?> owner;
    private final SelectableChannelManager manager;
    private final FtpServiceDataHandler handler;
    private final CountDownLatch openLatch;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    /** Released from {@link #close()} so the owning source can drop the connection. */
    private volatile Runnable onClosed;

    // Connect side
    private final TcpDataChannel connectChannel;
    private final InetSocketAddress target;
    private final PipelineByteTransport connectTransport;
    private final int peerPort;

    // Listener side
    private final ServerDataChannel listener;
    private final int localPort;
    private volatile DataChannel accepted;
    private volatile PipelineByteTransport acceptTransport;
    private volatile ByteTransportStreamAdapter streams;

    /** Connect side: a channel that will connect to the advertised peer. */
    ServiceDataConnection(Service<?, ?> owner, SelectableChannelManager manager,
                          FtpServiceDataHandler handler, TcpDataChannel channel,
                          PipelineByteTransport transport, InetSocketAddress target) {
        this.kind = Kind.CONNECT;
        this.owner = owner;
        this.manager = manager;
        this.handler = handler;
        this.openLatch = new CountDownLatch(1);
        this.connectChannel = channel;
        this.connectTransport = transport;
        this.target = target;
        this.peerPort = target.getPort();
        this.listener = null;
        this.localPort = 0;
        this.accepted = null;
        this.acceptTransport = null;
        handler.registerConnectChannel(channel, transport, openLatch);
    }

    /** Listener side: a bound channel; {@link #localPort()} is valid from here. */
    ServiceDataConnection(Service<?, ?> owner, SelectableChannelManager manager,
                          FtpServiceDataHandler handler, ServerDataChannel listener,
                          int boundPort) {
        this.kind = Kind.LISTEN;
        this.owner = owner;
        this.manager = manager;
        this.handler = handler;
        this.openLatch = new CountDownLatch(1);
        this.listener = listener;
        this.localPort = boundPort;
        this.connectChannel = null;
        this.connectTransport = null;
        this.target = null;
        this.peerPort = 0;
        this.accepted = null;
        this.acceptTransport = null;
        handler.registerListener(boundPort, openLatch, this::onAccepted);
    }

    /** The owning source's release hook (called from {@link #close()}). */
    void attachReleaseHook(Runnable hook) {
        this.onClosed = hook;
    }

    /** Accept callback (handler thread): install the accepted channel's bridge. */
    private void onAccepted(DataChannel channel) {
        this.accepted = channel;
        this.acceptTransport = new PipelineByteTransport(channel);
        handler.registerAccepted(channel, acceptTransport);
    }

    @Override
    public void open() throws IOException {
        if (closed.get()) {
            throw new IOException("Data connection closed");
        }
        if (kind == Kind.CONNECT) {
            // Register first, then start the async connect (the syslog
            // sender pattern): the selector must own the channel before the
            // connect can complete, or the connectable event is lost.
            manager.registerAuxiliaryChannel(owner, connectChannel, null);
            connectChannel.getSocketChannel().connect(target);
            if (!awaitOpen(CONNECT_WAIT_MS)) {
                close();
                throw new IOException("FTP data connect timed out after " + CONNECT_WAIT_MS + " ms: " + target);
            }
            if (!connectChannel.isOpen()) {
                close();
                throw new IOException("FTP data connect failed: " + target);
            }
        } else {
            if (!awaitOpen(ACCEPT_WAIT_MS)) {
                close();
                throw new IOException("FTP data accept timed out after " + ACCEPT_WAIT_MS + " ms");
            }
            var a = accepted;
            if (a == null || !a.isOpen()) {
                close();
                throw new IOException("FTP data accept failed");
            }
        }
    }

    private boolean awaitOpen(long timeoutMs) throws IOException {
        try {
            return openLatch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("FTP data connection wait interrupted", e);
        }
    }

    @Override
    public int localPort() {
        return kind == Kind.CONNECT ? peerPort : localPort;
    }

    private DataChannel activeChannel() {
        return kind == Kind.CONNECT ? connectChannel : accepted;
    }

    private PipelineByteTransport activeTransport() {
        return kind == Kind.CONNECT ? connectTransport : acceptTransport;
    }

    @Override
    public InputStream getInputStream() throws IOException {
        return streams().getInputStream();
    }

    @Override
    public OutputStream getOutputStream() throws IOException {
        return streams().getOutputStream();
    }

    private ByteTransportStreamAdapter streams() throws IOException {
        var s = streams;
        if (s == null) {
            synchronized (this) {
                s = streams;
                if (s == null) {
                    var t = activeTransport();
                    if (t == null) {
                        throw new IOException("Data connection not open");
                    }
                    s = new ByteTransportStreamAdapter(t, READ_TIMEOUT_MS);
                    streams = s;
                }
            }
        }
        return s;
    }

    @Override
    public boolean isOpen() {
        var ch = activeChannel();
        return !closed.get() && ch != null && ch.isOpen();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        var t = activeTransport();
        if (t != null) {
            // D-12: drain before close — send() is enqueue-only and
            // close() discards the queue; a transfer that closes right
            // after its last byte must flush first.
            if (t.isOpen() && !t.flush(FLUSH_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                LOG.warn("FTP data queue not fully drained before close — "
                        + "the peer may have vanished; last bytes discarded");
            }
            // Also closes the channel.
            t.close();
        }
        if (kind == Kind.CONNECT) {
            handler.removeBridge(connectChannel);
            try {
                manager.unregisterAuxiliaryChannel(owner, connectChannel);
            } catch (Exception e) {
                LOG.debug("Error unregistering FTP data channel: {}", e.getMessage());
            }
        } else {
            var a = accepted;
            if (a != null) {
                handler.removeBridge(a);
            }
            handler.removeListener(localPort);
            try {
                manager.unregisterAuxiliaryServerChannel(owner, listener);
            } catch (Exception e) {
                LOG.debug("Error unregistering FTP data listener: {}", e.getMessage());
            }
        }
        var hook = onClosed;
        if (hook != null) {
            try {
                hook.run();
            } catch (Exception ignored) {
            }
        }
        // Wake an open() parked on the latch: it will find the channel
        // closed and fail fast instead of burning the wait budget.
        openLatch.countDown();
    }

    /** The established channel (after {@link #open()}), for tests and advanced use. */
    public DataChannel channel() {
        return activeChannel();
    }

    /** The per-connection transport (after the channel is established), for tests. */
    public PipelineByteTransport transport() {
        return activeTransport();
    }

    /** The listening channel (listener kind only). */
    public ServerDataChannel listener() {
        return listener;
    }
}
