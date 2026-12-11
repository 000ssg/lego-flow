package ssg.legoflow.network.dns.rdata;

import org.junit.jupiter.api.*;
import ssg.legoflow.network.dns.protocol.DnsName;
import ssg.legoflow.network.dns.protocol.RecordType;

import java.time.Instant;
import java.util.Arrays;
import java.util.Set;

import static org.assertj.core.api.Assertions.*;

/**
 * Value semantics of the hand-rolled {@code equals}/{@code hashCode}
 * (these classes are NOT records because their RDATA carries arrays) and
 * the derived accessors.
 */
@Timeout(10)
class RDataEqualityTest {

    private static final byte[] SIG = {1, 2, 3, 4};
    private static final DnsName SIGNER = DnsName.of("example.com.");

    private static final Instant EXPIRY = Instant.now().plusSeconds(3600);
    private static final Instant INCEPTION = Instant.now().minusSeconds(3600);

    private static RrsigRecord rrsig(int keyTag) {
        return new RrsigRecord(RecordType.A, 8, 3, 300, EXPIRY, INCEPTION, keyTag, SIGNER, SIG.clone());
    }

    @Test
    void rrsigEqualsHashCodeAndTemporalValidity() {
        var r1 = rrsig(1234);
        var r2 = rrsig(1234);
        assertThat(r1).isEqualTo(r2).hasSameHashCodeAs(r2);
        assertThat(r1).isNotEqualTo(rrsig(1235));
        assertThat(r1).isNotEqualTo("not an rrsig");

        assertThat(r1.isTemporallyValid()).isTrue();
        var expired = new RrsigRecord(RecordType.A, 8, 3, 300,
                EXPIRY.minusSeconds(3601), INCEPTION.minusSeconds(1),
                1234, SIGNER, SIG);
        assertThat(expired.isTemporallyValid()).isFalse();
        var notYet = new RrsigRecord(RecordType.A, 8, 3, 300,
                EXPIRY.plusSeconds(3600), EXPIRY,
                1234, SIGNER, SIG);
        assertThat(notYet.isTemporallyValid()).isFalse();
    }

    @Test
    void nsec3OptOutFlagAndEquality() {
        byte[] salt = {1, 2};
        byte[] hash = new byte[20];
        var types = Set.of(RecordType.A, RecordType.NS);
        var optOut = new Nsec3Record(1, Nsec3Record.FLAG_OPT_OUT, 10, salt, hash, types);
        assertThat(optOut.isOptOut()).isTrue();
        assertThat(optOut)
                .isEqualTo(new Nsec3Record(1, Nsec3Record.FLAG_OPT_OUT, 10, salt.clone(), hash.clone(), types))
                .hasSameHashCodeAs(optOut);
        assertThat(optOut).isNotEqualTo(new Nsec3Record(1, 0, 10, salt, hash, types));
        assertThat(new Nsec3Record(1, 0, 10, salt, hash, types).isOptOut()).isFalse();
    }

    @Test
    void dsRecordEqualsHashCode() {
        byte[] digest = new byte[32];
        Arrays.fill(digest, (byte) 7);
        var d1 = new DsRecord(1234, 8, DsRecord.DIGEST_SHA256, digest);
        assertThat(d1).isEqualTo(new DsRecord(1234, 8, DsRecord.DIGEST_SHA256, digest.clone()))
                .hasSameHashCodeAs(d1);
        assertThat(d1).isNotEqualTo(new DsRecord(1235, 8, DsRecord.DIGEST_SHA256, digest));
    }

    @Test
    void dnskeyRecordEqualsHashCode() {
        byte[] key = {3, 1, 0, 1, 2, 3};
        var k1 = new DnskeyRecord(257, 3, 8, key);
        assertThat(k1).isEqualTo(new DnskeyRecord(257, 3, 8, key.clone()))
                .hasSameHashCodeAs(k1);
        assertThat(k1).isNotEqualTo(new DnskeyRecord(256, 3, 8, key));
    }
}
