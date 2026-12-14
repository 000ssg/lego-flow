package ssg.legoflow.network.telnet.gateway.service;

import ssg.legoflow.network.telnet.gateway.TelnetGateway;
import ssg.legoflow.network.terminals.base.io.Terminal;
import ssg.legoflow.network.terminals.base.io.TerminalFactory;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.DataChannel;
import ssg.legoflow.service.channel.PipelineByteTransport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Per-client handler for the service-branch telnet server (enforce_dpdf
 * Phase 8).
 *
 * <p>Every accepted channel gets its own state — created <b>idempotently</b>
 * through {@code computeIfAbsent} from BOTH {@code onConnect} and the
 * first {@code onRead} (WIP.md D-16: the manager's accept path is not
 * ordered with the first read): a per-connection {@link PipelineByteTransport}
 * and a per-client {@link TelnetGateway} built over a fresh terminal from
 * {@link TerminalFactory} — the identical construction the socket branch's
 * {@code TelnetServer.handleConnection} runs per session.
 *
 * <p>Processing is event-driven on the selector thread — no per-client
 * reader loop: {@code onRead} hands the fresh chunk to the gateway (the
 * same {@code gateway.feed(bytes)} call the socket branch's per-session
 * reader thread makes), and the gateway's writes go out through the
 * client's transport — the selector drains them in {@code onWrite}.
 *
 * @since 0.2.0
 */
public final class TelnetServerChannelHandler implements ChannelHandler {

    private static final Logger LOG = LoggerFactory.getLogger(TelnetServerChannelHandler.class);

    /** Per-client session state: the transport, the gateway, and its terminal. */
    public record ClientState(
            PipelineByteTransport transport,
            TelnetGateway gateway,
            Terminal terminal,
            AtomicBoolean active) {
    }

    private final String terminalType;
    private final Consumer<ClientState> sessionListener;
    private final Consumer<ClientState> disconnectionListener;
    private final Map<DataChannel, ClientState> clients = new ConcurrentHashMap<>();

    public TelnetServerChannelHandler(String terminalType,
                                      Consumer<ClientState> sessionListener,
                                      Consumer<ClientState> disconnectionListener) {
        this.terminalType = terminalType;
        this.sessionListener = sessionListener != null ? sessionListener : s -> {};
        this.disconnectionListener = disconnectionListener != null ? disconnectionListener : s -> {};
    }

    @Override
    public void onConnect(DataChannel channel) {
        ensureState(channel); // D-16: create per-client state idempotently
    }

    @Override
    public void onRead(DataChannel channel, ByteBuffer data) {
        if (data == null || !data.hasRemaining()) return;
        // D-16: the first read can dispatch ahead of onConnect — create
        // the state here too. The gateway is the inbound consumer (fed
        // directly from the read chunk — the same call the socket branch's
        // per-session reader thread makes; the transport's ring is
        // outbound-only for the responses).
        var state = ensureState(channel);
        state.gateway().feed(chunkToBytes(data));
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
                state.transport().close();
            } catch (Exception e) {
                LOG.debug("Error closing telnet client state: {}", e.getMessage());
            }
            try {
                disconnectionListener.accept(state);
            } catch (Exception e) {
                LOG.debug("Telnet session disconnection listener error: {}", e.getMessage());
            }
        }
    }

    @Override
    public void onError(DataChannel channel, Throwable cause) {
        // A parser-level failure ends the session — parity with the
        // socket branch's reader thread catching IOException and closing.
        LOG.debug("Telnet service client channel error", cause);
        onDisconnect(channel);
    }

    /** Creates (or returns) the per-client state. */
    private ClientState ensureState(DataChannel channel) {
        return clients.computeIfAbsent(channel, ch -> {
            var transport = new PipelineByteTransport(ch);
            var terminal = TerminalFactory.create(terminalType);
            var gateway = TelnetGateway.forTerminal(terminal)
                    .writer(bytes -> transport.send(ByteBuffer.wrap(bytes)))
                    .build();
            var state = new ClientState(transport, gateway, terminal, new AtomicBoolean(true));
            try {
                sessionListener.accept(state);
            } catch (Exception e) {
                LOG.debug("Telnet session listener error: {}", e.getMessage());
            }
            return state;
        });
    }

    /**
     * Stops serving: every client transport (and with it the channel)
     * is closed — in-flight sessions simply end.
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

    /** Copies a read chunk to a fresh byte array for the gateway. */
    private static byte[] chunkToBytes(ByteBuffer data) {
        var arr = new byte[data.remaining()];
        data.get(arr);
        return arr;
    }
}
