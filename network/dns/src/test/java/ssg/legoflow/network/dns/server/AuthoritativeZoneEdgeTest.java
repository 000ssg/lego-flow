package ssg.legoflow.network.dns.server;

import org.junit.jupiter.api.*;
import ssg.legoflow.network.dns.protocol.DnsMessage;
import ssg.legoflow.network.dns.protocol.DnsName;
import ssg.legoflow.network.dns.protocol.DnsRecord;
import ssg.legoflow.network.dns.protocol.RecordType;
import ssg.legoflow.network.dns.protocol.ResponseCode;
import ssg.legoflow.network.dns.rdata.ARecord;
import ssg.legoflow.network.dns.rdata.CnameRecord;
import ssg.legoflow.network.dns.rdata.TxtRecord;

import static org.assertj.core.api.Assertions.*;

/**
 * Edge semantics of {@link AuthoritativeZone}: the within-zone guard on
 * {@code addRecord}, ANY lookups, the defensive copy returned for CNAME
 * lookups, and the FORMERR/REFUSED answers of {@code handleQuery}.
 */
@Timeout(10)
class AuthoritativeZoneEdgeTest {

    private static AuthoritativeZone zone() {
        var zone = AuthoritativeZone.create("example.com.", "ns1.example.com.", "admin.example.com.",
                1, 3600, 600, 86400, 3600);
        zone.addA("www.example.com.", 60, "10.0.0.1");
        zone.addTXT("www.example.com.", 60, "v=spf1 -all");
        return zone;
    }

    @Test
    void addRecordOutsideZoneThrows() {
        assertThatThrownBy(() -> zone().addRecord(
                DnsRecord.of("other.net.", 60, ARecord.of("1.2.3.4"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not within zone");
    }

    @Test
    void anyLookupReturnsAllTypesForTheName() {
        var all = zone().lookup(DnsName.of("www.example.com."), RecordType.ANY);
        assertThat(all).extracting(DnsRecord::type)
                .containsExactlyInAnyOrder(RecordType.A, RecordType.TXT);
    }

    @Test
    void cnameLookupReturnsDefensiveCopy() {
        var zone = zone();
        zone.addCNAME("alias.example.com.", 60, "www.example.com.");
        var names = DnsName.of("alias.example.com.");
        var first = zone.lookup(names, RecordType.CNAME);
        assertThat(first).hasSize(1);
        assertThat(((CnameRecord) first.get(0).rdata()).cname())
                .isEqualTo(DnsName.of("www.example.com."));
        // mutating the returned list must not affect the zone
        first.clear();
        assertThat(zone.lookup(names, RecordType.CNAME)).hasSize(1);
    }

    @Test
    void handleQueryWithoutQuestionIsFormErr() {
        var response = zone().handleQuery(DnsMessage.builder().id(7).build());
        assertThat(response.header().rCode()).isEqualTo(ResponseCode.FORMERR);
    }

    @Test
    void handleQueryOutsideZoneIsRefused() {
        var response = zone().handleQuery(DnsMessage.query("other.net", RecordType.A));
        assertThat(response.header().rCode()).isEqualTo(ResponseCode.REFUSED);
    }

    @Test
    void txtLookupKeepsStringOrder() {
        var zone = zone();
        zone.addTXT("multi.example.com.", 60, "first", "second");
        var txt = zone.lookup(DnsName.of("multi.example.com."), RecordType.TXT);
        assertThat(txt).hasSize(1);
        assertThat(((TxtRecord) txt.get(0).rdata()).strings()).containsExactly("first", "second");
    }
}
