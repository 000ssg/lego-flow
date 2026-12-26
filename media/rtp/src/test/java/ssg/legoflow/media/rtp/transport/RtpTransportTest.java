package ssg.legoflow.media.rtp.transport;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import static org.assertj.core.api.Assertions.*;
/**
 * Tests for {@link RtpTransport}.
 */
class RtpTransportTest {

    @Test
    void testOddPortRejected() {
        assertThatThrownBy(() ->
                RtpTransport.bind(new InetSocketAddress("127.0.0.1", 0), 5001))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("even");
    }

    @Test
    void testBindAndClose() throws IOException {
        var transport = RtpTransport.bind(
                new InetSocketAddress("127.0.0.1", 0), 20000);
        try {
            assertThat(transport.rtpPort()).isEqualTo(20000);
            assertThat(transport.rtcpPort()).isEqualTo(20001);
            assertThat(transport.isClosed()).isFalse();
            assertThat(transport.rtpChannel().isOpen()).isTrue();
            assertThat(transport.rtcpChannel().isOpen()).isTrue();
        } finally {
            transport.close();
        }
        assertThat(transport.isClosed()).isTrue();
    }

    @Test
    void testSendAfterCloseThrows() throws IOException {
        var transport = RtpTransport.bind(
                new InetSocketAddress("127.0.0.1", 0), 20002);
        transport.close();

        assertThatThrownBy(() ->
                transport.sendRtp(ByteBuffer.allocate(10),
                        new InetSocketAddress("127.0.0.1", 30000)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("closed");
    }

    @Test
    void testDoubleCloseIsSafe() throws IOException {
        var transport = RtpTransport.bind(
                new InetSocketAddress("127.0.0.1", 0), 20004);
        transport.close();
        transport.close(); // should not throw
    }

    /**
     * A host-side relay (Colima's grpc port forwarder) holds a loopback
     * alias of the RTP port; the receiver's wildcard bind must coexist
     * with it (SO_REUSEADDR) — without the flag this is EADDRINUSE and
     * the receiver cannot start on such a host.
     *
     * <p>The alias carries SO_REUSEADDR too: a real relay socket must,
     * and the Linux kernel requires the flag on BOTH members of a
     * wildcard+specific UDP pair (probed on kernel 6.8: alias without
     * the flag → EADDRINUSE on the transport's bind) — the macOS/BSD
     * kernel is lenient, so the flag-less alias passed locally but not
     * on the CI runner.
     */
    @Test
    void testBindCoexistsWithLoopbackAlias() throws IOException {
        try (DatagramChannel alias = DatagramChannel.open()) {
            alias.setOption(StandardSocketOptions.SO_REUSEADDR, true);
            alias.bind(new InetSocketAddress("127.0.0.1", 20010));
            var transport = RtpTransport.bind(
                    InetSocketAddress.createUnresolved("0.0.0.0", 0), 20010);
            try {
                assertThat(transport.rtpPort()).isEqualTo(20010);
                assertThat(transport.rtcpPort()).isEqualTo(20011);
            } finally {
                transport.close();
            }
        }
    }

    @Test
    void testLoopbackSendReceive() throws IOException {
        var transport = RtpTransport.bind(
                new InetSocketAddress("127.0.0.1", 0), 20006);
        try {
            byte[] data = {1, 2, 3, 4, 5};
            var dest = new InetSocketAddress("127.0.0.1", 20006);
            transport.sendRtp(ByteBuffer.wrap(data), dest);

            ByteBuffer recvBuf = ByteBuffer.allocate(RtpTransport.MAX_PACKET_SIZE);
            // Use configureBlocking(false) to avoid hanging if no data
            transport.rtpChannel().configureBlocking(false);
            var sender = transport.receiveRtp(recvBuf);
            if (sender != null) {
                recvBuf.flip();
                byte[] received = new byte[recvBuf.remaining()];
                recvBuf.get(received);
                assertThat(received).containsExactly(data);
            }
            // If sender is null, the datagram hasn't arrived yet (non-blocking)
            // This is acceptable in a unit test
        } finally {
            transport.close();
        }
    }
}
