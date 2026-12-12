package ssg.legoflow.network.dns.client;

import org.junit.jupiter.api.*;
import ssg.legoflow.network.dns.protocol.DnsName;
import ssg.legoflow.network.dns.protocol.DnsRecord;
import ssg.legoflow.network.dns.rdata.PtrRecord;
import ssg.legoflow.network.dns.server.AuthoritativeZone;
import ssg.legoflow.network.dns.server.DnsServer;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;

import static org.assertj.core.api.Assertions.*;

/**
 * {@link DnsLookup} convenience API against a self-started authoritative
 * server: MX/SRV sorting, TXT, and reverse lookups (IPv4 in-addr.arpa +
 * IPv6 ip6.arpa per RFC 3596).
 */
@Timeout(30)
class DnsLookupE2ETest {

    private static DnsServer server;
    private static DnsLookup lookup;

    @BeforeAll
    static void start() throws Exception {
        server = new DnsServer(new InetSocketAddress("127.0.0.1", 0));

        var zone = AuthoritativeZone.create("example.com.", "ns1.example.com.", "admin.example.com.",
                1, 3600, 600, 86400, 3600);
        zone.addA("www.example.com.", 60, "10.0.0.1");
        zone.addAAAA("v6.example.com.", 60, "2001:db8::1");
        // deliberately added in REVERSE preference order — the lookup must sort
        zone.addMX("example.com.", 60, 10, "mx1.example.com.");
        zone.addMX("example.com.", 60, 5, "mx2.example.com.");
        zone.addSRV("_sip._tcp.example.com.", 60, 10, 1, 5060, "sip1.example.com.");
        zone.addSRV("_sip._tcp.example.com.", 60, 5, 1, 5060, "sip2.example.com.");
        zone.addTXT("txt.example.com.", 60, "v=spf1 -all");
        server.addZone(zone);

        var v4arpa = AuthoritativeZone.create("in-addr.arpa.", "ns1.in-addr.arpa.", "admin.in-addr.arpa.",
                1, 3600, 600, 86400, 3600);
        v4arpa.addRecord(DnsRecord.of("1.0.0.10.in-addr.arpa.", 60,
                PtrRecord.of("www.example.com.")));
        server.addZone(v4arpa);

        var v6arpa = AuthoritativeZone.create("ip6.arpa.", "ns1.ip6.arpa.", "admin.ip6.arpa.",
                1, 3600, 600, 86400, 3600);
        // RFC 3596 reverse nibble name of 2001:db8::1
        v6arpa.addRecord(DnsRecord.of(
                "1.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.8.b.d.0.1.0.0.2.ip6.arpa.",
                60, PtrRecord.of("v6.example.com.")));
        server.addZone(v6arpa);

        server.start();
        lookup = new DnsLookup(server.boundAddress(), Duration.ofSeconds(5));
    }

    @AfterAll
    static void stop() throws Exception {
        server.close();
    }

    @Test
    void resolveA() throws Exception {
        var result = lookup.resolveA("www.example.com");
        assertThat(result).hasSize(1);
        assertThat(result.get(0).getHostAddress()).isEqualTo("10.0.0.1");
    }

    @Test
    void resolveAAAA() throws Exception {
        var result = lookup.resolveAAAA("v6.example.com");
        assertThat(result).hasSize(1);
        assertThat(result.get(0).getAddress()).isEqualTo(hex("2001:0db8::1"));
    }

    @Test
    void lookupMxSortedByPreference() throws Exception {
        var result = lookup.lookupMx("example.com");
        assertThat(result).hasSize(2);
        // added 10-then-5, must come back 5-first
        assertThat(result.get(0).preference()).isEqualTo(5);
        assertThat(result.get(0).exchange()).isEqualTo(DnsName.of("mx2.example.com."));
        assertThat(result.get(1).preference()).isEqualTo(10);
    }

    @Test
    void lookupSrvSortedByPriority() throws Exception {
        var result = lookup.lookupSrv("_sip._tcp.example.com");
        assertThat(result).hasSize(2);
        assertThat(result.get(0).priority()).isEqualTo(5);
        assertThat(result.get(0).target()).isEqualTo(DnsName.of("sip2.example.com."));
        assertThat(result.get(1).priority()).isEqualTo(10);
    }

    @Test
    void lookupTxt() throws Exception {
        var result = lookup.lookupTxt("txt.example.com");
        assertThat(result).containsExactly("v=spf1 -all");
    }

    @Test
    void reverseLookupIpv4() throws Exception {
        var addr = (Inet4Address) InetAddress.getByAddress(new byte[]{10, 0, 0, 1});
        var result = lookup.reverseLookup(addr);
        assertThat(result).containsExactly(DnsName.of("www.example.com."));
    }

    @Test
    void reverseLookupIpv6() throws Exception {
        var addr = (Inet6Address) InetAddress.getByAddress(
                hex("2001:0db8:0000:0000:0000:0000:0000:0001"));
        var result = lookup.reverseLookup(addr);
        assertThat(result).containsExactly(DnsName.of("v6.example.com."));
    }

    private static byte[] hex(String ip) throws Exception {
        return InetAddress.getByName(ip).getAddress();
    }
}
