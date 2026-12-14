package ssg.legoflow.database.mysql.server;

import ssg.legoflow.database.mysql.transport.MysqlTransportStreamAdapter;
import ssg.legoflow.database.mysql.transport.PipelineMysqlTransport;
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
 * Per-client handler for the service-branch MySQL server (enforce_dpdf
 * Phase 9).
 *
 * <p>Every accepted channel gets its own state — created <b>idempotently</b>
 * through {@code computeIfAbsent} from BOTH {@code onConnect} and the
 * first {@code onRead} (WIP.md D-16: the manager's accept path is not
 * ordered with the first read): a {@link PipelineMysqlTransport} ring
 * and a {@link ClientSession} (the shared per-connection handler the
 * socket branch runs in its per-connection virtual thread) on its own
 * virtual thread — the same construction the socket branch's accept
 * loop makes, minus the self-owned reader loop:
 *
 * <ul>
 *   <li>{@code onRead} feeds the ring — the session's stream view parks
 *       in {@code receiveWithTimeout} and is woken by the fresh chunk
 *       (the blocked-read shape the socket branch has, selector-fed);</li>
 *   <li>{@code onWrite} drains the session's responses off the ring;</li>
 *   <li>{@code onDisconnect} closes the ring — the parked session read
 *       returns EOF and the session thread exits.</li>
 * </ul>
 *
 * @since 0.3.0
 */
public final class MysqlServerChannelHandler implements ChannelHandler {

    private static final Logger LOG = LoggerFactory.getLogger(MysqlServerChannelHandler.class);

    /**
     * Per-client session state, exposed to {@code onSession} /
     * {@code onDisconnected} listeners.
     *
     * @param transport      the client's ring (session ↔ selector bridge)
     * @param sessionThread  the virtual thread running the session
     * @param sessionId      the connection id assigned by the handler
     * @param active         false once the session has been torn down
     */
    public record ClientState(
            PipelineMysqlTransport transport,
            Thread sessionThread,
            int sessionId,
            AtomicBoolean active) {
    }

    private final MysqlServer server;
    private final long sessionReadWaitMs;
    private final Consumer<ClientState> sessionListener;
    private final Consumer<ClientState> disconnectionListener;
    private final AtomicLong connectionCounter = new AtomicLong(1);
    private final Map<DataChannel, ClientState> clients = new ConcurrentHashMap<>();

    public MysqlServerChannelHandler(MysqlServer server, long sessionReadWaitMs,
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
        var state = clients.remove(channel);
        if (state != null) {
            state.active().set(false);
            try {
                // Idempotent: if the session already ended (idle-timeout
                // EOF), the ring is already closed. Closing here wakes
                // a parked session read with EOF so the thread exits.
                state.transport().close();
            } catch (Exception e) {
                LOG.debug("Error closing MySQL client state: {}", e.getMessage());
            }
            if (disconnectionListener != null) {
                try {
                    disconnectionListener.accept(state);
                } catch (Exception e) {
                    LOG.debug("MySQL session-disconnect listener failed: {}", e.getMessage());
                }
            }
        }
    }

    @Override
    public void onError(DataChannel channel, Throwable cause) {
        // Includes a protocol error that ended the session: the socket
        // branch ends the connection on a session-loop exception.
        LOG.debug("MySQL service client channel error", cause);
        onDisconnect(channel);
    }

    /** Creates (or returns) the per-client state. */
    private ClientState ensureState(DataChannel channel) {
        return clients.computeIfAbsent(channel, ch -> {
            var transport = new PipelineMysqlTransport(ch);
            // The session reads through the bounded stream view (the
            // same adapter the socket branch's per-connection loop uses,
            // same read-wait cap → same silent-client bound).
            var adapter = new MysqlTransportStreamAdapter(transport, sessionReadWaitMs);
            var sessionId = (int) connectionCounter.getAndIncrement();
            var session = new ClientSession(sessionId, adapter.getInputStream(), adapter.getOutputStream(), server);
            var active = new AtomicBoolean(true);
            var thread = Thread.ofVirtual()
                    .name("mysql-service-session-" + sessionId)
                    .start(() -> {
                        try {
                            session.run();
                        } catch (Exception e) {
                            LOG.debug("MySQL session {} error: {}", sessionId, e.getMessage());
                        }
                    });
            var state = new ClientState(transport, thread, sessionId, active);
            if (sessionListener != null) {
                try {
                    sessionListener.accept(state);
                } catch (Exception e) {
                    LOG.debug("MySQL session listener failed: {}", e.getMessage());
                }
            }
            return state;
        });
    }

    /**
     * Stops serving: every client ring (and with it the channel) is
     * closed — parked session reads wake with EOF and the threads exit.
     */
    void stopAll() {
        for (var entry : clients.entrySet()) {
            var state = entry.getValue();
            state.active().set(false);
            try {
                state.transport().close();
            } catch (Exception ignored) {
            }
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

    public MysqlServer getServer() { return server; }
}
