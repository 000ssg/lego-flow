package ssg.legoflow.ftp.service;

import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.DataChannel;
import ssg.legoflow.service.channel.PipelineByteTransport;
import ssg.legoflow.service.channel.TcpDataChannel;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.function.Consumer;

/**
 * Shared pipeline handler for FTP <b>data</b> channels (enforce_dpdf
 * Phase 4.6).
 *
 * <p>FTP is a dual-channel protocol: the control channel rides the
 * service's primary slot, each transfer opens a short-lived <b>auxiliary</b>
 * channel (passive: a listener the peer connects to; active: a connection
 * the owner makes). All data channels share the owner service's pipeline,
 * so this handler routes every event by channel identity — the same
 * per-client-map discipline as the control path (WIP.md D-16).
 *
 * <ul>
 *   <li><b>Connect side</b> (passive client, active server): the
 *       {@link Bridge} is registered with the channel before the async
 *       connect starts; {@code onConnect} releases the bridge's open latch
 *       so {@code ServiceDataConnection.open()} can fail fast on a refused
 *       peer (a failed connect fires {@code onDisconnect} instead, which
 *       latches EOF on the transport and releases the same latch).</li>
 *   <li><b>Listener side</b> (passive server, active client): the listener
 *       is registered before the peer may connect; the accepted socket
 *       inherits the listener's local address:port, so the first
 *       {@code onConnect} is routed back to its listening connection by
 *       the bound port. The accepted channel's bridge (its transport) is
 *       installed by the connection's accept callback before the latch
 *       releases, so the first {@code onRead} finds it.</li>
 * </ul>
 *
 * <p>{@code onRead}/{@code onWrite} feed the per-connection
 * {@link PipelineByteTransport} whose stream view carries the transfer;
 * {@code onDisconnect} latches EOF so a reader parked on the data stream
 * returns -1 instead of burning its timeout.
 *
 * @since 0.3.0
 */
public final class FtpServiceDataHandler implements ChannelHandler {

    /** A data channel and its transport; {@code openLatch} is released on connect/accept. */
    public record Bridge(PipelineByteTransport transport, CountDownLatch openLatch) {}

    /** A listener waiting for its first accepted client. */
    public record AcceptPending(CountDownLatch latch, Consumer<DataChannel> onAccept) {}

    /** Established data channels — connect side at registration, listener side after accept. */
    private final Map<DataChannel, Bridge> bridges = new ConcurrentHashMap<>();
    /** Listener bound port → pending accept (the accepted channel is routed back by its local port). */
    private final Map<Integer, AcceptPending> pendingByPort = new ConcurrentHashMap<>();

    /** Registers a connect-side channel with its transport and open latch. */
    void registerConnectChannel(DataChannel channel, PipelineByteTransport transport, CountDownLatch latch) {
        bridges.put(channel, new Bridge(transport, latch));
    }

    /** Registers a listener-side pending accept, keyed by the listener's bound port. */
    void registerListener(int boundPort, CountDownLatch latch, Consumer<DataChannel> onAccept) {
        pendingByPort.put(boundPort, new AcceptPending(latch, onAccept));
    }

    /** Installs the accepted channel's bridge (called from the accept callback). */
    void registerAccepted(DataChannel channel, PipelineByteTransport transport) {
        bridges.put(channel, new Bridge(transport, null));
    }

    void removeBridge(DataChannel channel) { bridges.remove(channel); }

    void removeListener(int boundPort) { pendingByPort.remove(boundPort); }

    /**
     * Whether {@code channel} is a data channel owned by this handler —
     * the channel-identity classifier the <i>control</i>-side handler on
     * the same pipeline uses to skip data channels (the pipeline fires
     * every event at every handler; without the skip, a data channel
     * would get a second, bogus control state).
     *
     * <p>Owned = a bridge is installed (connect side, or accepted client
     * after {@code onConnect}), OR the channel is an accepted client
     * whose {@code onConnect} has not run yet — identified by its local
     * port matching a listener with a pending accept (the accepted
     * socket inherits the listener's bound port).
     */
    public boolean isDataChannel(DataChannel channel) {
        if (bridges.containsKey(channel)) return true;
        if (channel instanceof TcpDataChannel tcp) {
            try {
                var addr = (InetSocketAddress) tcp.getSocketChannel().getLocalAddress();
                if (addr != null) return pendingByPort.containsKey(addr.getPort());
            } catch (IOException ignored) {
                // Channel gone — not classifiable, treat as not-owned.
            }
        }
        return false;
    }

    @Override
    public void onConnect(DataChannel channel) {
        var bridge = bridges.get(channel);
        if (bridge != null) {
            if (bridge.openLatch() != null) {
                bridge.openLatch().countDown();
            }
            return;
        }
        // Accepted data client: the accepted socket inherits the listener's
        // local address:port, so route back to the listening connection by port.
        if (channel instanceof TcpDataChannel tcp) {
            try {
                var addr = (InetSocketAddress) tcp.getSocketChannel().getLocalAddress();
                if (addr != null) {
                    var pending = pendingByPort.remove(addr.getPort());
                    if (pending != null) {
                        pending.onAccept().accept(channel);
                        pending.latch().countDown();
                    }
                }
            } catch (IOException e) {
                // The channel died between accept and fireConnect — the
                // owner's open() will time out or find it closed.
            }
        }
    }

    @Override
    public void onRead(DataChannel channel, ByteBuffer data) {
        var bridge = bridges.get(channel);
        if (bridge != null && data != null && data.hasRemaining()) {
            bridge.transport().onRead(channel, data);
        }
    }

    @Override
    public void onWrite(DataChannel channel) {
        var bridge = bridges.get(channel);
        if (bridge != null) {
            bridge.transport().onWrite(channel);
        }
    }

    @Override
    public void onDisconnect(DataChannel channel) {
        var bridge = bridges.remove(channel);
        if (bridge != null) {
            // Peer closed (or the connect failed): latch EOF so a reader
            // parked on the data stream fails fast; release a pending open.
            bridge.transport().markEof();
            if (bridge.openLatch() != null) {
                bridge.openLatch().countDown();
            }
        }
    }

    @Override
    public void onError(DataChannel channel, Throwable cause) {
        var bridge = bridges.get(channel);
        if (bridge != null) {
            bridge.transport().markEof();
            if (bridge.openLatch() != null) {
                bridge.openLatch().countDown();
            }
        }
    }
}
