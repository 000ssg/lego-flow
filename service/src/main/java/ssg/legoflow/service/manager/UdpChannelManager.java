package ssg.legoflow.service.manager;

import ssg.legoflow.service.Service;
import ssg.legoflow.service.ServiceContext;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.ChannelPipeline;
import ssg.legoflow.service.channel.DataChannel;
import ssg.legoflow.service.channel.DatagramHandler;
import ssg.legoflow.service.channel.DatagramPacketInfo;
import ssg.legoflow.service.channel.UdpDataChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.net.SocketAddress;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SelectionKey;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
/**
 * A UDP-aware channel manager that extends {@link SelectableChannelManager} with
 * datagram-specific registration, binding, and event dispatching.
 *
 * <p>When the NIO selector signals an {@code OP_READ} event on a registered
 * {@link UdpDataChannel}, {@link SelectableChannelManager#processUdpRead} drains
 * every queued datagram (including sender address) and dispatches each to the
 * {@link DatagramHandler} instances in the associated pipeline via
 * {@link DatagramHandler#onDatagram}. This subclass routes that dispatch
 * through its own {@code datagramPool} of virtual threads.
 *
 * @since 0.1.0
 */
public class UdpChannelManager extends SelectableChannelManager {

    private static final Logger LOG = LoggerFactory.getLogger(UdpChannelManager.class);

    private final ExecutorService datagramPool;

    /**
     * Creates a new {@code UdpChannelManager} with the given service context.
     *
     * @param context the service context for the manager
     * @throws NullPointerException if {@code context} is {@code null}
     * @since 0.1.0
     */
    public UdpChannelManager(ServiceContext context) {
        super(context);
        this.datagramPool = Executors.newVirtualThreadPerTaskExecutor();
    }

    /**
     * Creates a new {@code UdpChannelManager} with custom buffer size and select timeout.
     *
     * @param context        the service context for the manager
     * @param bufferSize     the buffer size for read operations
     * @param selectTimeoutMs the selector timeout in milliseconds
     * @throws NullPointerException if {@code context} is {@code null}
     * @since 0.1.0
     */
    public UdpChannelManager(ServiceContext context, int bufferSize, long selectTimeoutMs) {
        super(context, bufferSize, selectTimeoutMs);
        this.datagramPool = Executors.newVirtualThreadPerTaskExecutor();
    }

    /**
     * Registers a UDP data channel for the given service.
     *
     * <p>Registers the channel with the parent manager and configures the
     * selection key attachment for UDP-aware dispatching.
     *
     * @param service the service to associate the channel with
     * @param channel the UDP data channel to register
     * @throws NullPointerException if {@code service} or {@code channel} is {@code null}
     * @since 0.1.0
     */
    public void registerUdpChannel(Service<?, ?> service, UdpDataChannel channel) {
        Objects.requireNonNull(service, "service must not be null");
        Objects.requireNonNull(channel, "channel must not be null");
        registerChannel(service, channel);

        var pipeline = getChannelPipeline(service);
        var key = channel.getSelectionKey();
        if (key != null && key.isValid()) {
            // UDP channels carry no TCP stream data — tcpBuf is unused (size 0).
            key.attach(new ChannelRegistration(channel, pipeline, 0));
        }
        LOG.debug("Registered UDP channel for service: {}", service.getDescriptor().name());
    }

    /**
     * Creates, binds, and registers a new UDP data channel for the given service.
     *
     * <p>Opens a new {@link DatagramChannel}, wraps it in a {@link UdpDataChannel},
     * binds it to the specified address, and registers it with this manager.
     *
     * @param service the service to associate the channel with
     * @param address the local address to bind to
     * @return the created and registered {@link UdpDataChannel}
     * @throws IOException          if channel creation, binding, or registration fails
     * @throws NullPointerException if {@code service} or {@code address} is {@code null}
     * @since 0.1.0
     */
    public UdpDataChannel bindAndRegister(Service<?, ?> service, SocketAddress address) throws IOException {
        Objects.requireNonNull(service, "service must not be null");
        Objects.requireNonNull(address, "address must not be null");

        var datagramChannel = DatagramChannel.open();
        var udpChannel = new UdpDataChannel(datagramChannel, getSelector());
        udpChannel.bind(address);
        registerUdpChannel(service, udpChannel);

        LOG.info("Bound and registered UDP channel for service {} on {}", service.getDescriptor().name(), address);
        return udpChannel;
    }

    /**
     * Dispatches a datagram received on the given UDP channel to the pipeline handlers.
     *
     * <p>{@link DatagramHandler} instances receive the
     * {@link DatagramHandler#onDatagram(ssg.legoflow.service.channel.DataChannel, DatagramPacketInfo)}
     * callback. Other {@link ChannelHandler} instances receive
     * {@link ChannelHandler#onRead} with the datagram data.
     *
     * <p>Dispatching is performed on a virtual thread. This is the manual
     * (non-event-loop) dispatch entry point; the selector event loop
     * delivers datagrams inline through {@link #processUdpRead} to keep the
     * per-channel stream FIFO.
     *
     * @param channel  the UDP channel that received the datagram
     * @param pipeline the pipeline to dispatch through
     * @param packet   the received datagram packet info
     * @since 0.1.0
     */
    public void dispatchDatagram(UdpDataChannel channel, ChannelPipeline pipeline, DatagramPacketInfo packet) {
        datagramPool.submit(() -> {
            for (var handler : pipeline.getHandlers()) {
                try {
                    if (handler instanceof DatagramHandler dh) {
                        dh.onDatagram(channel, packet);
                    } else {
                        handler.onRead(channel, packet.data());
                    }
                } catch (Exception e) {
                    LOG.error("Handler {} threw on datagram", handler.getClass().getSimpleName(), e);
                    pipeline.fireError(channel, e);
                    return;
                }
            }
        });
    }

    /**
     * Event-loop datagram dispatch: drains every queued datagram on the
     * channel on the {@link #datagramPool} (instead of the parent's
     * processing pool), keeping pool ownership aligned with this manager's
     * {@link #close()}. Same FIFO discipline as the parent: the drain runs
     * under the channel monitor and delivery is inline within one task
     * (re-queueing a dispatch task per packet would let deliveries
     * interleave and reorder the stream).
     *
     * @param key      the selection key that fired
     * @param channel  the datagram channel
     * @param pipeline the channel's handler pipeline
     * @since 0.1.0
     */
    @Override
    protected void processUdpRead(SelectionKey key, DataChannel channel, ChannelPipeline pipeline) {
        if (!(channel instanceof UdpDataChannel udp)) return;
        datagramPool.submit(() -> {
            synchronized (channel) {
                try {
                    while (key.isValid()) {
                        var packet = udp.receiveDatagram();
                        if (packet == null) return;
                        for (var handler : pipeline.getHandlers()) {
                            if (handler instanceof DatagramHandler dh) {
                                dh.onDatagram(udp, packet);
                            } else {
                                handler.onRead(udp, packet.data());
                            }
                        }
                    }
                } catch (Exception e) {
                    LOG.error("Error receiving datagram", e);
                    pipeline.fireError(udp, e);
                }
            }
        });
    }

    /**
     * Processes a readable UDP channel by receiving ONE datagram and
     * dispatching it on a virtual thread.
     *
     * <p>For direct (non-event-loop) use — e.g. tests that drive dispatch
     * manually. In the selector event loop, datagrams are dispatched
     * automatically via {@link #processUdpRead} (which drains the whole
     * queue, preserving order).
     *
     * @param channel  the UDP channel to process
     * @param pipeline the associated pipeline
     * @since 0.1.0
     */
    public void processUdpReadable(UdpDataChannel channel, ChannelPipeline pipeline) {
        datagramPool.submit(() -> {
            try {
                var packet = channel.receiveDatagram();
                if (packet != null) {
                    dispatchDatagram(channel, pipeline, packet);
                }
            } catch (Exception e) {
                LOG.error("Error receiving datagram", e);
                pipeline.fireError(channel, e);
            }
        });
    }

    /**
     * Closes this manager, shutting down the datagram processing pool.
     *
     * @since 0.1.0
     */
    @Override
    public void close() {
        datagramPool.close();
        super.close();
    }
}
