package ssg.legoflow.email.imap.service;

import ssg.legoflow.email.imap.server.ImapServer;
import ssg.legoflow.email.imap.transport.PipelineImapTransport;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.DataChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Per-client handler for the service-branch IMAP server (enforce_dpdf
 * Phase 13).
 *
 * <p>Every accepted channel gets its own state — created <b>idempotently</b>
 * through {@code computeIfAbsent} from BOTH {@code onConnect} and the
 * first {@code onRead} (WIP.md D-16: the manager's accept path is not
 * ordered with the first read): a {@link PipelineImapTransport} ring and
 * the session the shared server core's {@code handleConnection} builds
 * (an {@code ImapSession} tracked in the server's session registry) and
 * runs on its own virtual thread — the same construction the socket
 * branch's accept loop runs per connection, minus the self-owned
 * acceptor:
 *
 * <ul>
 *   <li>{@code onRead} feeds the ring — the session's stream view parks
 *       in {@code receiveWithTimeout} and is woken by the fresh chunk
 *       (the blocked-read shape the socket branch has, selector-fed);</li>
 *   <li>{@code onWrite} drains the session's replies off the ring;</li>
 *   <li>{@code onDisconnect} closes the ring — the parked session read
 *       returns EOF and the session thread exits.</li>
 * </ul>
 *
 * <p>Teardown is idempotent across its three entry points — {@code
 * onDisconnect} (the peer closed first: the manager's -1 read), the
 * session-end callback (the session closed its own channel on a LOGOUT —
 * the channel manager never dispatches {@code onDisconnect} for a
 * self-closed channel, so the handler relies on this callback), and
 * {@code stopAll} (service disconnect) — on each state's {@code active}
 * flag: whichever arrives first tears down, the rest no-op.
 *
 * @since 0.3.0
 */
public final class ImapServerChannelHandler implements ChannelHandler {

    private static final Logger LOG = LoggerFactory.getLogger(ImapServerChannelHandler.class);

    /**
     * Per-client session state, exposed to {@code onSession} /
     * {@code onDisconnected} listeners.
     *
     * @param transport the client's ring (session ↔ selector bridge)
     * @param sessionId the connection id assigned by the handler
     * @param active    false once the session has been torn down
     */
    public record ClientState(
            PipelineImapTransport transport,
            int sessionId,
            AtomicBoolean active) {
    }

    private final ImapServer server;
    private final long sessionReadWaitMs;
    private final Consumer<ClientState> sessionListener;
    private final Consumer<ClientState> disconnectionListener;
    private final AtomicLong connectionCounter = new AtomicLong(1);
    private final Map<DataChannel, ClientState> clients = new ConcurrentHashMap<>();

    public ImapServerChannelHandler(ImapServer server, long sessionReadWaitMs,
                                    Consumer<ClientState> sessionListener,
                                    Consumer<ClientState> disconnectionListener) {
        this.server = server;
        this.sessionReadWaitMs = sessionReadWaitMs;
        this.sessionListener = sessionListener;
        this.disconnectionListener = disconnectionListener;
    }

    @Override
    public void onConnect(DataChannel channel) {
        ensureState(channel); // D-16: create per-client state idempotently
    }

    @Override
    public void onRead(DataChannel channel, ByteBuffer data) {
        if (data == null || !data.hasRemaining()) return;
        // D-16: the first read can dispatch ahead of onConnect — create
        // the state here too. The session parks in the ring; this chunk
        // is what wakes it.
        var state = ensureState(channel);
        state.transport().onRead(channel, data);
    }

    @Override
    public void onWrite(DataChannel channel) {
        var state = clients.get(channel);
        if (state != null) {
            state.transport().onWrite(channel);
        }
    }

    @Override
    public void onDisconnect(DataChannel channel) {
        teardown(clients.remove(channel));
    }

    /**
     * Session-end callback invoked from the session's own virtual thread
     * (enforce_dpdf Phase 13): a LOGOUT makes the session close the
     * channel it owns, and the channel manager skips dispatch for a
     * self-closed channel (invalid selection key), so without this
     * callback the state and the {@code onDisconnected} listener would
     * never fire. Idempotent with {@code onDisconnect} / {@code stopAll}
     * via the state's {@code active} flag.
     */
    void onSessionEnd(DataChannel channel, ClientState state) {
        // Idempotent map removal: a no-op if onDisconnect already took
        // the state (or if state creation is still in flight — the
        // computeIfAbsent lambda stores it after it returns).
        clients.remove(channel, state);
        teardown(state);
    }

    /** Idempotent per-state teardown: the first caller wins. */
    private void teardown(ClientState state) {
        if (state == null || !state.active().compareAndSet(true, false)) {
            return;
        }
        try {
            // Closing the ring also wakes a parked session read with EOF
            // so the session thread exits (idempotent if the session
            // already closed it).
            state.transport().close();
        } catch (Exception e) {
            LOG.debug("Error closing IMAP client state: {}", e.getMessage());
        }
        if (disconnectionListener != null) {
            try {
                disconnectionListener.accept(state);
            } catch (Exception e) {
                LOG.debug("IMAP session-disconnect listener failed: {}", e.getMessage());
            }
        }
    }

    @Override
    public void onError(DataChannel channel, Throwable cause) {
        // Includes a protocol error that ended the session: the socket
        // branch ends the connection on a session-loop exception.
        LOG.debug("IMAP service client channel error", cause);
        onDisconnect(channel);
    }

    /** Creates (or returns) the per-client state. */
    private ClientState ensureState(DataChannel channel) {
        return clients.computeIfAbsent(channel, ch -> {
            var transport = new PipelineImapTransport(ch);
            var sessionId = (int) connectionCounter.getAndIncrement();
            var state = new ClientState(transport, sessionId, new AtomicBoolean(true));
            // The session reads through the bounded stream view (the same
            // adapter the socket branch's per-connection loop uses, same
            // read-wait cap → same silent-client bound; the IDLE
            // accommodation re-arms it from inside the session).
            // handleConnection builds the ImapSession, spawns the session
            // thread, and takes the session-end callback so a LOGOUT
            // (session closes its own channel) still tears the state down.
            // ch/state are effectively final — captured as-is, no copies
            // needed (D-13d).
            server.handleConnection(transport, sessionReadWaitMs,
                    () -> onSessionEnd(ch, state));
            if (sessionListener != null) {
                try {
                    sessionListener.accept(state);
                } catch (Exception e) {
                    LOG.debug("IMAP session listener failed: {}", e.getMessage());
                }
            }
            return state;
        });
    }

    /**
     * Stops serving: every client ring (and with it the channel) is
     * closed — parked session reads wake with EOF and the threads exit.
     * Idempotent with the per-state teardown paths via {@code active}.
     */
    void stopAll() {
        for (var state : clients.values()) {
            teardown(state);
        }
        clients.clear();
    }

    /** Accepted client channels currently being served. */
    Set<DataChannel> clientChannels() {
        return Set.copyOf(clients.keySet());
    }

    /** The live per-client session states. */
    Set<ClientState> clientStates() {
        return Set.copyOf(clients.values());
    }

    public ImapServer getServer() { return server; }
}
