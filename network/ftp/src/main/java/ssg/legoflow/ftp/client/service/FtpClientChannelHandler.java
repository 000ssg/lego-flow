package ssg.legoflow.ftp.client.service;

import ssg.legoflow.ftp.transport.PipelineFtpTransport;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.DataChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.nio.ByteBuffer;
import java.util.concurrent.CountDownLatch;

/**
 * Pipeline handler for the FTP client service's control channel: the
 * channel manager drives the channel, this handler feeds the
 * {@link PipelineFtpTransport} — and latches the async connect so
 * {@code doConnect} can fail fast on a refused/unreachable server.
 *
 * <p><b>Channel-identity discipline (enforce_dpdf Phase 4):</b> the
 * client service's pipeline carries the control channel <i>and</i> every
 * per-transfer data channel (the dual-channel mapping — data channels
 * are auxiliaries). The pipeline dispatches every event to every
 * handler, so this handler acts only on its bound control channel; data
 * channels are the {@code FtpServiceDataHandler}'s alone. Without the
 * guard, a data channel's bytes (e.g. LIST output) would be fed into the
 * <i>control</i> transport's ring and poison the reply stream.
 *
 * @since 0.1.0
 */
public final class FtpClientChannelHandler implements ChannelHandler {

    private static final Logger LOG = LoggerFactory.getLogger(FtpClientChannelHandler.class);

    private final FtpClientService ftpService;
    private volatile CountDownLatch connectLatch;
    private volatile Throwable connectError;
    /** The one channel this handler serves — every other channel on the pipeline is a data channel. */
    private volatile DataChannel controlChannel;

    public FtpClientChannelHandler(FtpClientService ftpService) { this.ftpService = ftpService; }

    void setConnectLatch(CountDownLatch latch) { this.connectLatch = latch; }

    /** Binds the handler to the service's control channel (before registration). */
    void setControlChannel(DataChannel channel) { this.controlChannel = channel; }

    /** The connect failure, if the async connect failed (consumed once). */
    Throwable takeConnectError() {
        var e = connectError;
        connectError = null;
        return e;
    }

    private boolean isControlChannel(DataChannel channel) {
        var c = controlChannel;
        return c != null && channel == c;
    }

    @Override
    public void onConnect(DataChannel channel) {
        if (!isControlChannel(channel)) return;
        var latch = connectLatch;
        if (latch != null) latch.countDown();
    }

    @Override
    public void onRead(DataChannel channel, ByteBuffer data) {
        if (!isControlChannel(channel)) return;
        var transport = ftpService.getControlTransport();
        if (transport != null && data != null && data.hasRemaining()) {
            transport.onRead(channel, data);
        }
    }

    @Override
    public void onWrite(DataChannel channel) {
        if (!isControlChannel(channel)) return;
        var transport = ftpService.getControlTransport();
        if (transport != null) {
            transport.onWrite(channel);
        }
    }

    @Override
    public void onDisconnect(DataChannel channel) {
        if (!isControlChannel(channel)) return;
        var transport = ftpService.getControlTransport();
        if (transport != null) {
            // Peer closed the control connection: latch EOF so a reader
            // parked on a reply (FtpProtocolCodec.readReply) returns -1
            // instead of burning its read timeout.
            transport.markEof();
        }
        LOG.debug("FTP client control connection closed");
    }

    @Override
    public void onError(DataChannel channel, Throwable cause) {
        if (!isControlChannel(channel)) return;
        LOG.debug("FTP client channel error", cause);
        var latch = connectLatch;
        if (latch != null) {
            connectError = cause;
            latch.countDown();
        }
        var ctx = ftpService.getServiceContext();
        if (ctx != null) ctx.setAttribute("ftp.client.error", cause);
    }

    public FtpClientService getFtpService() { return ftpService; }
}
