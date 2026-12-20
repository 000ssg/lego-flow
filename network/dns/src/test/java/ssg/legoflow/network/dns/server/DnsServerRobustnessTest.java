package ssg.legoflow.network.dns.server;

import org.junit.jupiter.api.*;
import ssg.legoflow.network.dns.client.DnsClient;
import ssg.legoflow.network.dns.protocol.DnsMessage;
import ssg.legoflow.network.dns.protocol.RecordType;
import ssg.legoflow.network.dns.protocol.ResponseCode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.StandardProtocolFamily;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;

/**
 * Robustness paths of {@link DnsServer} over loopback: bounded bind-retry
 * with state rollback on a contested port (D-31), SERVFAIL instead of
 * silence on handler exceptions and malformed datagrams, the UDP truncation
 * → TCP fallback in {@link DnsClient}, and the async query API.
 */
@Timeout(60)
class DnsServerRobustnessTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    @Test
    void startFailsOnContestedPortThenRetriesAfterRollback() throws Exception {
        // hold the port for the whole contested phase
        DatagramChannel blocker = DatagramChannel.open(StandardProtocolFamily.INET);
        blocker.bind(new InetSocketAddress("127.0.0.1", 0));
        int port = ((InetSocketAddress) blocker.getLocalAddress()).getPort();
        var address = new InetSocketAddress("127.0.0.1", port);

        DnsServer server = new DnsServer(address);
        // all 5 bind attempts fail against the held port; start() throws and
        // rolls the state back
        assertThatThrownBy(server::start).isInstanceOf(IOException.class);

        // rollback pin: the same instance re-enters the retry loop instead of
        // throwing IllegalStateException("Server already running") —
        // failStart must have cleared the running flag. The blocker still
        // holds the port, so this start deterministically fails again.
        assertThatThrownBy(server::start)
                .isInstanceOf(IOException.class)
                .isNotInstanceOf(IllegalStateException.class);

        // A freed ephemeral port is a re-allocation target for any
        // concurrent port-0 bind — TCP and UDP are separate namespaces, so
        // a sibling test's TCP listener can hold the numeric port even
        // while this test's UDP blocker held it (CI 136735245049: the
        // retry's TCP half failed with Address already in use after the
        // blocker released). The positive start is therefore pinned on a
        // fresh kernel-assigned port — no port-identity coupling.
        blocker.close();
        try (var retry = new DnsServer(new InetSocketAddress("127.0.0.1", 0))) {
            retry.start();
            assertThat(retry.boundAddress().getPort()).isPositive();
        }
    }

    @Test
    void handlerExceptionYieldsServfailOverUdp() throws Exception {
        try (var server = new DnsServer(new InetSocketAddress("127.0.0.1", 0),
                (query, sender) -> {
                    throw new IllegalStateException("boom");
                })) {
            server.start();
            try (var client = new DnsClient(server.boundAddress(), TIMEOUT)) {
                var response = client.query("www.example.com", RecordType.A);
                assertThat(response.header().rCode()).isEqualTo(ResponseCode.SERVFAIL);
            }
        }
    }

    @Test
    void malformedUdpPacketYieldsServfailWithIdEcho() throws Exception {
        try (var server = new DnsServer(new InetSocketAddress("127.0.0.1", 0))) {
            server.addZone(AuthoritativeZone.create("example.com.", "ns1.", "admin.",
                    1, 3600, 600, 86400, 3600));
            server.start();
            var serverAddr = server.boundAddress();

            try (var channel = DatagramChannel.open()) {
                // 10 bytes: valid header (id 0x002A, qdcount 1) + one byte of a
                // truncated question -> decode fails mid-record
                byte[] junk = {0x00, 0x2A, 0x00, 0x01, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00};
                channel.send(ByteBuffer.wrap(junk), serverAddr);

                channel.configureBlocking(true);
                channel.socket().setSoTimeout((int) TIMEOUT.toMillis());
                ByteBuffer in = ByteBuffer.allocate(65536);
                var from = channel.receive(in);
                in.flip();
                byte[] response = new byte[in.remaining()];
                in.get(response);

                assertThat(from).isEqualTo(serverAddr);
                assertThat((response[0] << 8) | (response[1] & 0xFF)).isEqualTo(0x002A); // id echo
                assertThat(response[3] & 0x0F).isEqualTo(2); // SERVFAIL
            }
        }
    }

    @Test
    void udpTruncationFallsBackToTcp() throws Exception {
        try (var server = new DnsServer(new InetSocketAddress("127.0.0.1", 0))) {
            var zone = AuthoritativeZone.create("big.example.com.", "ns1.", "admin.",
                    1, 3600, 600, 86400, 3600);
            // 60 A records on ONE owner: the UDP answer exceeds the 512-byte
            // limit (RFC 1035) so the server must answer TC and the client
            // must re-ask over TCP to get the full RRset
            for (int i = 0; i < 60; i++) {
                zone.addA("rr.big.example.com.", 60, "10.0." + (i / 250) + "." + (i % 250));
            }
            server.addZone(zone);
            server.start();

            try (var client = new DnsClient(server.boundAddress(), TIMEOUT)) {
                var response = client.query("rr.big.example.com", RecordType.A);
                assertThat(response.header().rCode()).isEqualTo(ResponseCode.NOERROR);
                assertThat(response.isTruncated()).isFalse();
                assertThat(response.answers()).hasSize(60);
            }
        }
    }

    @Test
    void queryAsyncCompletesWithAnswer() throws Exception {
        try (var server = new DnsServer(new InetSocketAddress("127.0.0.1", 0))) {
            var zone = AuthoritativeZone.create("example.com.", "ns1.", "admin.",
                    1, 3600, 600, 86400, 3600);
            zone.addA("www.example.com.", 60, "10.0.0.1");
            server.addZone(zone);
            server.start();

            try (var client = new DnsClient(server.boundAddress(), TIMEOUT)) {
                var future = client.queryAsync(DnsMessage.query("www.example.com", RecordType.A));
                var response = future.get(5, TimeUnit.SECONDS);
                assertThat(response.answers()).hasSize(1);
            }
        }
    }

    @Test
    void hostStringConstructorTargetsDefaultPort53() {
        // construction only — no I/O until a query is issued
        assertThatCode(() -> new DnsClient("127.0.0.1", TIMEOUT))
                .doesNotThrowAnyException();
    }
}
