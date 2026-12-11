package ssg.legoflow.network.dns.server;

import org.junit.jupiter.api.*;
import ssg.legoflow.network.dns.protocol.DnsFormatException;
import ssg.legoflow.network.dns.protocol.DnsName;
import ssg.legoflow.network.dns.protocol.DnsRecord;
import ssg.legoflow.network.dns.protocol.RecordType;
import ssg.legoflow.network.dns.rdata.MxRecord;
import ssg.legoflow.network.dns.rdata.SoaRecord;
import ssg.legoflow.network.dns.rdata.SrvRecord;
import ssg.legoflow.network.dns.rdata.TxtRecord;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;

import static org.assertj.core.api.Assertions.*;

/**
 * Content-verification for {@link ZoneFile}: the existing suites assert
 * {@code isNotNull()} on the parsed zone, which passes even when the SOA
 * line is silently skipped (the following A record then creates the zone
 * with a synthetic default SOA). These tests assert the PARSED VALUES.
 *
 * <p>Regression: the SOA field-count guard was inverted
 * ({@code if (idx + 6 < parts.length) continue;}) — every well-formed SOA
 * line was dropped and every malformed one crashed with
 * {@code ArrayIndexOutOfBoundsException}.
 */
@Timeout(10)
class ZoneFileParseContentTest {

    private static final String SOA =
            "@ IN SOA ns1.example.com. admin.example.com. 2024010100 3600 900 604800 86400";

    @Test
    void soaFieldsFromSingleLineAreParsed() {
        var parsed = ZoneFile.parse("$ORIGIN example.com.\n$TTL 3600\n" + SOA + "\nwww IN A 1.2.3.4\n");
        SoaRecord soa = parsed.soa();
        assertThat(soa.mname()).isEqualTo(DnsName.of("ns1.example.com."));
        assertThat(soa.rname()).isEqualTo(DnsName.of("admin.example.com."));
        assertThat(soa.serial()).isEqualTo(2024010100L);
        assertThat(soa.refresh()).isEqualTo(3600);
        assertThat(soa.retry()).isEqualTo(900);
        assertThat(soa.expire()).isEqualTo(604800);
        assertThat(soa.minimum()).isEqualTo(86400);
    }

    @Test
    void soaWithParensIsParsed() {
        var parsed = ZoneFile.parse("""
                $ORIGIN example.com.
                @ IN SOA ns1.example.com. admin.example.com. (
                        2024010100 ; serial
                        3600       ; refresh
                        900        ; retry
                        604800     ; expire
                        86400      ; minimum
                )
                www IN A 1.2.3.4
                """);
        SoaRecord soa = parsed.soa();
        assertThat(soa.serial()).isEqualTo(2024010100L);
        assertThat(soa.refresh()).isEqualTo(3600);
        assertThat(soa.retry()).isEqualTo(900);
        assertThat(soa.expire()).isEqualTo(604800);
        assertThat(soa.minimum()).isEqualTo(86400);
    }

    @Test
    void soaRelativeNamesAreQualifiedWithOrigin() {
        var parsed = ZoneFile.parse("$ORIGIN example.com.\n@ IN SOA ns1 admin 2024010100 3600 900 604800 86400\nwww IN A 1.2.3.4\n");
        assertThat(parsed.soa().mname()).isEqualTo(DnsName.of("ns1.example.com."));
        assertThat(parsed.soa().rname()).isEqualTo(DnsName.of("admin.example.com."));
    }

    @Test
    void malformedSoaThrows() {
        // fewer than the 7 required fields: a loud parse error, not a silent skip
        assertThatThrownBy(() -> ZoneFile.parse("$ORIGIN example.com.\n@ IN SOA ns1.example.com. 1 3600\n"))
                .isInstanceOf(DnsFormatException.class)
                .hasMessageContaining("Malformed SOA");
    }

    @Test
    void unknownRecordTypeIsSkipped() {
        var parsed = ZoneFile.parse("$ORIGIN example.com.\n" + SOA + "\nwww IN A 1.2.3.4\nwww IN FOO 1.2.3.4\n");
        // SOA + A only — the unknown type is dropped
        assertThat(parsed.allRecords()).hasSize(2);
        assertThat(parsed.allRecords()).extracting(DnsRecord::type)
                .containsExactlyInAnyOrder(RecordType.SOA, RecordType.A);
        assertThat(parsed.lookup(DnsName.of("www.example.com."), RecordType.A)).hasSize(1);
    }

    @Test
    void ioFailureIsWrappedInDnsFormatException() {
        var reader = new BufferedReader(new Reader() {
            @Override
            public int read(char[] cbuf, int off, int len) throws IOException {
                throw new IOException("disk on fire");
            }

            @Override
            public void close() {
            }
        });
        assertThatThrownBy(() -> ZoneFile.parse(reader))
                .isInstanceOf(DnsFormatException.class)
                .hasMessageContaining("Failed to read zone file");
    }

    @Test
    void perRecordTtlAndImplicitNameInherit() {
        var parsed = ZoneFile.parse("$ORIGIN example.com.\n$TTL 3600\n" + SOA +
                "\nwww 7200 IN A 1.2.3.4\nIN A 5.6.7.8\n");
        var a = parsed.lookup(DnsName.of("www.example.com."), RecordType.A);
        assertThat(a).hasSize(2);
        assertThat(a).extracting(DnsRecord::ttl).containsExactlyInAnyOrder(7200L, 3600L);
    }

    @Test
    void defaultTtlTimeSuffixes() {
        var parsed = ZoneFile.parse("$ORIGIN example.com.\n$TTL 1h30m\n" + SOA + "\nwww IN A 1.2.3.4\n");
        var a = parsed.lookup(DnsName.of("www.example.com."), RecordType.A);
        assertThat(a).hasSize(1);
        assertThat(a.get(0).ttl()).isEqualTo(5400L); // 1h30m
    }

    @Test
    void txtQuotedPartsAreJoined() {
        var parsed = ZoneFile.parse("$ORIGIN example.com.\n" + SOA +
                "\n@ IN TXT \"v=spf1\" \"include:_spf.example.com\"\n");
        var txt = parsed.lookup(DnsName.of("example.com."), RecordType.TXT);
        assertThat(txt).hasSize(1);
        assertThat(((TxtRecord) txt.get(0).rdata()).text())
                .isEqualTo("v=spf1 include:_spf.example.com");
    }

    /** A zone whose FIRST record is of each type creates the zone with the
     * synthetic default SOA; the (later) SOA line must not replace it. */
    @Test
    void recordBeforeSoaCreatesDefaultZone() {
        String[] lines = {
                "www IN A 1.2.3.4",
                "ipv6 IN AAAA 2001:db8::1",
                "www IN NS ns1.example.com.",
                "alias IN CNAME www.example.com.",
                "@ IN MX 10 mail.example.com.",
                "@ IN TXT \"v=spf1 -all\"",
                "_sip._tcp IN SRV 10 60 5060 sip.example.com.",
                "@ IN PTR example.com.",
                "@ IN CAA 0 issue \"ca.example.com\"",
        };
        DnsName[] owners = {
                DnsName.of("www.example.com."),
                DnsName.of("ipv6.example.com."),
                DnsName.of("www.example.com."),
                DnsName.of("alias.example.com."),
                DnsName.of("example.com."),
                DnsName.of("example.com."),
                DnsName.of("_sip._tcp.example.com."),
                DnsName.of("example.com."),
                DnsName.of("example.com."),
        };
        RecordType[] types = {
                RecordType.A, RecordType.AAAA, RecordType.NS, RecordType.CNAME,
                RecordType.MX, RecordType.TXT, RecordType.SRV, RecordType.PTR, RecordType.CAA,
        };
        for (int i = 0; i < lines.length; i++) {
            var parsed = ZoneFile.parse("$ORIGIN example.com.\n" + lines[i] + "\n" + SOA + "\n");
            assertThat(parsed.soa().mname()).as(lines[i])
                    .isEqualTo(DnsName.of("ns1.example.com.")); // synthetic default
            assertThat(parsed.lookup(owners[i], types[i])).as(lines[i]).isNotEmpty();
        }
    }

    @Test
    void shortAndTypelessLinesAreSkipped() {
        var parsed = ZoneFile.parse("$ORIGIN example.com.\n" + SOA +
                "\nbareword\n" +
                "www 3600 IN\n" +
                "www IN A 1.2.3.4\n");
        assertThat(parsed.lookup(DnsName.of("www.example.com."), RecordType.A)).hasSize(1);
    }

    @Test
    void typeKeywordLineUsesLastName() {
        // a line whose first field is a record TYPE inherits the last name;
        // the rdata follows the type directly (3 fields: type, rdata, padding)
        var parsed = ZoneFile.parse("$ORIGIN example.com.\n" + SOA +
                "\nwww IN A 1.2.3.4\n" +
                "A 5.6.7.8 x\n");
        var a = parsed.lookup(DnsName.of("www.example.com."), RecordType.A);
        assertThat(a).hasSize(2);
        assertThat(a).extracting(r -> ((ssg.legoflow.network.dns.rdata.ARecord) r.rdata()).address().getHostAddress())
                .containsExactlyInAnyOrder("1.2.3.4", "5.6.7.8");
    }

    @Test
    void implicitNameBeforeAnyNamedRecordUsesOrigin() {
        var parsed = ZoneFile.parse("$ORIGIN example.com.\nIN A 1.2.3.4\n" + SOA + "\n");
        assertThat(parsed.lookup(DnsName.of("example.com."), RecordType.A)).hasSize(1);
    }

    @Test
    void ttlUnknownSuffixFallsBackToValue() {
        var parsed = ZoneFile.parse("$ORIGIN example.com.\n$TTL 3600x\n" + SOA + "\nwww IN A 1.2.3.4\n");
        assertThat(parsed.lookup(DnsName.of("www.example.com."), RecordType.A).get(0).ttl())
                .isEqualTo(3600L);
    }

    @Test
    void mxAndSrvFieldsAreParsed() {
        var parsed = ZoneFile.parse("$ORIGIN example.com.\n" + SOA +
                "\n@ IN MX 10 mail.example.com.\n" +
                "_sip._tcp IN SRV 10 60 5060 sip.example.com.\n");
        var mx = parsed.lookup(DnsName.of("example.com."), RecordType.MX).get(0);
        assertThat(((MxRecord) mx.rdata()).preference()).isEqualTo(10);
        assertThat(((MxRecord) mx.rdata()).exchange()).isEqualTo(DnsName.of("mail.example.com."));

        var srv = parsed.lookup(DnsName.of("_sip._tcp.example.com."), RecordType.SRV).get(0);
        SrvRecord s = (SrvRecord) srv.rdata();
        assertThat(s.priority()).isEqualTo(10);
        assertThat(s.weight()).isEqualTo(60);
        assertThat(s.port()).isEqualTo(5060);
        assertThat(s.target()).isEqualTo(DnsName.of("sip.example.com."));
    }
}
