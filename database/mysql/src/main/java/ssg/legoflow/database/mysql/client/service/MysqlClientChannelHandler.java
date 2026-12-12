package ssg.legoflow.database.mysql.client.service;

import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.DataChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.nio.ByteBuffer;
import java.util.concurrent.CountDownLatch;

/**
 * Pipeline handler for the MySQL client service's channel (enforce_dpdf
 * Phase 9): the channel manager drives the channel, this handler feeds
 * the {@code PipelineMysqlTransport} ring — and latches the async
 * connect so {@code doConnect} can fail fast on a refused/unreachable
 * server.
 *
 * <p>Inbound chunks go into the transport's ring: the protocol core
 * ({@code MysqlConnection}) reads its packets through the stream view
 * parked in {@code receiveWithTimeout}, the same parked-reader shape
 * the socket branch's blocking read has — only the byte source differs.
 *
 * @since 0.3.0
 */
public final class MysqlClientChannelHandler implements ChannelHandler {

    private static final Logger LOG = LoggerFactory.getLogger(MysqlClientChannelHandler.class);

    private final MysqlClientService mysqlClientService;
    private volatile CountDownLatch connectLatch;
    private volatile Throwable connectError;

    public MysqlClientChannelHandler(MysqlClientService mysqlClientService) {
        this.mysqlClientService = mysqlClientService;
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
        var transport = mysqlClientService.getTransport();
        if (transport != null) {
            transport.onRead(channel, data);
        }
    }

    @Override
    public void onWrite(DataChannel channel) {
        var transport = mysqlClientService.getTransport();
        if (transport != null) {
            transport.onWrite(channel);
        }
    }

    @Override
    public void onDisconnect(DataChannel channel) {
        var transport = mysqlClientService.getTransport();
        if (transport != null) {
            // Peer closed: latch EOF so a reader parked in
            // receiveWithTimeout (a query awaiting its reply) returns
            // -1 instead of burning its full read timeout.
            transport.markEof();
        }
        LOG.debug("MySQL client connection closed");
    }

    @Override
    public void onError(DataChannel channel, Throwable cause) {
        LOG.debug("MySQL client channel error", cause);
        var latch = connectLatch;
        if (latch != null) {
            connectError = cause;
            latch.countDown();
        }
        var ctx = mysqlClientService.getServiceContext();
        if (ctx != null) ctx.setAttribute("mysql.client.error", cause);
    }

    public MysqlClientService getMysqlClientService() { return mysqlClientService; }
}
