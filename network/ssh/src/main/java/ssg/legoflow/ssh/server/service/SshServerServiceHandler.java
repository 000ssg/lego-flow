package ssg.legoflow.ssh.server.service;

import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.ByteTransportStreamAdapter;
import ssg.legoflow.service.channel.DataChannel;
import ssg.legoflow.service.channel.PipelineByteTransport;
import ssg.legoflow.service.channel.TcpDataChannel;
import ssg.legoflow.ssh.transport.SshTransport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.nio.ByteBuffer;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Channel handler for the SSH server service (DP/DF/service branch).
 *
 * <p>One pipeline transport per accepted channel. On connect the transport
 * is exposed to the protocol core as a stream view and handed to
 * {@code SshServer.handleExternalConnection}; read/write events move bytes
 * between the selector-driven channel and the ring buffer the protocol
 * thread consumes; disconnect closes the transport.
 *
 * @since 0.3.0
 */
public final class SshServerServiceHandler implements ChannelHandler {

    private static final Logger LOG = LoggerFactory.getLogger(SshServerServiceHandler.class);
    private static final long READ_TIMEOUT_MS = 10000;

    private final SshServerService service;
    private final ConcurrentHashMap<DataChannel, PipelineByteTransport> transportByChannel =
            new ConcurrentHashMap<>();

    public SshServerServiceHandler(SshServerService service) {
        this.service = service;
    }

    /** Returns the service this handler belongs to. */
    public SshServerService getService() { return service; }

    @Override
    public void onConnect(DataChannel channel) {
        if (!(channel instanceof TcpDataChannel)) {
            return;
        }
        // D-16: the first read can dispatch ahead of onConnect (the accept
        // path wakes the selector before fireConnect) — create the
        // transport idempotently so whichever event wins, it exists
        // exactly once.
        var pipeline = transportByChannel.computeIfAbsent(channel, PipelineByteTransport::new);
        try {
            var streams = new ByteTransportStreamAdapter(pipeline, READ_TIMEOUT_MS);
            var transport = new SshTransport(
                    streams.getInputStream(), streams.getOutputStream(), streams, true);
            service.getServer().handleExternalConnection(
                    transport, service.nextConnectionId());
        } catch (Exception e) {
            LOG.error("Failed to handle SSH connection: {}", e.getMessage(), e);
            transportByChannel.remove(channel);
            pipeline.close();
            try { channel.close(); } catch (Exception ignored) {}
        }
    }

    @Override
    public void onRead(DataChannel channel, ByteBuffer data) {
        if (data == null || !data.hasRemaining()) return;
        // D-16: the first read can dispatch ahead of onConnect — the bytes
        // must be BUFFERED, not dropped; create the transport idempotently.
        transportByChannel.computeIfAbsent(channel, PipelineByteTransport::new)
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
    }

    @Override
    public void onError(DataChannel channel, Throwable cause) {
        LOG.debug("SSH server channel error: {}", cause.getMessage());
        var transport = transportByChannel.remove(channel);
        if (transport != null) {
            transport.close();
        }
        var ctx = service.getServiceContext();
        if (ctx != null) {
            ctx.setAttribute("ssh.server.error", cause);
        }
    }
}
