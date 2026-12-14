package ssg.legoflow.ssh.service;

import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.DataChannel;
import java.nio.ByteBuffer;
/**
 * Channel handler that bridges the service framework's {@link DataChannel} with
 * the SSH protocol layer ({@link SshService}).
 *
 * <p>This handler is added to a {@link ssg.legoflow.service.channel.ChannelPipeline}
 * and routes:
 * <ul>
 *   <li>Read events: Data from the channel is forwarded to the SshService for processing</li>
 *   <li>Write events: Outbound data is sent through the SSH transport</li>
 *   <li>Connect/Disconnect: Lifecycle management of the SSH connection</li>
 * </ul>
 *
 * <p>Usage within a pipeline:
 * <pre>{@code
 * SshService ssh = SshService.builder("server", 22)
 *     .username("admin")
 *     .password("secret")
 *     .build();
 *
 * ChannelHandler handler = ssh.createChannelHandler();
 * pipeline.addLast(handler);
 * }</pre>
 *
 * @since 0.1.0
 */
public final class SshChannelHandler implements ChannelHandler {

    private static final int DEFAULT_BUFFER_SIZE = 8192;

    private final SshService sshService;
    private volatile ByteBuffer inboundBuffer;
    private volatile boolean initialized;
    private volatile java.util.concurrent.CountDownLatch connectLatch;

    /**
     * Creates a new handler for the given SSH service.
     *
     * @param sshService the SSH service to route data through
     */
    public SshChannelHandler(SshService sshService) {
        this.sshService = sshService;
        this.inboundBuffer = ByteBuffer.allocate(DEFAULT_BUFFER_SIZE);
    }

    /** Sets the latch completed when the TCP connect finishes. */
    void setConnectLatch(java.util.concurrent.CountDownLatch latch) {
        this.connectLatch = latch;
    }

    @Override
    public void onRead(DataChannel channel, ByteBuffer data) {
        if (data == null || !data.hasRemaining()) return;

        // DP/DF/service branch: the pipeline ring buffer feeds the protocol
        // thread's stream view.
        var pipeline = sshService.getPipeline();
        if (pipeline != null) {
            pipeline.onRead(channel, data);
            return;
        }
        try {
            // Feed inbound data to the SSH service
            sshService.consume(sshService.getServiceContext(), data);
        } catch (Exception e) {
            onError(channel, e);
        }
    }

    @Override
    public void onWrite(DataChannel channel) {
        if (!initialized) return;

        var pipeline = sshService.getPipeline();
        if (pipeline != null) {
            // Outbound bytes are flushed by the selector thread
            pipeline.onWrite(channel);
        }
        // The SSH service sends through its transport; this callback
        // signals that the channel is writable.
    }

    @Override
    public void onConnect(DataChannel channel) {
        if (!initialized) {
            initialized = true;
            if (connectLatch != null) {
                connectLatch.countDown();
            }
        }
    }

    @Override
    public void onDisconnect(DataChannel channel) {
        try {
            if (sshService.isConnected()) {
                sshService.disconnect(sshService.getServiceContext());
            }
            initialized = false;
            
            // Clear buffers
            inboundBuffer.clear();
        } catch (Exception e) {
            onError(channel, e);
        }
    }

    @Override
    public void onError(DataChannel channel, Throwable cause) {
        // Log the error through the SSH service context if available
        var ctx = sshService.getServiceContext();
        if (ctx != null) {
            ctx.setAttribute("ssh.error", cause);
        }
    }

    /**
     * Returns the associated SSH service.
     */
    public SshService getSshService() {
        return sshService;
    }

    /**
     * Sends data through the SSH connection via this handler.
     *
     * @param channel the data channel
     * @param data the data to send
     */
    public void sendData(DataChannel channel, ByteBuffer data) {
        if (sshService.isConnected()) {
            sshService.submit(sshService.getServiceContext(), data);
        }
    }
}
