package ssg.legoflow.network.dns.transport;

import ssg.legoflow.network.dns.protocol.DnsCodec;
import ssg.legoflow.network.dns.protocol.DnsHeader;
import ssg.legoflow.network.dns.protocol.DnsMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.net.StandardProtocolFamily;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.time.Duration;
import java.util.Objects;

/**
 * DNS transport over UDP (RFC 1035).
 *
 * <p>Each query is a bounded round trip: the receive loop is driven by
 * {@code Selector.select(remaining)} against a <b>non-blocking</b> channel
 * and the total wait is capped at the configured timeout. The socket's
 * {@code SO_TIMEOUT} is deliberately NOT used — on JDK 25 / Darwin 25.6 a
 * blocking-mode UDP {@code receive} ignores it and blocks indefinitely
 * (observed: a transport-eval query parked 162 s in {@code receive0}
 * long past its 5 s budget, while Python's {@code recv} with the same
 * socket option timed out correctly — the JDK's blocking UDP path is the
 * broken half). The selector is the same mechanism the DP/DF/service
 * branch uses, so both branches share one bounded-receive discipline.
 *
 * <p>The channel's protocol family is matched to the resolved target
 * address at first use: on JDK 25 / Darwin 25.6 a <b>dual-stack
 * wildcard</b> UDP socket ({@code [::]:port}, the default family)
 * intermittently LOST IPv4 loopback response datagrams — ~1 in 2500 at
 * ~12 k queries/s, and the kernel never even enqueued them (a
 * timeout-time probe on the socket queue found it empty, while the
 * server side proved it had sent the response to exactly that port).
 * An IPv4-family wildcard under the identical load lost nothing
 * (9000/9000). See {@code doc/plans/enforce_dpdf/WIP.md} for the full
 * evidence chain.
 *
 * <p>Falls back to TCP if the response is truncated (TC flag set).
 *
 * @since 0.1.0
 */
public final class UdpTransport implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(UdpTransport.class);

    /** Opened on first use with the family of the first target (see class note). */
    private DatagramChannel channel;
    private final Duration timeout;

    /**
     * Creates a UDP transport with the given receive timeout. The channel
     * itself is opened lazily on the first send so its protocol family can
     * be matched to the target address.
     *
     * @param timeout the receive timeout
     * @since 0.1.0
     */
    public UdpTransport(Duration timeout) {
        this.timeout = Objects.requireNonNull(timeout, "timeout");
    }

    /**
     * Sends a DNS query and receives the response.
     *
     * @param query   the query message
     * @param address the server address
     * @return the response message
     * @throws IOException if an I/O error occurs
     * @since 0.1.0
     */
    public DnsMessage send(DnsMessage query, InetSocketAddress address) throws IOException {
        var channel = ensureChannel(address);
        byte[] data = DnsCodec.encode(query);
        int queryId = query.header().id();
        channel.send(ByteBuffer.wrap(data), address);
        LOG.debug("Sent UDP query to {} ({} bytes)", address, data.length);

        // Receive in a loop until the deadline, matching by transaction ID
        // (RFC 1035 section 4.1): a response datagram delayed by load must
        // not cost the whole budget in one blocked receive, and a stray
        // datagram on this ephemeral port must not be mistaken for our
        // answer. The deadline bounds the total wait to {@code timeout}.
        long deadlineNanos = System.nanoTime() + timeout.toNanos();
        try (var selector = Selector.open()) {
            channel.register(selector, SelectionKey.OP_READ);
            while (true) {
                var datagram = receiveUntilDeadline(deadlineNanos, selector, channel);
                try {
                    DnsMessage message = DnsCodec.decode(datagram.data());
                    if (message.header().id() != queryId) {
                        LOG.debug("Ignoring stray DNS datagram from {} (id {}, expected {})",
                                datagram.from(), message.header().id(), queryId);
                        continue;
                    }
                    LOG.debug("Received UDP response from {} ({} bytes)", datagram.from(), datagram.data().length);
                    return message;
                } catch (RuntimeException e) {
                    // A response truncated on the wire (TC=1) is not decodable
                    // as a whole — its tail is cut mid-record — but the 12-byte
                    // header is intact. Recover the TC flag so DnsClient falls
                    // back to TCP (RFC 1035 §4.2.2); dropping it would spin
                    // this loop until the deadline and surface a timeout.
                    DnsMessage truncated = truncatedResponse(datagram.data(), queryId);
                    if (truncated != null) {
                        LOG.debug("Truncated UDP response (TC=1) from {} ({} bytes) — TCP fallback",
                                datagram.from(), datagram.data().length);
                        return truncated;
                    }
                    LOG.debug("Ignoring undecodable DNS datagram from {} ({} bytes)",
                            datagram.from(), datagram.data().length);
                }
            }
        }
    }

    /**
     * Sends raw bytes and receives a raw response.
     *
     * @param data    the raw DNS message bytes
     * @param address the server address
     * @return the raw response bytes (without the length prefix)
     * @throws IOException if an I/O error occurs
     * @since 0.1.0
     */
    public byte[] sendRaw(byte[] data, InetSocketAddress address) throws IOException {
        var channel = ensureChannel(address);
        channel.send(ByteBuffer.wrap(data), address);
        long deadlineNanos = System.nanoTime() + timeout.toNanos();
        try (var selector = Selector.open()) {
            channel.register(selector, SelectionKey.OP_READ);
            return receiveUntilDeadline(deadlineNanos, selector, channel).data();
        }
    }

    /**
     * Opens the channel on first use with the protocol family of the
     * resolved target (IPv4 or IPv6). A family mismatch would mean a
     * dual-stack wildcard socket carrying single-stack traffic — the
     * configuration that loses datagrams on JDK 25 / Darwin 25.6 (see
     * class note). A channel already bound for an earlier send is reused.
     */
    private synchronized DatagramChannel ensureChannel(InetSocketAddress target) throws IOException {
        if (channel == null) {
            channel = DatagramChannel.open(familyOf(target));
            channel.configureBlocking(false);
        }
        return channel;
    }

    private static StandardProtocolFamily familyOf(InetSocketAddress target) {
        var addr = target.getAddress();
        return addr instanceof Inet6Address ? StandardProtocolFamily.INET6 : StandardProtocolFamily.INET;
    }

    /**
     * Bounded datagram receive: one non-blocking {@code receive} after
     * {@code select(remaining)}, until the deadline. Never relies on the
     * socket's SO_TIMEOUT (see class note).
     *
     * @throws SocketTimeoutException when the deadline passes without a datagram
     */
    private DatagramResult receiveUntilDeadline(long deadlineNanos, Selector selector,
                                                DatagramChannel channel) throws IOException {
        while (true) {
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0) {
                throw new SocketTimeoutException(
                        "DNS query timed out after " + timeout.toMillis() + " ms");
            }
            selector.select(nextSelectTimeoutMillis(remainingNanos));
            var recvBuf = ByteBuffer.allocate(4096);
            SocketAddress from = channel.receive(recvBuf);
            if (from == null) {
                continue; // select timed out or spurious wakeup — re-check the deadline
            }
            recvBuf.flip();
            byte[] data = new byte[recvBuf.remaining()];
            recvBuf.get(data);
            return new DatagramResult(data, from);
        }
    }

    /**
     * Header-only message when the datagram is a wire-truncated response
     * (TC=1, matching transaction ID), else {@code null}: the full decode
     * already failed, and a decodable header with TC set is the RFC 1035
     * §4.2.2 signal to retry the query over TCP.
     */
    private static DnsMessage truncatedResponse(byte[] data, int expectedId) {
        try {
            DnsHeader header = DnsCodec.decodeHeader(data);
            if (header.id() == expectedId && header.tc()) {
                return DnsMessage.builder().header(header).build();
            }
        } catch (RuntimeException e) {
            // Not even the header decodes — nothing to recover.
        }
        return null;
    }

    /**
     * select() timeout for the next round given the nanoseconds left on
     * the query deadline: at least 1 ms, so a sub-millisecond remainder
     * becomes one 1 ms poll instead of an immediate re-spin, and the
     * deadline re-check at the top of the loop is what actually stops the
     * wait. (select(0) would still be safe — a poll — but the clamp keeps
     * the helper uniform with the documented bounded-round-trip contract.)
     */
    static int nextSelectTimeoutMillis(long remainingNanos) {
        long ms = remainingNanos / 1_000_000;
        return (int) Math.min(Integer.MAX_VALUE, Math.max(1, ms));
    }

    /** One received datagram: payload bytes and the sender address. */
    private record DatagramResult(byte[] data, SocketAddress from) {
    }

    @Override
    public void close() {
        if (channel != null) {
            try {
                channel.close();
            } catch (IOException e) {
                LOG.debug("Error closing channel", e);
            }
            channel = null;
        }
    }
}
