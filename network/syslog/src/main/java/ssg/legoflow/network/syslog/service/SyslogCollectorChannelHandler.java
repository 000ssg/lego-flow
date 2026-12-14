package ssg.legoflow.network.syslog.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ssg.legoflow.network.syslog.protocol.SyslogCodec;
import ssg.legoflow.network.syslog.transport.SyslogFrameDecoder;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.DataChannel;
import ssg.legoflow.service.channel.SslByteFilter;
import ssg.legoflow.service.channel.SslPipelineByteTransport;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-client channel handler for the syslog collector's service-branch
 * TCP path. The channel manager accepts the clients and fires this
 * handler with each client channel; framing runs through the shared
 * {@link SyslogFrameDecoder} — one instance per connection, so a
 * partially read frame never leaks between clients.
 *
 * <p>TLS (RFC 5425, when the builder passed an {@code SSLContext}):
 * each accepted client additionally gets a {@link SslPipelineByteTransport}
 * — one shared {@link SslByteFilter} per connection (enforce_dpdf R-4).
 * Selector read events feed the filter (ciphertext), the plaintext
 * comes back out through the transport's ring and into the same frame
 * decoder; the engine's handshake output is queued by the transport
 * onto the client's outbound path and drained on the write events.
 *
 * <p>Runs on the selector thread (manager's read contract) — keep the
 * delivery handler short.
 *
 * <p><b>Per-client state is created idempotently ({@code computeIfAbsent})</b>
 * because the manager's accept path is not ordered with the first read:
 * {@code handleAccept} runs on the connection pool and registers the
 * client key (OP_READ) before firing {@code onConnect}, so the selector
 * thread can dispatch the first {@code onRead} — the client's hello is
 * usually already buffered at accept time — before {@code onConnect}
 * has created the per-client state (WIP.md D-16). Both entry points
 * create the same state through the map's {@code computeIfAbsent}, so
 * whichever event wins the race, the state exists exactly once.
 *
 * @since 0.1.0
 */
public final class SyslogCollectorChannelHandler implements ChannelHandler {

    private static final Logger LOG = LoggerFactory.getLogger(SyslogCollectorChannelHandler.class);
    /** Plaintext drain buffer for the TLS path (fetch loops until empty). */
    private static final int TLS_DRAIN_SIZE = 65536;

    private final SyslogCollectorService service;
    private final Map<DataChannel, SyslogFrameDecoder> decoders = new ConcurrentHashMap<>();
    /** TLS clients: one shared-filter transport per accepted connection. */
    private final Map<DataChannel, SslPipelineByteTransport> tlsTransports = new ConcurrentHashMap<>();

    public SyslogCollectorChannelHandler(SyslogCollectorService service) {
        this.service = service;
    }

    @Override
    public void onConnect(DataChannel channel) {
        decoders.putIfAbsent(channel, new SyslogFrameDecoder());
        if (service.sslContext() != null && channel.isOpen()) {
            ensureTlsTransport(channel);
        }
        service.trackClient(channel);
    }

    @Override
    public void onRead(DataChannel channel, ByteBuffer data) {
        if (data == null || !data.hasRemaining()) return;
        if (service.sslContext() != null) {
            // Idempotent — may have been created here instead of in
            // onConnect when the first read raced ahead (D-16).
            handleTlsRead(channel, ensureTlsTransport(channel), data);
            return;
        }
        var decoder = decoders.computeIfAbsent(channel, c -> new SyslogFrameDecoder());
        feedDecoder(channel, decoder, data);
    }

    /**
     * The per-client TLS transport, created on first use: one shared
     * {@link SslByteFilter} (engine) per connection, server mode pinned
     * explicitly (the SunJSSE provider defaults engines to server mode,
     * and the filter sets it regardless of the {@code createSSLEngine}
     * overload used). {@code computeIfAbsent} makes creation atomic
     * across the onConnect/onRead race (D-16).
     */
    private SslPipelineByteTransport ensureTlsTransport(DataChannel channel) {
        return tlsTransports.computeIfAbsent(channel,
                c -> new SslPipelineByteTransport(c,
                        new SslByteFilter(service.sslContext().createSSLEngine(), false)));
    }

    /**
     * TLS read path: the selector bytes are ciphertext. The filter
     * unwraps them into the transport's plaintext ring and queues the
     * engine's handshake output; the plaintext is then drained (fetch
     * until empty) into the same frame decoder the plain path uses.
     */
    private void handleTlsRead(DataChannel channel, SslPipelineByteTransport transport, ByteBuffer data) {
        try {
            transport.onRead(channel, data); // consumes the buffer (read contract)
        } catch (RuntimeException e) {
            // TLS failure: the transport latched EOF and closed the
            // channel; clean up and let the manager fire disconnect.
            LOG.debug("Syslog TLS client dropped", e);
            dropTlsClient(channel);
            return;
        }
        var buf = ByteBuffer.allocate(TLS_DRAIN_SIZE);
        while (transport.fetch(buf) > 0) {
            buf.flip();
            var decoder = decoders.computeIfAbsent(channel, c -> new SyslogFrameDecoder());
            feedDecoder(channel, decoder, buf);
            buf.clear();
        }
    }

    /** Feeds decoded frame payloads to the delivery handler. */
    private void feedDecoder(DataChannel channel, SyslogFrameDecoder decoder, ByteBuffer data) {
        var frames = decoder.append(data); // consumes the buffer
        for (var payload : frames) {
            String text = new String(payload, StandardCharsets.UTF_8);
            if (text.isEmpty()) continue;
            try {
                service.deliver(SyslogCodec.decode(text));
            } catch (Exception e) {
                // Bad message, good connection: drop and continue —
                // mirroring the socket-branch collector.
                LOG.warn("Error parsing syslog message: {}", text, e);
            }
        }
    }

    /** Removes the per-client state of a dead TLS connection. */
    private void dropTlsClient(DataChannel channel) {
        var transport = tlsTransports.remove(channel);
        if (transport != null && transport.isOpen()) {
            transport.close();
        }
    }

    @Override
    public void onWrite(DataChannel channel) {
        // A plain collector never writes; a TLS client does — the
        // engine's handshake output (and close_notify) is queued on the
        // transport's outbound path and drained here, exactly like any
        // other pipeline transport.
        var transport = tlsTransports.get(channel);
        if (transport != null) {
            transport.onWrite(channel);
        }
    }

    @Override
    public void onDisconnect(DataChannel channel) {
        decoders.remove(channel);
        dropTlsClient(channel);
        service.untrackClient(channel);
        LOG.debug("Syslog collector client disconnected");
    }

    @Override
    public void onError(DataChannel channel, Throwable cause) {
        // A framing or TLS error surfaced through the pipeline: the
        // connection is unrecoverable — drop it (the manager cancels the
        // key on transport errors; a bad header is just an unrecoverable
        // stream).
        LOG.debug("Syslog collector client error", cause);
        decoders.remove(channel);
        dropTlsClient(channel);
        service.untrackClient(channel);
        try {
            channel.close();
        } catch (Exception ignored) {
        }
    }

    public SyslogCollectorService getSyslogService() { return service; }
}
