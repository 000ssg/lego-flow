package ssg.legoflow.interop.dns;

import org.junit.jupiter.api.*;
import ssg.legoflow.network.dns.client.DnsClient;
import ssg.legoflow.network.dns.protocol.*;
import ssg.legoflow.network.dns.rdata.*;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Interoperability test: Lego Flow DNS client ↔ bind9 9.20
 * (debian:trixie, `docker-compose.infra.yml` `dns` service — the same
 * ISC nameserver production deployments run).
 *
 * <p>The pre-effort test queried Google's 8.8.8.8 externally and asserted
 * only the rCode — a green run proved the query left the machine and
 * something answered, nothing about the records parsed. This version
 * runs against an AUTHORITATIVE-ONLY bind9 (recursion off): the mounted
 * fixture zone is the ground truth and every test asserts the EXACT
 * record values it placed there. No outbound DNS is involved, so the run
 * is deterministic on CI runners without egress.
 *
 * <p>Configuration via system properties:
 *   interop.dns.host (default: 127.0.0.1)
 *   interop.dns.port (default: 51053 — the non-standard published port)
 */
@Tag("interop-infra")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DnsInteropTest {

    private static final String ZONE = "interop.example";
    private static final String CHUNK = "a".repeat(255);

    private final String host = System.getProperty("interop.dns.host", "127.0.0.1");
    private final int port = Integer.parseInt(System.getProperty("interop.dns.port", "51053"));

    private DnsClient client;

    @BeforeAll
    void connect() {
        this.client = new DnsClient(new InetSocketAddress(host, port), Duration.ofSeconds(10));
        // Readiness: bounded retry until the authoritative server answers
        // from the fixture zone (the compose healthcheck covers this too —
        // the test re-verifies against ITS OWN endpoint so a republished
        // port or a wedged container fails here with a clear message).
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (true) {
            try {
                DnsMessage response = client.query("one." + ZONE + ".", RecordType.A);
                if (response.header().rCode() == ResponseCode.NOERROR) {
                    return;
                }
            } catch (IOException ignored) {
                // server not up yet — retry until the deadline
            }
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException(
                        "bind9 not ready on " + host + ":" + port
                                + " — start it with: docker compose -f interop-tests/docker-compose.infra.yml up -d dns");
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted during bind9 readiness wait");
            }
        }
    }

    @AfterAll
    void disconnect() {
        if (client != null) {
            client.close();
        }
    }

    @Test
    void testARecordQuery() throws Exception {
        DnsMessage response = client.query("one." + ZONE + ".", RecordType.A);
        assertThat(response.header().rCode()).isEqualTo(ResponseCode.NOERROR);
        assertThat(response.isAuthoritative())
                .as("the fixture zone is served authoritatively").isTrue();
        assertThat(response.answers()).hasSize(1);
        ARecord a = (ARecord) response.answers().get(0).rdata();
        assertThat(a.address().getHostAddress()).isEqualTo("192.0.2.1");
    }

    @Test
    void testAaaaRecordQuery() throws Exception {
        DnsMessage response = client.query("one." + ZONE + ".", RecordType.AAAA);
        assertThat(response.header().rCode()).isEqualTo(ResponseCode.NOERROR);
        assertThat(response.answers()).hasSize(1);
        AaaaRecord aaaa = (AaaaRecord) response.answers().get(0).rdata();
        // Compare the 16 RDATA bytes, not the display string:
        // Inet6Address.getHostAddress() is platform-format-dependent
        // (compact "2001:db8::1" vs expanded "2001:db8:0:0:0:0:0:1" on
        // this JVM), the bytes are the wire contract.
        assertThat(aaaa.address().getAddress())
                .isEqualTo(InetAddress.getByName("2001:db8::1").getAddress());
    }

    @Test
    void testCnameChase() throws Exception {
        // RFC 1035 §3.6/§3.8: the CNAME answer is followed by the records
        // of its target in the same answer section.
        DnsMessage response = client.query("alias." + ZONE + ".", RecordType.A);
        assertThat(response.header().rCode()).isEqualTo(ResponseCode.NOERROR);
        List<DnsRecord> answers = response.answers();
        assertThat(answers).hasSize(2);
        assertThat(answers.get(0).type()).isEqualTo(RecordType.CNAME);
        CnameRecord cname = (CnameRecord) answers.get(0).rdata();
        assertThat(cname.cname()).isEqualTo(DnsName.of("one." + ZONE + "."));
        assertThat(answers.get(1).type()).isEqualTo(RecordType.A);
        ARecord a = (ARecord) answers.get(1).rdata();
        assertThat(a.address().getHostAddress()).isEqualTo("192.0.2.1");
    }

    @Test
    void testMxRecordQuery() throws Exception {
        DnsMessage response = client.query(ZONE + ".", RecordType.MX);
        assertThat(response.header().rCode()).isEqualTo(ResponseCode.NOERROR);
        assertThat(response.answers()).hasSize(1);
        MxRecord mx = (MxRecord) response.answers().get(0).rdata();
        assertThat(mx.preference()).isEqualTo(10);
        assertThat(mx.exchange()).isEqualTo(DnsName.of("mail." + ZONE + "."));
        // The exchange's A record rides in the additional section.
        assertThat(response.additional())
                .anySatisfy(r -> {
                    assertThat(r.type()).isEqualTo(RecordType.A);
                    ARecord a = (ARecord) r.rdata();
                    assertThat(a.address().getHostAddress()).isEqualTo("192.0.2.25");
                });
    }

    @Test
    void testTxtRecordQuery() throws Exception {
        DnsMessage response = client.query(ZONE + ".", RecordType.TXT);
        assertThat(response.header().rCode()).isEqualTo(ResponseCode.NOERROR);
        assertThat(response.answers()).hasSize(1);
        TxtRecord txt = (TxtRecord) response.answers().get(0).rdata();
        assertThat(txt.strings()).containsExactly("hello-interop");
    }

    @Test
    void testSoaRecordQuery() throws Exception {
        DnsMessage response = client.query(ZONE + ".", RecordType.SOA);
        assertThat(response.header().rCode()).isEqualTo(ResponseCode.NOERROR);
        assertThat(response.answers()).hasSize(1);
        SoaRecord soa = (SoaRecord) response.answers().get(0).rdata();
        assertThat(soa.mname()).isEqualTo(DnsName.of("ns1." + ZONE + "."));
        assertThat(soa.rname()).isEqualTo(DnsName.of("admin." + ZONE + "."));
        assertThat(soa.serial()).isEqualTo(2026122301L);
        assertThat(soa.refresh()).isEqualTo(3600);
        assertThat(soa.retry()).isEqualTo(1800);
        assertThat(soa.expire()).isEqualTo(604800);
        assertThat(soa.minimum()).isEqualTo(3600);
    }

    @Test
    void testNsRecordQuery() throws Exception {
        DnsMessage response = client.query(ZONE + ".", RecordType.NS);
        assertThat(response.header().rCode()).isEqualTo(ResponseCode.NOERROR);
        assertThat(response.answers()).hasSize(1);
        NsRecord ns = (NsRecord) response.answers().get(0).rdata();
        assertThat(ns.nameServer()).isEqualTo(DnsName.of("ns1." + ZONE + "."));
    }

    @Test
    void testSrvRecordQuery() throws Exception {
        DnsMessage response = client.query("_sip._tcp." + ZONE + ".", RecordType.SRV);
        assertThat(response.header().rCode()).isEqualTo(ResponseCode.NOERROR);
        assertThat(response.answers()).hasSize(1);
        SrvRecord srv = (SrvRecord) response.answers().get(0).rdata();
        assertThat(srv.priority()).isEqualTo(10);
        assertThat(srv.weight()).isEqualTo(5);
        assertThat(srv.port()).isEqualTo(5060);
        assertThat(srv.target()).isEqualTo(DnsName.of("sip." + ZONE + "."));
        // The target's A record rides in the additional section.
        assertThat(response.additional())
                .anySatisfy(r -> {
                    assertThat(r.type()).isEqualTo(RecordType.A);
                    ARecord a = (ARecord) r.rdata();
                    assertThat(a.address().getHostAddress()).isEqualTo("192.0.2.100");
                });
    }

    @Test
    void testPtrReverseLookup() throws Exception {
        // The 192.0.2.1/24 reverse zone maps 1.2.0.192.in-addr.arpa back.
        DnsMessage response = client.query("1.2.0.192.in-addr.arpa", RecordType.PTR);
        assertThat(response.header().rCode()).isEqualTo(ResponseCode.NOERROR);
        assertThat(response.answers()).hasSize(1);
        PtrRecord ptr = (PtrRecord) response.answers().get(0).rdata();
        assertThat(ptr.domainName()).isEqualTo(DnsName.of("one." + ZONE + "."));
    }

    @Test
    void testNxdomain() throws Exception {
        // A name WITHIN the fixture zone that has no records: NXDOMAIN
        // (RFC 1035 §4.3.2), with the zone SOA in the authority section
        // (RFC 2308) — the authority section is parsed and checked.
        DnsMessage response = client.query("missing." + ZONE + ".", RecordType.A);
        assertThat(response.header().rCode()).isEqualTo(ResponseCode.NXDOMAIN);
        assertThat(response.answers()).isEmpty();
        assertThat(response.authority())
                .as("the zone SOA is served in the authority section")
                .anySatisfy(r -> assertThat(r.type()).isEqualTo(RecordType.SOA));
    }

    @Test
    void testNodata() throws Exception {
        // A name with records of a DIFFERENT type: NOERROR with an empty
        // answer section and the zone SOA in authority (RFC 2308 NODATA).
        DnsMessage response = client.query("onlytxt." + ZONE + ".", RecordType.A);
        assertThat(response.header().rCode()).isEqualTo(ResponseCode.NOERROR);
        assertThat(response.answers()).isEmpty();
        assertThat(response.authority())
                .anySatisfy(r -> assertThat(r.type()).isEqualTo(RecordType.SOA));
    }

    @Test
    void testTcpFramingRoundTrip() throws Exception {
        // The same exchange over TCP: 2-byte big-endian length prefix
        // (RFC 1035 §4.2.2), one request/response per connection.
        DnsMessage response = client.queryTcp(DnsMessage.query("one." + ZONE + ".", RecordType.A));
        assertThat(response.header().rCode()).isEqualTo(ResponseCode.NOERROR);
        assertThat(response.answers()).hasSize(1);
        ARecord a = (ARecord) response.answers().get(0).rdata();
        assertThat(a.address().getHostAddress()).isEqualTo("192.0.2.1");
    }

    @Test
    void testTruncatedUdpResponseFallsBackToTcp() throws Exception {
        // The encoded answer to this query exceeds the 512-byte UDP limit
        // (four 255-byte TXT strings). Without EDNS0, bind9 truncates the
        // datagram at 512 bytes MID-RECORD with TC=1 (RFC 1035 §4.2.2) —
        // a shape that is NOT decodable as a whole message. The client
        // must recover the TC flag from the intact 12-byte header and
        // retry over TCP, where the full answer arrives. (This exact wire
        // shape sat unverified until the bind9 interop: the pre-fix
        // client dropped the truncated datagram and timed out — the
        // documented TCP fallback only ever fired against lego's own
        // server, whose clean zero-record TC response IS decodable.)
        DnsMessage response = client.query("bigtxt." + ZONE + ".", RecordType.TXT);
        assertThat(response.header().rCode()).isEqualTo(ResponseCode.NOERROR);
        assertThat(response.header().tc())
                .as("the TCP retry answered in full").isFalse();
        assertThat(response.answers()).hasSize(1);
        TxtRecord txt = (TxtRecord) response.answers().get(0).rdata();
        assertThat(txt.strings()).containsExactly(CHUNK, CHUNK, CHUNK, CHUNK);
    }

    @Test
    void testEdnsOptInAdditionalSection() throws Exception {
        // An OPT pseudo-record in the additional section (RFC 6891):
        // declares a 4096-byte UDP buffer, so the same big TXT answer that
        // truncates without EDNS is delivered whole over UDP (no TC). A
        // malformed OPT would make bind9 refuse the exchange, so this
        // asserts the OPT encoding end to end.
        DnsMessage query = DnsMessage.builder()
                .id(ThreadLocalRandom.current().nextInt(0, 65536))
                .rd(true)
                .addQuestion(DnsQuestion.of("bigtxt." + ZONE + ".", RecordType.TXT))
                .addAdditional(DnsRecord.of(DnsName.ROOT, 0, OptRecord.of(4096, false)))
                .build();
        DnsMessage response = client.query(query);
        assertThat(response.header().rCode()).isEqualTo(ResponseCode.NOERROR);
        assertThat(response.header().tc()).isFalse();
        assertThat(response.header().id()).isEqualTo(query.header().id());
        assertThat(response.answers()).hasSize(1);
        TxtRecord txt = (TxtRecord) response.answers().get(0).rdata();
        assertThat(txt.strings()).containsExactly(CHUNK, CHUNK, CHUNK, CHUNK);
    }
}
