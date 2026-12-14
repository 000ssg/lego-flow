package ssg.legoflow.ssh.client.service;

import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.DataChannel;
import ssg.legoflow.service.channel.PipelineByteTransport;
import java.nio.ByteBuffer;
import java.util.concurrent.CountDownLatch;

/**
 * Channel handler for the SSH client service (DP/DF/service branch).
 *
 * <p>Feeds the selector-driven pipeline transport: read events land in the
 * ring buffer the protocol thread consumes through its stream view, write
 * events flush the outbound queue on the selector thread.
 *
 * @since 0.3.0
 */
public final class SshClientChannelHandler implements ChannelHandler {

    private final SshClientService sshService;
    private final PipelineByteTransport transport;
    private volatile CountDownLatch connectLatch;

    public SshClientChannelHandler(SshClientService sshService, PipelineByteTransport transport) {
        this.sshService = sshService;
        this.transport = transport;
    }

    void setConnectLatch(CountDownLatch latch) { this.connectLatch = latch; }

    @Override
    public void onConnect(DataChannel channel) {
        if (connectLatch != null) {
            connectLatch.countDown();
        }
    }

    @Override
    public void onRead(DataChannel channel, ByteBuffer data) {
        if (data == null || !data.hasRemaining()) return;
        transport.onRead(channel, data);
    }

    @Override
    public void onWrite(DataChannel channel) {
        transport.onWrite(channel);
    }

    @Override
    public void onDisconnect(DataChannel channel) {
        try { transport.close(); } catch (Exception ignored) {}
        try {
            if (sshService.isConnected()) {
                sshService.disconnect(sshService.getServiceContext());
            }
        } catch (Exception e) {
            onError(channel, e);
        }
    }

    @Override
    public void onError(DataChannel channel, Throwable cause) {
        var ctx = sshService.getServiceContext();
        if (ctx != null) ctx.setAttribute("ssh.client.error", cause);
    }

    public SshClientService getSshService() { return sshService; }
}
