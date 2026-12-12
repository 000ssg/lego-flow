package ssg.legoflow.network.dns.transport;

import org.junit.jupiter.api.*;
import ssg.legoflow.network.dns.protocol.DnsCodec;
import ssg.legoflow.network.dns.protocol.DnsMessage;
import ssg.legoflow.network.dns.protocol.RecordType;
import ssg.legoflow.network.dns.protocol.ResponseCode;
import ssg.legoflow.network.dns.rdata.ARecord;

import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;

/**
 * The {@link UdpTransport} receive loop must ignore datagrams that are not
 * the answer to its own query (RFC 1035 section 4.1): a wrong transaction
 * ID and an undecodable payload are both dropped, and the loop keeps
 * waiting for the real response until the deadline.
 */
@Timeout(30)
class UdpTransportStrayDatagramTest {

    @Test
    void strayAndGarbageDatagramsAreIgnored() throws Exception {
        DatagramChannel responder = DatagramChannel.open();
        responder.bind(new InetSocketAddress("127.0.0.1", 0));
        responder.configureBlocking(true);
        responder.socket().setSoTimeout(5000);
        var serverAddr = (InetSocketAddress) responder.getLocalAddress();

        var query = DnsMessage.query("www.example.com", RecordType.A);
        var result = new AtomicReference<DnsMessage>();
        var error = new AtomicReference<Exception>();
        var sender = new Thread(() -> {
            try (var udp = new UdpTransport(Duration.ofSeconds(5))) {
                result.set(udp.send(query, serverAddr));
            } catch (Exception e) {
                error.set(e);
            }
        }, "udp-client");
        sender.start();

        // 1. receive the query so the datagrams below are answers to it
        ByteBuffer in = ByteBuffer.allocate(65536);
        var from = responder.receive(in);
        in.flip();
        byte[] queryWire = new byte[in.remaining()];
        in.get(queryWire);
        int queryId = ((queryWire[0] & 0xFF) << 8) | (queryWire[1] & 0xFF);

        // 2. undecodable payload — must be ignored, not thrown
        responder.send(ByteBuffer.wrap(new byte[]{1, 2, 3, 4, 5, 6, 7, 8}), from);

        // 3. decodable message with the WRONG id — must be ignored
        byte[] wrongId = DnsCodec.encode(DnsMessage.responseFor(query, ResponseCode.NOERROR)
                .addAnswer(ssg.legoflow.network.dns.protocol.DnsRecord.of(
                        "www.example.com.", 60, ARecord.of("10.9.9.9")))
                .build());
        // flipping the low bit of the high byte always changes the id
        wrongId[0] = (byte) ((wrongId[0] ^ 0x01) & 0xFF);
        responder.send(ByteBuffer.wrap(wrongId), from);

        // 4. the real answer — decoded, matched, returned
        responder.send(ByteBuffer.wrap(DnsCodec.encode(DnsMessage.responseFor(query, ResponseCode.NOERROR)
                .addAnswer(ssg.legoflow.network.dns.protocol.DnsRecord.of(
                        "www.example.com.", 60, ARecord.of("10.1.2.3")))
                .build())), from);

        sender.join(10_000);
        assertThat(error.get()).as("client error").isNull();
        assertThat(result.get()).as("client result").isNotNull();
        assertThat(result.get().header().id()).isEqualTo(queryId);
        assertThat(result.get().answers()).hasSize(1);
        assertThat(((ARecord) result.get().answers().get(0).rdata()).address().getHostAddress())
                .isEqualTo("10.1.2.3");
        responder.close();
    }
}
