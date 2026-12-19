package ssg.legoflow.network.dns.server;

import ssg.legoflow.service.channel.ByteTransportStreamAdapter;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.DataChannel;
import ssg.legoflow.service.channel.DatagramHandler;
import ssg.legoflow.service.channel.DatagramPacketInfo;
import ssg.legoflow.service.channel.PipelineByteTransport;
import ssg.legoflow.service.channel.UdpDataChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Channel handler for the DNS server service (DP/DF/service branch).
 *
 * <p>Serves both sides of the server from one pipeline:
 * <ul>
 *   <li><b>UDP</b> — {@link #onDatagram} feeds the datagram to
 *       {@link DnsServer#handleUdpQuery(byte[], SocketAddress,
 *       DnsResponseSink)} with a sink that sends over the manager-driven
 *       {@link UdpDataChannel} (the socket branch answers over its own
 *       channel; same core, different sink).</li>
 *   <li><b>TCP</b> — one {@link PipelineByteTransport} per accepted
 *       channel, exposed to {@link DnsServer#handleTcpExchange} through a
 *       stream view. {@code onConnect} runs on the manager's connection
 *       pool (virtual thread), so the exchange's blocking read is
 *       near-zero-cost and mirrors the socket branch's per-connection
 *       virtual thread. The transport is created idempotently
 *       ({@code computeIfAbsent}) from BOTH {@code onConnect} and the
 *       first {@code onRead} — the manager's accept path is not ordered
 *       with the first read (WIP.md D-16): the accept registers the
 *       channel and wakes the selector BEFORE {@code fireConnect} runs,
 *       so a fast client's query can be read (and must be buffered)
 *       before {@code onConnect} has created the transport.</li>
 * </ul>
 *
 * @since 0.3.0
 */
public final class DnsServerServiceHandler implements ChannelHandler, DatagramHandler {

    private static final Logger LOG = LoggerFactory.getLogger(DnsServerServiceHandler.class);

    /** Initial inbound ring of the per-connection transport (the default
     *  is 64 KB). The one-shot exchange reads a ~60 B query; the ring
     *  grows on demand for a large response, so the 4 KB start only
     *  removes the 64 KB × ~3000-accepted-connection pre-allocation that
     *  OOMed the 1 g CI test worker (run 136373492986). */
    private static final int TCP_RING_INITIAL = 4096;

    private final DnsServerService service;
    private final ConcurrentHashMap<DataChannel, PipelineByteTransport> transportByChannel =
            new ConcurrentHashMap<>();

    public DnsServerServiceHandler(DnsServerService service) {
        this.service = service;
    }

    /** Returns the service this handler belongs to. */
    public DnsServerService getService() { return service; }

    // ---------------------------------------------------------------- UDP

    @Override
    public void onDatagram(DataChannel channel, DatagramPacketInfo packet) {
        if (!(channel instanceof UdpDataChannel udp)) {
            return;
        }
        try {
            // One bound channel answers all queries; the sink sends the
            // encoded response back to the query's sender.
            service.getServer().handleUdpQuery(packet.toByteArray(), packet.sender(),
                    (data, to) -> udp.sendTo(ByteBuffer.wrap(data), to));
        } catch (Exception e) {
            LOG.error("Error handling DNS query from {}", packet.sender(), e);
        }
    }

    @Override
    public void onSendComplete(DataChannel channel, SocketAddress target) {
        // Fire-and-forget — no per-datagram completion interest.
    }

    // ---------------------------------------------------------------- TCP

    @Override
    public void onConnect(DataChannel channel) {
        if (!(channel instanceof ssg.legoflow.service.channel.TcpDataChannel)) {
            return;
        }
        // D-16: the first read can dispatch ahead of onConnect (the accept
        // path wakes the selector before fireConnect) — create the transport
        // idempotently so whichever event wins, it exists exactly once.
        var pipeline = transportByChannel.computeIfAbsent(
                channel, c -> new PipelineByteTransport(c, TCP_RING_INITIAL));
        try {
            var streams = new ByteTransportStreamAdapter(
                    pipeline, service.tcpReadTimeout().toMillis());
            // Runs on the manager's connection pool (virtual thread) — the
            // exchange's blocking read is near-zero-cost here, mirroring
            // the socket branch's one virtual thread per connection.
            service.getServer().handleTcpExchange(
                    streams.getInputStream(), streams.getOutputStream(),
                    DnsServerService.peerOf(channel));
        } catch (Exception e) {
            LOG.error("Error handling DNS TCP connection: {}", e.getMessage());
        } finally {
            // The exchange wrote its response into the pipeline's outbound
            // queue, which the selector thread flushes asynchronously
            // (fireWrite → onWrite → the map lookup below), and close()
            // clears that queue. So: drain first — while the map entry
            // still exists so the selector can find the transport — then
            // remove and close; the close sends the FIN after the data
            // (the socket branch gets this ordering for free from its
            // blocking write). Removing the map entry before the flush
            // deadlocks the drain: the selector fires writable forever on
            // a channel whose handler can no longer resolve its transport
            // (observed: 871k futile dispatches, client timed out).
            if (!pipeline.flush(service.tcpReadTimeout().toMillis(),
                    TimeUnit.MILLISECONDS)) {
                LOG.warn("DNS TCP response not fully flushed before close — peer may have vanished");
            }
            transportByChannel.remove(channel);
            pipeline.close();
            // One-shot: the exchange is done — close the accepted socket
            // NOW, deterministically (FIN after the flushed data; the
            // kernel orders it). Waiting for the client's FIN + the
            // manager's EOF dispatch held the socket — and its per-
            // connection state — open for the whole stall window, and
            // that backlog of in-closing connections is what filled the
            // 1 g CI worker's heap on the ~3000-exchange loop under the
            // 5-15 s dispatch regime (run 136453263455). The
            // onDisconnect/onError close stays as the backstop for
            // connections whose exchange never completed here.
            closeAcceptedChannel(channel);
        }
    }

    @Override
    public void onRead(DataChannel channel, ByteBuffer data) {
        if (data == null || !data.hasRemaining()) return;
        // D-16: the first read can dispatch ahead of onConnect — the bytes
        // must be BUFFERED, not dropped: create the transport idempotently
        // (opt_2 Phase 3: a dropped first read lost the whole one-shot
        // TCP exchange — "Stream read timed out" + bare client EOF).
        transportByChannel.computeIfAbsent(
                        channel, c -> new PipelineByteTransport(c, TCP_RING_INITIAL))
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
        LOG.debug("DNS server channel error: {}", cause.getMessage());
        var transport = transportByChannel.remove(channel);
        if (transport != null) {
            transport.close();
        }
        closeAcceptedChannel(channel);
    }

    /**
     * Closes the accepted TCP socket the one-shot exchange is finished
     * with. The manager's EOF path cancels the selection key and fires
     * {@code fireDisconnect} but never closes the accepted channel — an
     * unclosed socket stays open until the GC cleaner eventually runs,
     * so under full-graph CI load the ~3000 accepted sockets of the
     * one-shot loop parked fds and kernel buffers for the whole run
     * (the 1 g worker of run 136373492986 died of exactly this
     * per-connection state). The one-shot server owns the accepted
     * socket's lifecycle, so it closes it here; the UDP channel never
     * reaches this (it is not a {@code TcpDataChannel}). Idempotent —
     * the manager's IOException path may have closed it already.
     */
    private void closeAcceptedChannel(DataChannel channel) {
        if (channel instanceof ssg.legoflow.service.channel.TcpDataChannel tcp && tcp.isOpen()) {
            try {
                tcp.close();
            } catch (IOException e) {
                LOG.debug("DNS accepted channel close: {}", e.getMessage());
            }
        }
    }
}
