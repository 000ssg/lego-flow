package ssg.legoflow.network.modbus.server;

import ssg.legoflow.network.modbus.protocol.MbapHeader;
import ssg.legoflow.network.modbus.protocol.ModbusCodec;
import ssg.legoflow.network.modbus.protocol.ModbusFrame;
import ssg.legoflow.network.modbus.protocol.ModbusFrameAccumulator;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.DataChannel;
import ssg.legoflow.service.channel.PipelineByteTransport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-client handler for the service-branch Modbus server (enforce_dpdf
 * Phase 7).
 *
 * <p>Every accepted channel gets its own state — created <b>idempotently</b>
 * through {@code computeIfAbsent} from BOTH {@code onConnect} and the
 * first {@code onRead} (WIP.md D-16: the manager's accept path is not
 * ordered with the first read): a per-connection {@link PipelineByteTransport}
 * and a {@link ModbusFrameAccumulator}.
 *
 * <p>Processing is event-driven on the selector thread — no per-client
 * reader loop: {@code onRead} hands the fresh chunk to the frame
 * accumulator (the same instance pattern the service module's pipeline
 * codecs use; the transport's ring is outbound-only for the responses),
 * dispatches every complete frame through the shared {@link
 * RequestHandler} (the identical mapping the socket branch runs), and
 * sends the encoded responses over the client's transport — the selector
 * drains them in {@code onWrite}. A malformed frame ends the client
 * connection, parity with the socket branch's decode-error-ends-loop.
 *
 * @since 0.3.0
 */
public final class ModbusServerChannelHandler implements ChannelHandler {

    private static final Logger LOG = LoggerFactory.getLogger(ModbusServerChannelHandler.class);

    private record ClientState(PipelineByteTransport transport, ModbusFrameAccumulator accumulator) {}

    private final RequestHandler handler;
    private final Map<DataChannel, ClientState> clients = new ConcurrentHashMap<>();

    public ModbusServerChannelHandler(RequestHandler handler) {
        this.handler = handler;
    }

    @Override
    public void onConnect(DataChannel channel) {
        ensureState(channel); // D-16: create per-client state idempotently
    }

    @Override
    public void onRead(DataChannel channel, ByteBuffer data) {
        if (data == null || !data.hasRemaining()) return;
        // D-16: the first read can dispatch ahead of onConnect — create
        // the state here too. The accumulator is the inbound consumer
        // (fed directly from the read chunk — exactly the
        // service-module pipeline-codec contract); the transport's ring
        // is not used for inbound and would just accumulate.
        var state = ensureState(channel);
        var frames = state.accumulator().feed(data);
        var transport = state.transport();
        for (ModbusFrame request : frames) {
            // RequestHandler.handle is total (it converts errors to
            // exception PDUs) — the identical bare call the socket branch
            // runs in its per-connection loop.
            byte[] responsePdu = handler.handle(request.pdu());
            var responseHeader = MbapHeader.request(
                    request.header().transactionId(),
                    request.header().unitId(),
                    responsePdu.length);
            transport.send(ByteBuffer.wrap(ModbusCodec.encode(new ModbusFrame(responseHeader, responsePdu))));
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
                LOG.debug("Error closing Modbus client state: {}", e.getMessage());
            }
        }
    }

    @Override
    public void onError(DataChannel channel, Throwable cause) {
        // Includes a malformed frame (ModbusException from the accumulator):
        // the socket branch ends the connection on a decode error.
        LOG.debug("Modbus service client channel error", cause);
        onDisconnect(channel);
    }

    /** Creates (or returns) the per-client state. */
    private ClientState ensureState(DataChannel channel) {
        return clients.computeIfAbsent(channel, ch ->
                new ClientState(new PipelineByteTransport(ch), new ModbusFrameAccumulator()));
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
