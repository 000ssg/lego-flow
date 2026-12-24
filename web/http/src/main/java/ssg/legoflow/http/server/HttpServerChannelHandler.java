package ssg.legoflow.http.server;

import ssg.legoflow.http.core.HttpExchangeCore;
import ssg.legoflow.http.core.HttpProtocolCodec;
import ssg.legoflow.http.transport.PipelineHttpTransport;
import ssg.legoflow.service.channel.ByteTransportStreamAdapter;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.DataChannel;
import ssg.legoflow.service.channel.TcpDataChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Channel handler for the HTTP server service (DP/DF/service branch).
 *
 * <p>One {@link PipelineHttpTransport} per accepted channel, exposed to
 * the branch-neutral {@link HttpExchangeCore#serveExchange} through a
 * {@link ByteTransportStreamAdapter} stream view — the same per-
 * connection logic the socket branch's {@code HttpServerHost} runs over
 * raw socket streams (the D-14 "both branches, one core" shape). The
 * transport is created idempotently ({@code computeIfAbsent}) from BOTH
 * {@code onConnect} and the first {@code onRead} — the manager's accept
 * path is not ordered with the first read (WIP.md D-16): the accept
 * registers the channel and wakes the selector BEFORE
 * {@code fireConnect} runs, so a fast client's request can be read (and
 * must be buffered) before {@code onConnect} has created the transport.
 *
 * <p>The exchange runs on a virtual thread per connection (the
 * sync-primary design: the blocking stream reads park the caller in the
 * transport's ring while the selector thread feeds it), mirroring the
 * socket branch's one virtual thread per connection.
 *
 * <p>Teardown is the D-12 flush-before-close shape: the exchange's
 * finally drains the response into the wire (while the map entry still
 * exists so the selector can resolve the transport), removes the entry,
 * closes the transport, and closes the accepted socket deterministically
 * — one request per connection ends with the server closing.
 * {@code onDisconnect}/{@code onError} close the transport and the
 * accepted channel as the backstop for connections whose exchange never
 * completed.
 *
 * @since 0.3.0
 */
public final class HttpServerChannelHandler implements ChannelHandler {

    private static final Logger LOG = LoggerFactory.getLogger(HttpServerChannelHandler.class);

    /** Initial inbound ring of the per-connection transport (the default
     *  is 64 KB). Inbound is the request — the common case is a few KB
     *  of headers, the ring grows on demand for a large body, so the
     *  8 KB start only removes the 64 KB pre-allocation multiplied by
     *  the number of accepted connections (the DNS one-shot OOM shape,
     *  run 136373492986). */
    private static final int RING_INITIAL = 8192;

    private final HttpServerService service;
    private final HttpProtocolCodec codec = new HttpProtocolCodec();
    private final ConcurrentHashMap<DataChannel, PipelineHttpTransport> transportByChannel =
            new ConcurrentHashMap<>();
    private final AtomicInteger exchangeIds = new AtomicInteger(0);

    public HttpServerChannelHandler(HttpServerService service) {
        this.service = service;
    }

    /** Returns the service this handler belongs to. */
    public HttpServerService getService() { return service; }

    @Override
    public void onConnect(DataChannel channel) {
        if (!(channel instanceof TcpDataChannel)) {
            return;
        }
        // D-16: the first read can dispatch ahead of onConnect (the accept
        // path wakes the selector before fireConnect) — create the transport
        // idempotently so whichever event wins, it exists exactly once.
        var pipeline = transportByChannel.computeIfAbsent(
                channel, c -> new PipelineHttpTransport(c, RING_INITIAL));
        // Runs on a virtual thread — the exchange's blocking reads park
        // the caller in the ring while the selector feeds it, mirroring
        // the socket branch's one virtual thread per connection.
        Thread.ofVirtual().name("http-server-exchange-" + exchangeIds.incrementAndGet()).start(() -> {
            try {
                var streams = new ByteTransportStreamAdapter(
                        pipeline, service.readTimeoutMs());
                var response = HttpExchangeCore.serveExchange(
                        streams.getInputStream(), streams.getOutputStream(),
                        service.getRequestHandler(), codec);
                if (response != null) {
                    service.countRequest();
                }
            } catch (Exception e) {
                LOG.debug("Error handling HTTP connection: {}", e.getMessage());
            } finally {
                // D-12: the exchange wrote its response into the pipeline's
                // outbound queue, which the selector thread flushes
                // asynchronously (fireWrite → onWrite → the map lookup
                // below), and close() clears that queue. So: drain first —
                // while the map entry still exists so the selector can find
                // the transport — then remove and close; the close sends
                // the FIN after the data (one request per connection ends
                // with the server closing).
                if (!pipeline.flush(service.readTimeoutMs(), TimeUnit.MILLISECONDS)) {
                    LOG.warn("HTTP response not fully flushed before close — peer may have vanished");
                }
                transportByChannel.remove(channel);
                pipeline.close();
                closeAcceptedChannel(channel);
            }
        });
    }

    @Override
    public void onRead(DataChannel channel, ByteBuffer data) {
        if (data == null || !data.hasRemaining()) return;
        // D-16: the first read can dispatch ahead of onConnect — the bytes
        // must be BUFFERED, not dropped: create the transport idempotently.
        transportByChannel.computeIfAbsent(
                        channel, c -> new PipelineHttpTransport(c, RING_INITIAL))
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
        closeAcceptedChannel(channel);
    }

    @Override
    public void onError(DataChannel channel, Throwable cause) {
        LOG.debug("HTTP server channel error: {}", cause.getMessage());
        var transport = transportByChannel.remove(channel);
        if (transport != null) {
            transport.close();
        }
        closeAcceptedChannel(channel);
    }

    /** Returns the number of live per-connection transports. */
    public int liveConnectionCount() { return transportByChannel.size(); }

    /**
     * Closes the transports of every live connection (service
     * disconnect): a parked exchange read fails fast on the next
     * receive instead of riding out its read budget.
     */
    public void stopAll() {
        for (var entry : transportByChannel.entrySet()) {
            entry.getValue().close();
            closeAcceptedChannel(entry.getKey());
        }
        transportByChannel.clear();
    }

    /**
     * Closes the accepted TCP socket the exchange is finished with (the
     * manager's EOF path fires {@code fireDisconnect} but never closes
     * the accepted channel — an unclosed socket parks fds and kernel
     * buffers until the GC cleaner runs; the one-shot server owns the
     * accepted socket's lifecycle). Idempotent — {@code pipeline.close()}
     * and the manager's IOException path may have closed it already.
     */
    private void closeAcceptedChannel(DataChannel channel) {
        if (channel instanceof TcpDataChannel tcp && tcp.isOpen()) {
            try {
                tcp.close();
            } catch (IOException e) {
                LOG.debug("HTTP accepted channel close: {}", e.getMessage());
            }
        }
    }
}
