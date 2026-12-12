package ssg.legoflow.network.syslog.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.DataChannel;
import ssg.legoflow.service.channel.PipelineByteTransport;
import java.nio.ByteBuffer;
import java.util.concurrent.CountDownLatch;
/**
 * Pipeline handler for the syslog sender service's TCP branch: the
 * channel manager drives the channel, this handler feeds the
 * {@link PipelineByteTransport} — and latches the async connect so
 * {@code doConnect} can fail fast on a refused/unreachable peer.
 */
public final class SyslogSenderChannelHandler implements ChannelHandler {

    private static final Logger LOG = LoggerFactory.getLogger(SyslogSenderChannelHandler.class);

    private final SyslogSenderService service;
    private volatile CountDownLatch connectLatch;
    private volatile Throwable connectError;

    public SyslogSenderChannelHandler(SyslogSenderService syslogService) {
        this.service = syslogService;
    }

    void setConnectLatch(CountDownLatch latch) { this.connectLatch = latch; }

    /** The connect failure, if the async connect failed (consumed once). */
    Throwable takeConnectError() {
        var e = connectError;
        connectError = null;
        return e;
    }

    @Override
    public void onConnect(DataChannel channel) {
        var latch = connectLatch;
        if (latch != null) latch.countDown();
    }

    @Override
    public void onRead(DataChannel channel, ByteBuffer data) {
        var pipeline = service.getPipeline();
        if (pipeline != null && data != null && data.hasRemaining()) {
            pipeline.onRead(channel, data);
        }
    }

    @Override
    public void onWrite(DataChannel channel) {
        var pipeline = service.getPipeline();
        if (pipeline != null) {
            pipeline.onWrite(channel);
        }
    }

    @Override
    public void onDisconnect(DataChannel channel) {
        var pipeline = service.getPipeline();
        if (pipeline != null) {
            // Peer closed the connection (normal for a syslog collector at
            // its end of life): latch EOF so a blocked reader would fail
            // fast; the service teardown closes the pipeline.
            pipeline.markEof();
        }
        LOG.debug("Syslog sender connection closed");
    }

    @Override
    public void onError(DataChannel channel, Throwable cause) {
        LOG.debug("Syslog sender channel error", cause);
        if (connectLatch != null) {
            connectError = cause;
            connectLatch.countDown();
        }
        var ctx = service.getServiceContext();
        if (ctx != null) ctx.setAttribute("syslog.sender.error", cause);
    }

    public SyslogSenderService getSyslogService() { return service; }
}
