package ssg.legoflow.network.ldap.service;

import ssg.legoflow.network.ldap.codec.LdapCodec;
import ssg.legoflow.network.ldap.protocol.LdapMessage;
import ssg.legoflow.network.ldap.server.DirectoryBackend;
import ssg.legoflow.network.ldap.server.LdapRequestDispatcher;
import ssg.legoflow.network.ldap.transport.PipelineLdapTransport;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.DataChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-client handler for the service-branch LDAP server (enforce_dpdf
 * Phase 5).
 *
 * <p>Every accepted channel gets its own state — created <b>idempotently</b>
 * through {@code computeIfAbsent} from BOTH {@code onConnect} and the
 * first {@code onRead} (WIP.md D-16: the manager's accept path is not
 * ordered with the first read): a per-connection {@link PipelineLdapTransport}
 * and an {@link LdapCodec} stream accumulator.
 *
 * <p>Processing is event-driven on the selector thread — no per-client
 * reader loop: {@code onRead} hands the fresh chunk to the codec
 * accumulator (the same instance pattern the service module's pipeline
 * codecs use), dispatches every complete message through the shared
 * {@link LdapRequestDispatcher} (the identical mapping the socket branch
 * runs), and sends the encoded responses over the client's transport —
 * the selector drains them in {@code onWrite}. LDAP is single-channel
 * (no auxiliaries), so no channel-identity guard is needed.
 *
 * @since 0.3.0
 */
public final class LdapServerServiceHandler implements ChannelHandler {

    private static final Logger LOG = LoggerFactory.getLogger(LdapServerServiceHandler.class);

    private record ClientState(PipelineLdapTransport transport, LdapCodec codec) {}

    private final LdapRequestDispatcher dispatcher;
    private final Map<DataChannel, ClientState> clients = new ConcurrentHashMap<>();

    public LdapServerServiceHandler(DirectoryBackend backend) {
        this.dispatcher = new LdapRequestDispatcher(backend);
    }

    @Override
    public void onConnect(DataChannel channel) {
        ensureState(channel); // D-16: create per-client state idempotently
    }

    @Override
    public void onRead(DataChannel channel, ByteBuffer data) {
        if (data == null || !data.hasRemaining()) return;
        // D-16: the first read can dispatch ahead of onConnect — create
        // the state here too. The codec accumulator is the inbound
        // consumer (fed directly from the read chunk — exactly the
        // service-module pipeline-codec contract); the transport's ring
        // is not used for inbound and would just accumulate.
        var state = ensureState(channel);
        var messages = state.codec().decodeStream(data);
        if (messages.isEmpty()) {
            return; // partial message buffered in the codec accumulator
        }
        var transport = state.transport();
        for (LdapMessage request : messages) {
            for (LdapMessage response : dispatcher.handle(request)) {
                transport.send(ByteBuffer.wrap(LdapCodec.encodeToBytes(response)));
            }
        }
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
            try {
                state.transport().close();
            } catch (Exception e) {
                LOG.debug("Error closing LDAP client state: {}", e.getMessage());
            }
        }
    }

    @Override
    public void onError(DataChannel channel, Throwable cause) {
        LOG.debug("LDAP service client channel error", cause);
        onDisconnect(channel);
    }

    /** Creates (or returns) the per-client state. */
    private ClientState ensureState(DataChannel channel) {
        return clients.computeIfAbsent(channel, ch ->
                new ClientState(new PipelineLdapTransport(ch), new LdapCodec()));
    }

    /**
     * Stops serving: every client transport (and with it the channel)
     * is closed — in-flight requests simply end.
     */
    void stopAll() {
        for (var entry : clients.entrySet()) {
            var state = entry.getValue();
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
}
