package ssg.legoflow.network.dns.client;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import ssg.legoflow.network.dns.protocol.DnsCodec;
import ssg.legoflow.network.dns.protocol.DnsRecord;
import ssg.legoflow.network.dns.protocol.DnsMessage;
import ssg.legoflow.network.dns.protocol.RecordType;
import ssg.legoflow.network.dns.protocol.ResponseCode;
import ssg.legoflow.network.dns.rdata.TxtRecord;
import ssg.legoflow.network.dns.transport.UdpTransport;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * RFC 1035 §4.2.2 truncation contract, pinned against the shape a real
 * recursive/authoritative server actually sends: bind9 truncates the UDP
 * datagram at 512 bytes MID-RECORD (the header stays intact with TC=1,
 * ANCOUNT still counts the cut record), which is NOT decodable as a whole
 * message. The client must recover the TC flag from the header and fall
 * back to TCP instead of dropping the datagram and timing out.
 *
 * <p>The pre-fix code dropped every undecodable datagram in the receive
 * loop, so the documented TC→TCP fallback only ever fired against lego's
 * OWN server (which answers TC with a clean zero-record response that IS
 * decodable) — it could never fire against a real nameserver. Both unit
 * pins here use the raw bind9 shape, self-hosted on loopback: a UDP
 * responder that answers with the truncated datagram, and a TCP responder
 * (same port, as a real DNS server) that answers with the full
 * length-prefixed response.
 */
@Timeout(30)
class DnsClientTruncatedResponseFallbackTest {

    private static final String CHUNK = "a".repeat(255);

    /** A big TXT answer whose encoded response exceeds the 512-byte UDP limit. */
    private static DnsMessage bigTxtResponse(DnsMessage query) {
        return DnsMessage.responseFor(query, ResponseCode.NOERROR)
                .addAnswer(DnsRecord.of("bigtxt.example.", 60,
                        new TxtRecord(List.of(CHUNK, CHUNK, CHUNK, CHUNK))))
                .build();
    }

    /** Encodes the response and cuts it at 512 bytes with TC set — the bind9 shape. */
    private static byte[] bind9Truncated(DnsMessage response) {
        byte[] wire = DnsCodec.encode(response);
        assertThat(wire).hasSizeGreaterThan(512);
        byte[] truncated = new byte[512];
        System.arraycopy(wire, 0, truncated, 0, 512);
        // TC = 0x0200 of the big-endian flags word at offset 2
        // => 0x02 of byte 2 (the word's high byte).
        truncated[2] |= 0x02;
        return truncated;
    }

    @Test
    void udpTransportReturnsHeaderOnlyTruncatedMessage() throws Exception {
        // The transport contract in isolation: a wire-truncated datagram is
        // surfaced as a header-only message with TC=1 (NOT dropped), so its
        // caller can act on the truncation.
        DatagramChannel responder = DatagramChannel.open();
        responder.bind(new InetSocketAddress("127.0.0.1", 0));
        responder.configureBlocking(true);
        responder.socket().setSoTimeout(10_000);
        var serverAddr = (InetSocketAddress) responder.getLocalAddress();

        DnsMessage query = DnsMessage.query("bigtxt.example.", RecordType.TXT);
        var result = new AtomicReference<DnsMessage>();
        var error = new AtomicReference<Exception>();
        var client = new Thread(() -> {
            try (var udp = new UdpTransport(Duration.ofSeconds(10))) {
                result.set(udp.send(query, serverAddr));
            } catch (Exception e) {
                error.set(e);
            }
        }, "udp-truncated-client");
        client.start();

        ByteBuffer in = ByteBuffer.allocate(65536);
        var from = responder.receive(in);
        in.flip();
        responder.send(ByteBuffer.wrap(bind9Truncated(bigTxtResponse(query))), from);

        client.join(10_000);
        assertThat(error.get()).as("client error").isNull();
        var message = result.get();
        assertThat(message).as("client result").isNotNull();
        assertThat(message.header().id()).isEqualTo(query.header().id());
        assertThat(message.header().qr()).isTrue();
        assertThat(message.header().tc())
                .as("TC recovered from the intact 12-byte header").isTrue();
        assertThat(message.answers())
                .as("the cut record is undecodable — header-only message").isEmpty();
        responder.close();
    }

    @Test
    void truncatedResponseFallsBackToTcpWithFullAnswer() throws Exception {
        // The full client chain: UDP gets the bind9-shape truncated answer,
        // DnsClient detects TC and retries over TCP on the SAME port (as a
        // real DNS server serves both), and the TCP response carries the
        // complete answer the UDP datagram could not fit.
        DatagramChannel udp = DatagramChannel.open();
        udp.bind(new InetSocketAddress("127.0.0.1", 0));
        udp.configureBlocking(true);
        udp.socket().setSoTimeout(10_000);
        var serverAddr = (InetSocketAddress) udp.getLocalAddress();

        var tcp = new ServerSocket();
        tcp.bind(new InetSocketAddress("127.0.0.1", serverAddr.getPort()));
        // Bounded accept: if the client never falls back, this test must
        // FAIL, not park the suite — a blocking accept is not interruptible
        // by the @Timeout watcher (observed: a TC-bit test bug parked the
        // whole worker 47 min on accept()).
        tcp.setSoTimeout(15_000);

        var error = new AtomicReference<Exception>();
        var responseRef = new AtomicReference<DnsMessage>();
        var client = new Thread(() -> {
            try (var dns = new DnsClient(serverAddr, Duration.ofSeconds(10))) {
                responseRef.set(dns.query("bigtxt.example.", RecordType.TXT));
            } catch (Exception e) {
                error.set(e);
            }
        }, "dns-fallback-client");
        client.start();

        // UDP leg: answer with the truncated datagram.
        ByteBuffer in = ByteBuffer.allocate(65536);
        var from = udp.receive(in);
        in.flip();
        byte[] queryWire = new byte[in.remaining()];
        in.get(queryWire);
        DnsMessage query = DnsCodec.decode(queryWire);
        udp.send(ByteBuffer.wrap(bind9Truncated(bigTxtResponse(query))), from);

        // TCP leg: one length-prefixed exchange with the full response.
        try (Socket socket = tcp.accept()) {
            socket.setSoTimeout(10_000);
            InputStream inStream = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            int len = inStream.read();
            len = (len << 8) | inStream.read();
            byte[] tcpQuery = inStream.readNBytes(len);
            DnsMessage tcpQueryMessage = DnsCodec.decode(tcpQuery);
            assertThat(tcpQueryMessage.header().id()).as("TCP retry carries the same transaction ID")
                    .isEqualTo(query.header().id());
            byte[] fullResponse = DnsCodec.encode(bigTxtResponse(tcpQueryMessage));
            out.write(fullResponse.length >> 8);
            out.write(fullResponse.length & 0xFF);
            out.write(fullResponse);
            out.flush();
        }

        client.join(10_000);
        assertThat(error.get()).as("client error").isNull();
        DnsMessage response = responseRef.get();
        assertThat(response).as("client result").isNotNull();
        assertThat(response.header().tc())
                .as("the TCP answer is not truncated").isFalse();
        assertThat(response.header().rCode()).isEqualTo(ResponseCode.NOERROR);
        assertThat(response.answers()).hasSize(1);
        TxtRecord txt = (TxtRecord) response.answers().get(0).rdata();
        assertThat(txt.strings())
                .as("the full answer the UDP datagram could not fit")
                .containsExactly(CHUNK, CHUNK, CHUNK, CHUNK);
        udp.close();
        tcp.close();
    }
}
