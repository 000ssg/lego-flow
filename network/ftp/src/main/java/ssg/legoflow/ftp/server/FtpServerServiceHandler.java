package ssg.legoflow.ftp.server;

import ssg.legoflow.ftp.service.FtpServiceDataHandler;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.DataChannel;
import ssg.legoflow.service.channel.PipelineByteTransport;
import ssg.legoflow.service.channel.TcpDataChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Per-client control handler for the service-branch FTP server (enforce_dpdf
 * Phase 4.6).
 *
 * <p>Every accepted control channel gets its own state — created
 * <b>idempotently</b> through {@code computeIfAbsent} from BOTH
 * {@code onConnect} and {@code onRead} (the manager's accept path is not
 * ordered with the first read — WIP.md D-16): a {@link FtpSession}, a
 * {@link FtpCommandHandler} wired to the service's auxiliary
 * {@link ssg.legoflow.ftp.service.ServiceDataConnectionSource} (per-transfer
 * data channels), a per-connection {@link PipelineByteTransport} whose
 * stream view feeds the shared {@link FtpControlLoop} — the same loop the
 * socket branch runs, only the byte source differs.
 *
 * <p>Delivery threads: selector events feed the transport's ring; the
 * control loop itself runs on a virtual thread per client (it blocks on
 * {@code readLine}). A peer close latches EOF on the control transport —
 * the loop's {@code readLine} returns -1, the loop exits, and the state
 * tears down (flush-before-close, D-12: the final reply must reach the
 * wire before the channel closes).
 *
 * <p><b>Channel-identity discipline (enforce_dpdf Phase 4):</b> the
 * service's pipeline also carries every per-transfer <i>data</i> channel
 * (auxiliaries), and the pipeline fires every event at every handler.
 * Per-transfer channels are skipped via
 * {@link FtpServiceDataHandler#isDataChannel} — without the skip an
 * accepted data client would get a second, bogus control state whose
 * loop greets the data connection ("220 … ready" on a RETR stream).
 * The data handler sits FIRST in the pipeline so its bridge/pending
 * state is established before this handler classifies a channel.
 *
 * @since 0.3.0
 */
public final class FtpServerServiceHandler implements ChannelHandler {

    private static final Logger LOG = LoggerFactory.getLogger(FtpServerServiceHandler.class);

    /** Tear-down wait for a client loop that has stopped responding (stop path). */
    private static final Duration STOP_WAIT = Duration.ofSeconds(2);
    /**
     * Drain budget for the final reply before close (D-12). 30 s: a
     * timeout here DISCARDS the final reply (a silently short session —
     * the client's read detector then burns its full budget and the
     * test fails with a bare timeout, CI run 130804720092: the QUIT
     * reply was never written because the 5 s drain lost to the
     * stall), so it must outlast the D-31 stall regime, matching the
     * client-side flush budgets (D-36).
     */
    private static final Duration FLUSH_TIMEOUT = Duration.ofSeconds(30);

    private record ClientState(PipelineByteTransport transport, FtpSession session,
                               FtpCommandHandler commands, CountDownLatch terminated) {}

    private final FtpServerService service;
    private final FtpServerConfig config;
    private final FtpFileSystem fileSystem;
    private final FtpAuthenticator authenticator;
    private final FtpServiceDataHandler dataHandler;
    private final Map<DataChannel, ClientState> clients = new ConcurrentHashMap<>();
    private final AtomicBoolean running = new AtomicBoolean(true);

    FtpServerServiceHandler(FtpServerService service, FtpServerConfig config,
                            FtpFileSystem fileSystem, FtpAuthenticator authenticator,
                            FtpServiceDataHandler dataHandler) {
        this.service = service;
        this.config = config;
        this.fileSystem = fileSystem;
        this.authenticator = authenticator;
        this.dataHandler = dataHandler;
    }

    @Override
    public void onConnect(DataChannel channel) {
        if (dataHandler.isDataChannel(channel)) return; // data channels are not control sessions
        ensureState(channel); // D-16: create per-client state idempotently
    }

    @Override
    public void onRead(DataChannel channel, ByteBuffer data) {
        if (dataHandler.isDataChannel(channel)) return;
        if (data == null || !data.hasRemaining()) return;
        // D-16: the first read can dispatch ahead of onConnect — create
        // the state here too.
        ensureState(channel).transport().onRead(channel, data);
    }

    @Override
    public void onWrite(DataChannel channel) {
        if (dataHandler.isDataChannel(channel)) return;
        var state = clients.get(channel);
        if (state != null) {
            state.transport().onWrite(channel);
        }
    }

    @Override
    public void onDisconnect(DataChannel channel) {
        if (dataHandler.isDataChannel(channel)) return;
        var state = clients.get(channel);
        if (state != null) {
            // Wake the loop parked in readLine: it exits on -1 and tears
            // the state down itself (flush-before-close).
            state.transport().markEof();
        }
    }

    @Override
    public void onError(DataChannel channel, Throwable cause) {
        if (dataHandler.isDataChannel(channel)) return;
        LOG.debug("FTP service client channel error", cause);
        onDisconnect(channel);
    }

    /** Creates (or returns) the per-client state and starts its control loop. */
    private ClientState ensureState(DataChannel channel) {
        return clients.computeIfAbsent(channel, ch -> {
            var transport = new PipelineByteTransport(ch);
            var session = new FtpSession(remoteAddressOf(ch));
            var source = service.getDataSource();
            if (source == null) {
                transport.close();
                throw new IllegalStateException("FTP server service not connected");
            }
            var commands = new FtpCommandHandler(session, fileSystem, authenticator, config, source);
            // The stream view mirrors the socket branch's SO_TIMEOUT = sessionTimeout.
            var streams = new ssg.legoflow.service.channel.ByteTransportStreamAdapter(
                    transport, config.sessionTimeout().toMillis());
            var in = new BufferedReader(new InputStreamReader(streams.getInputStream(), StandardCharsets.UTF_8));
            var out = streams.getOutputStream();
            var loop = new FtpControlLoop(session, commands, config, in, out,
                    localAddressOf(ch), running::get);
            var state = new ClientState(transport, session, commands, new CountDownLatch(1));
            Thread.ofVirtual().name("ftp-service-client").start(() -> {
                try {
                    loop.run();
                } catch (Exception e) {
                    if (running.get()) {
                        LOG.debug("FTP service client ended: {}", e.getMessage());
                    }
                } finally {
                    terminate(ch);
                }
            });
            return state;
        });
    }

    /** Tearing down one client: flush the final reply (D-12), close the transport. */
    private void terminate(DataChannel channel) {
        var state = clients.remove(channel);
        if (state == null) {
            return;
        }
        try {
            var t = state.transport();
            if (t.isOpen() && !t.flush(FLUSH_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                LOG.warn("FTP client control queue not fully drained before close — "
                        + "the client may have vanished; last reply discarded");
            }
            // Also closes the channel.
            t.close();
        } catch (Exception e) {
            LOG.debug("Error closing FTP client state: {}", e.getMessage());
        }
        state.terminated().countDown();
    }

    /**
     * Stops serving: the loops exit (EOF on idle readers), any loop still
     * mid-transfer is force-closed after a bounded wait.
     */
    void stopAll() {
        running.set(false);
        for (var entry : clients.entrySet()) {
            entry.getValue().transport().markEof();
        }
        for (var entry : clients.entrySet()) {
            try {
                if (!entry.getValue().terminated().await(STOP_WAIT.toMillis(), TimeUnit.MILLISECONDS)) {
                    LOG.debug("FTP client loop did not stop in time — force-closing");
                    entry.getValue().transport().close();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        // Force-close whatever is left (a loop parked past the budget).
        for (var channel : clients.keySet()) {
            var state = clients.remove(channel);
            if (state != null) {
                try {
                    state.transport().close();
                } catch (Exception ignored) {
                }
                state.terminated().countDown();
            }
        }
    }

    /** Accepted client channels currently being served. */
    Set<DataChannel> clientChannels() {
        return Set.copyOf(clients.keySet());
    }

    private static InetAddress localAddressOf(DataChannel channel) {
        try {
            if (channel instanceof TcpDataChannel tcp) {
                var addr = tcp.getSocketChannel().getLocalAddress();
                if (addr instanceof InetSocketAddress isa) {
                    return isa.getAddress();
                }
            }
        } catch (IOException e) {
            LOG.debug("Cannot read control local address: {}", e.getMessage());
        }
        return InetAddress.getLoopbackAddress();
    }

    private static String remoteAddressOf(DataChannel channel) {
        try {
            if (channel instanceof TcpDataChannel tcp) {
                var addr = tcp.getSocketChannel().getRemoteAddress();
                if (addr != null) {
                    return addr.toString();
                }
            }
        } catch (IOException e) {
            LOG.debug("Cannot read control remote address: {}", e.getMessage());
        }
        return "unknown";
    }

    /** The session for a client channel, or null. */
    FtpSession sessionOf(DataChannel channel) {
        var state = clients.get(channel);
        return state == null ? null : state.session();
    }
}
