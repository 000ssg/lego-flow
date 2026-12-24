package ssg.legoflow.http.transport;

import ssg.legoflow.service.channel.DataChannel;
import ssg.legoflow.service.channel.PipelineByteTransport;

/**
 * Pipeline transport for the HTTP protocol backed by a DataChannel.
 *
 * <p>The production transport of the service branch: it bridges between
 * the NIO selector thread and the protocol core, and the service-branch
 * {@code HttpClientService} / {@code HttpServerService} exchanges read
 * and write through it (the branch-neutral {@code HttpExchangeCore}
 * drives both transport branches — the socket branch through
 * {@code SocketHttpTransport}).
 *
 * @since 0.3.0
 */
public final class PipelineHttpTransport extends PipelineByteTransport implements HttpTransport {

    public PipelineHttpTransport(DataChannel channel) {
        super(channel);
    }

    /**
     * Creates a transport with a protocol-sized initial inbound ring
     * (the growth semantics are unchanged — the initial size only sets
     * the pre-allocation of the short-lived per-exchange connections).
     *
     * @param channel             the channel this transport serves
     * @param initialRingCapacity initial inbound ring size in bytes
     */
    public PipelineHttpTransport(DataChannel channel, int initialRingCapacity) {
        super(channel, initialRingCapacity);
    }
}
