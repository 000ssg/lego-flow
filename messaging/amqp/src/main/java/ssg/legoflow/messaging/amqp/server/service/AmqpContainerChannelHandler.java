package ssg.legoflow.messaging.amqp.server.service;

import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.DataChannel;
import ssg.legoflow.service.channel.TcpDataChannel;
import ssg.legoflow.messaging.amqp.transport.PipelineTransport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.nio.ByteBuffer;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Channel handler for AMQP container connections.
 *
 * <p>Manages the transport layer and delegates protocol handling to
 * {@link ssg.legoflow.messaging.amqp.container.AmqpContainer}.
 *
 * @since 0.1.0
 */
public final class AmqpContainerChannelHandler implements ChannelHandler {

    private static final Logger LOG = LoggerFactory.getLogger(AmqpContainerChannelHandler.class);

    private final AmqpContainerService service;
    private final ConcurrentHashMap<DataChannel, PipelineTransport> transportByChannel = new ConcurrentHashMap<>();

    public AmqpContainerChannelHandler(AmqpContainerService service) {
        this.service = service;
    }

    @Override
    public void onConnect(DataChannel channel) {
        LOG.debug("Client channel accepted by container");
        if (channel instanceof TcpDataChannel) {
            // D-16: the first read can dispatch ahead of onConnect — create
            // the transport idempotently so whichever event wins, it exists
            // exactly once.
            var transport = transportByChannel.computeIfAbsent(channel, PipelineTransport::new);
            try {
                // handleConnection() spawns a virtual thread — does NOT block here.
                // If it throws (e.g. null container), clean up immediately.
                if (service.getContainer() != null) {
                    service.getContainer().handleConnection(transport);
                } else {
                    LOG.error("Container not initialized for service: {}", service.getDescriptor().name());
                    transportByChannel.remove(channel);
                    transport.close();
                    try { channel.close(); } catch (Exception ignored) {}
                }
            } catch (Exception e) {
                LOG.error("Failed to handle connection: {}", e.getMessage(), e);
                transportByChannel.remove(channel);
                transport.close();
                try { channel.close(); } catch (Exception ignored) {}
            }
        }
    }

    @Override
    public void onRead(DataChannel channel, ByteBuffer data) {
        // D-16: the first read can dispatch ahead of onConnect — the bytes
        // must be BUFFERED, not dropped; create the transport idempotently.
        transportByChannel.computeIfAbsent(channel, PipelineTransport::new)
                .onRead(channel, data);
    }

    @Override
    public void onWrite(DataChannel channel) {
        var transport = transportByChannel.get(channel);
        if (transport != null) {
            transport.onWrite(channel);
        }
    }

    @Override
    public void onDisconnect(DataChannel channel) {
        var transport = transportByChannel.remove(channel);
        if (transport != null) {
            transport.close();
        }
        LOG.debug("Client channel disconnected from container");
    }

    @Override
    public void onError(DataChannel channel, Throwable cause) {
        LOG.warn("Client channel error in container", cause);
        onDisconnect(channel);
    }
}
