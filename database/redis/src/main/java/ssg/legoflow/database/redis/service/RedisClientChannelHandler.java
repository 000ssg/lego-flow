package ssg.legoflow.database.redis.service;

import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.DataChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.nio.ByteBuffer;
import java.util.concurrent.CountDownLatch;

/**
 * Pipeline handler for the Redis client service's channel (enforce_dpdf
 * Phase 11): the channel manager drives the channel, this handler feeds
 * the {@code PipelineRedisTransport} ring — and latches the async
 * connect so {@code doConnect} can fail fast on a refused/unreachable
 * server.
 *
 * <p>Inbound chunks go into the transport's ring: the protocol core
 * ({@code RedisClient}) reads its replies through the stream view parked
 * in {@code receiveWithTimeout}, the same parked-reader shape the socket
 * branch's blocking read has — only the byte source differs.
 *
 * @since 0.3.0
 */
public final class RedisClientChannelHandler implements ChannelHandler {

    private static final Logger LOG = LoggerFactory.getLogger(RedisClientChannelHandler.class);

    private final RedisClientService redisClientService;
    private volatile CountDownLatch connectLatch;
    private volatile Throwable connectError;

    public RedisClientChannelHandler(RedisClientService redisClientService) {
        this.redisClientService = redisClientService;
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
        var transport = redisClientService.getTransport();
        if (transport != null) {
            transport.onRead(channel, data);
        }
    }

    @Override
    public void onWrite(DataChannel channel) {
        var transport = redisClientService.getTransport();
        if (transport != null) {
            transport.onWrite(channel);
        }
    }

    @Override
    public void onDisconnect(DataChannel channel) {
        var transport = redisClientService.getTransport();
        if (transport != null) {
            // Peer closed: latch EOF so a reader parked in
            // receiveWithTimeout (a command awaiting its reply) returns
            // -1 instead of burning its full read timeout.
            transport.markEof();
        }
        LOG.debug("Redis client connection closed");
    }

    @Override
    public void onError(DataChannel channel, Throwable cause) {
        LOG.debug("Redis client channel error", cause);
        var latch = connectLatch;
        if (latch != null) {
            connectError = cause;
            latch.countDown();
        }
        var ctx = redisClientService.getServiceContext();
        if (ctx != null) ctx.setAttribute("redis.client.error", cause);
    }

    public RedisClientService getRedisClientService() { return redisClientService; }
}
