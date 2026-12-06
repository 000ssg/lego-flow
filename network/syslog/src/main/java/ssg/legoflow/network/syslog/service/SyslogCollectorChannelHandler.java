package ssg.legoflow.network.syslog.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ssg.legoflow.network.syslog.protocol.SyslogCodec;
import ssg.legoflow.network.syslog.transport.SyslogFrameDecoder;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.DataChannel;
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
 * <p>Runs on the selector thread (manager's read contract) — keep the
 * delivery handler short.
 *
 * @since 0.1.0
 */
public final class SyslogCollectorChannelHandler implements ChannelHandler {

    private static final Logger LOG = LoggerFactory.getLogger(SyslogCollectorChannelHandler.class);

    private final SyslogCollectorService service;
    private final Map<DataChannel, SyslogFrameDecoder> decoders = new ConcurrentHashMap<>();

    public SyslogCollectorChannelHandler(SyslogCollectorService service) {
        this.service = service;
    }

    @Override
    public void onConnect(DataChannel channel) {
        decoders.putIfAbsent(channel, new SyslogFrameDecoder());
        service.trackClient(channel);
    }

    @Override
    public void onRead(DataChannel channel, ByteBuffer data) {
        if (data == null || !data.hasRemaining()) return;
        var decoder = decoders.computeIfAbsent(channel, c -> new SyslogFrameDecoder());
        var frames = decoder.append(data); // consumes the buffer (read contract)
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

    @Override
    public void onWrite(DataChannel channel) {
        // A collector does not write to clients.
    }

    @Override
    public void onDisconnect(DataChannel channel) {
        decoders.remove(channel);
        service.untrackClient(channel);
        LOG.debug("Syslog collector client disconnected");
    }

    @Override
    public void onError(DataChannel channel, Throwable cause) {
        // A framing error surfaced through the pipeline: the connection
        // is unrecoverable — drop it (the manager cancels the key on
        // transport errors; a bad header is just an unrecoverable stream).
        LOG.debug("Syslog collector client error", cause);
        decoders.remove(channel);
        service.untrackClient(channel);
        try {
            channel.close();
        } catch (Exception ignored) {
        }
    }

    public SyslogCollectorService getSyslogService() { return service; }
}
