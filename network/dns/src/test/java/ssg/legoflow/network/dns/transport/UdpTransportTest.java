package ssg.legoflow.network.dns.transport;
import ssg.legoflow.network.dns.protocol.DnsMessage;
import ssg.legoflow.network.dns.protocol.RecordType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Test;
import java.time.Duration;
import static org.assertj.core.api.Assertions.*;

@Timeout(10)
class UdpTransportTest {

    @Test
    void testCreateWithTimeout() throws Exception {
        try (UdpTransport transport = new UdpTransport(Duration.ofSeconds(5))) {
            // Verify creation works - channel is opened
        }
    }

    @Test
    void testNullTimeoutThrows() {
        assertThatThrownBy(() -> new UdpTransport(null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void testSelectTimeoutNeverZeroWhileDeadlineRemains() {
        // select(0) is a poll — safe, but a sub-millisecond deadline remainder
        // must still round UP to 1 ms so the bounded-round-trip contract stays
        // uniform (the deadline re-check at the top of the receive loop is
        // what actually stops the wait; the select timeout only bounds each
        // individual round).
        assertThat(UdpTransport.nextSelectTimeoutMillis(999_999)).isEqualTo(1);
        assertThat(UdpTransport.nextSelectTimeoutMillis(1_000_000)).isEqualTo(1);
        assertThat(UdpTransport.nextSelectTimeoutMillis(1_500_000)).isEqualTo(1);
        assertThat(UdpTransport.nextSelectTimeoutMillis(5_000_000_000L)).isEqualTo(5000);
        assertThat(UdpTransport.nextSelectTimeoutMillis(Long.MAX_VALUE)).isEqualTo(Integer.MAX_VALUE);
    }

    @Test
    @DisplayName("receive honors the deadline: no datagram -> SocketTimeoutException, bounded")
    void testReceiveTimesOutWithoutDatagram() throws Exception {
        var transport = openTransport(Duration.ofMillis(300));
        try (transport) {
            long startMs = System.currentTimeMillis();
            assertThatThrownBy(() -> transport.sendRaw(
                    new byte[]{0, 0, 0, 0, 0, 1, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0},
                    // 127.0.0.1:1 — nothing is listening; the loopback port
                    // answers with ICMP unreachable, which UDP ignores, so
                    // no datagram comes back and the deadline must bite.
                    new java.net.InetSocketAddress("127.0.0.1", 1)))
                    .isInstanceOf(java.net.SocketTimeoutException.class);
            long elapsedMs = System.currentTimeMillis() - startMs;
            assertThat(elapsedMs).isGreaterThanOrEqualTo(250L).isLessThanOrEqualTo(2000L);
        }
    }

    /** Opens a transport and drives a real loopback round trip against a listener. */
    @Test
    @DisplayName("send/recv round trip on loopback matches the transaction ID")
    void testRoundTripWithIdMatching() throws Exception {
        var server = java.nio.channels.DatagramChannel.open();
        server.bind(new java.net.InetSocketAddress("127.0.0.1", 0));
        var serverAddr = (java.net.InetSocketAddress) server.getLocalAddress();
        var transport = openTransport(Duration.ofSeconds(5));
        try (transport) {
            var query = DnsMessage.query("example.com.", RecordType.A);
            // Echo the datagram with the same ID back to the sender, in a
            // one-shot task: proves the selector-driven receive picks up a
            // real datagram and returns it.
            var echo = new Thread(() -> {
                try {
                    var buf = java.nio.ByteBuffer.allocate(4096);
                    var from = server.receive(buf);
                    if (from != null) {
                        buf.flip();
                        server.send(buf, from);
                    }
                } catch (Exception ignored) {
                }
            });
            echo.start();
            var response = transport.send(query, serverAddr);
            echo.join(5000);
            assertThat(response.header().id()).isEqualTo(query.header().id());
            assertThat(response.header().qr()).isFalse(); // echo, not an answer — shape only
        }
    }

    private static UdpTransport openTransport(Duration timeout) {
        return new UdpTransport(timeout);
    }
}
