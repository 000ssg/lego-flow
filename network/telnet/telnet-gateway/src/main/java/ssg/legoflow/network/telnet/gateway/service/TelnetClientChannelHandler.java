package ssg.legoflow.network.telnet.gateway.service;

import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.DataChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.nio.ByteBuffer;
import java.util.concurrent.CountDownLatch;

/**
 * Pipeline handler for the telnet client service's channel (enforce_dpdf
 * Phase 8): the channel manager drives the channel, this handler feeds
 * the {@code PipelineByteTransport} — and latches the async connect so
 * {@code doConnect} can fail fast on a refused/unreachable server.
 *
 * <p>The service's pipeline carries exactly this one channel (a telnet
 * session is single-channel: application data and protocol events share
 * the connection), so no channel-identity guard is needed.
 *
 * @since 0.2.0
 */
public final class TelnetClientChannelHandler implements ChannelHandler {

    private static final Logger LOG = LoggerFactory.getLogger(TelnetClientChannelHandler.class);

    private final TelnetClientService telnetClientService;
    private volatile CountDownLatch connectLatch;
    private volatile Throwable connectError;

    public TelnetClientChannelHandler(TelnetClientService telnetClientService) {
        this.telnetClientService = telnetClientService;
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
        if (data == null || !data.hasRemaining()) return;
        // The connection is the inbound consumer — fed directly from the
        // read chunk (the pipeline-codec contract; the transport's ring is
        // outbound-only for the responses). The same feed the socket
        // branch's per-client reader thread makes.
        var conn = telnetClientService.getConnection();
        if (conn != null) {
            var arr = new byte[data.remaining()];
            data.get(arr);
            // feed + flush: the parser accumulates data and delivers it
            // only on flush() or an IAC byte (the socket branch's reader
            // loop makes the same pair of calls).
            conn.feed(arr);
            conn.flush();
        }
    }

    @Override
    public void onWrite(DataChannel channel) {
        var transport = telnetClientService.getTransport();
        if (transport != null) {
            transport.onWrite(channel);
        }
    }

    @Override
    public void onDisconnect(DataChannel channel) {
        var transport = telnetClientService.getTransport();
        if (transport != null) {
            // Peer closed: latch EOF so a reader parked in
            // receiveWithTimeout returns -1 instead of burning its full
            // read timeout.
            transport.markEof();
        }
        LOG.debug("Telnet client connection closed");
    }

    @Override
    public void onError(DataChannel channel, Throwable cause) {
        LOG.debug("Telnet client channel error", cause);
        var latch = connectLatch;
        if (latch != null) {
            connectError = cause;
            latch.countDown();
        }
        var ctx = telnetClientService.getServiceContext();
        if (ctx != null) ctx.setAttribute("telnet.client.error", cause);
    }

    public TelnetClientService getTelnetClientService() { return telnetClientService; }
}
