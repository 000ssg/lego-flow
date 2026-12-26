package ssg.legoflow.network.ldap.codec;

import ssg.legoflow.network.common.asn1.Asn1ContextSpecific;
import ssg.legoflow.network.common.asn1.Asn1OctetString;
import ssg.legoflow.network.common.asn1.Asn1Sequence;
import ssg.legoflow.network.common.asn1.Asn1Type;
import ssg.legoflow.network.ldap.filter.SearchFilter;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * BER round-trips for every search filter type (RFC 4511 §4.5.1) through
 * {@link LdapFilterCodec}, plus the malformed-input rejection branches.
 */
class LdapFilterCodecRoundTripTest {

    private static SearchFilter roundTrip(SearchFilter filter) {
        Asn1Type encoded = LdapFilterCodec.encode(filter);
        assertThat(encoded).isInstanceOf(Asn1ContextSpecific.class);
        assertThat(((Asn1ContextSpecific) encoded).tagNumber()).isEqualTo(filter.tagNumber());
        return LdapFilterCodec.decode(encoded);
    }

    // ---- round-trips: all 9 filter types ----

    @Test
    void andRoundTrip() {
        var filter = SearchFilter.and(
                new SearchFilter.EqualityMatch("cn", "test".getBytes(StandardCharsets.UTF_8)),
                new SearchFilter.Present("mail"));
        assertThat(roundTrip(filter)).isEqualTo(filter);
    }

    @Test
    void orRoundTrip() {
        var filter = SearchFilter.or(
                new SearchFilter.EqualityMatch("cn", "a".getBytes(StandardCharsets.UTF_8)),
                new SearchFilter.EqualityMatch("cn", "b".getBytes(StandardCharsets.UTF_8)));
        assertThat(roundTrip(filter)).isEqualTo(filter);
    }

    @Test
    void notRoundTrip() {
        var filter = SearchFilter.not(new SearchFilter.EqualityMatch("status", "active".getBytes(StandardCharsets.UTF_8)));
        assertThat(roundTrip(filter)).isEqualTo(filter);
    }

    @Test
    void equalityRoundTrip() {
        var filter = new SearchFilter.EqualityMatch("sn", "smith".getBytes(StandardCharsets.UTF_8));
        assertThat(roundTrip(filter)).isEqualTo(filter);
    }

    @Test
    void substringsAllComponentsRoundTrip() {
        var filter = new SearchFilter.Substrings("cn", "a", List.of("b", "c"), "d");
        assertThat(roundTrip(filter)).isEqualTo(filter);
    }

    @Test
    void substringsAnyOnlyRoundTrip() {
        var filter = new SearchFilter.Substrings("cn", null, List.of("x"), null);
        assertThat(roundTrip(filter)).isEqualTo(filter);
    }

    @Test
    void substringsFinalOnlyRoundTrip() {
        var filter = new SearchFilter.Substrings("cn", null, List.of(), "tail");
        assertThat(roundTrip(filter)).isEqualTo(filter);
    }

    @Test
    void greaterOrEqualRoundTrip() {
        var filter = new SearchFilter.GreaterOrEqual("age", "25".getBytes(StandardCharsets.UTF_8));
        assertThat(roundTrip(filter)).isEqualTo(filter);
    }

    @Test
    void lessOrEqualRoundTrip() {
        var filter = new SearchFilter.LessOrEqual("age", "65".getBytes(StandardCharsets.UTF_8));
        assertThat(roundTrip(filter)).isEqualTo(filter);
    }

    @Test
    void presentRoundTrip() {
        var filter = new SearchFilter.Present("mail");
        assertThat(roundTrip(filter)).isEqualTo(filter);
    }

    @Test
    void approxRoundTrip() {
        var filter = new SearchFilter.ApproxMatch("cn", "te st".getBytes(StandardCharsets.UTF_8));
        assertThat(roundTrip(filter)).isEqualTo(filter);
    }

    @Test
    void extensibleFullRoundTrip() {
        var filter = new SearchFilter.ExtensibleMatch(
                "2.5.13.12", "cn", "x".getBytes(StandardCharsets.UTF_8), true);
        assertThat(roundTrip(filter)).isEqualTo(filter);
    }

    @Test
    void extensibleMinimalRoundTrip() {
        // no matching rule, no attribute, dnAttributes=false
        var filter = new SearchFilter.ExtensibleMatch(null, null, "x".getBytes(StandardCharsets.UTF_8), false);
        assertThat(roundTrip(filter)).isEqualTo(filter);
    }

    // ---- decode: malformed input rejection ----

    @Test
    void decodeRejectsNonContextSpecific() {
        assertThatThrownBy(() -> LdapFilterCodec.decode(Asn1OctetString.of("x")))
                .isInstanceOf(LdapCodecException.class)
                .hasMessageContaining("Expected context-specific tagged filter");
    }

    @Test
    void notWithoutInnerFilterThrows() {
        var element = new Asn1ContextSpecific(2, true, null, null);
        assertThatThrownBy(() -> LdapFilterCodec.decode(element))
                .isInstanceOf(LdapCodecException.class)
                .hasMessageContaining("NOT filter has no inner filter");
    }

    @Test
    void equalityWithOneChildThrows() {
        var element = Asn1ContextSpecific.implicitConstructed(3,
                Asn1Sequence.of(Asn1OctetString.of("cn")));
        assertThatThrownBy(() -> LdapFilterCodec.decode(element))
                .isInstanceOf(LdapCodecException.class)
                .hasMessageContaining("EqualityMatch requires 2 elements");
    }

    @Test
    void substringsWithOneChildThrows() {
        var element = Asn1ContextSpecific.implicitConstructed(4,
                Asn1Sequence.of(Asn1OctetString.of("cn")));
        assertThatThrownBy(() -> LdapFilterCodec.decode(element))
                .isInstanceOf(LdapCodecException.class)
                .hasMessageContaining("SubstringFilter requires 2 elements");
    }

    @Test
    void greaterOrEqualWithOneChildThrows() {
        var element = Asn1ContextSpecific.implicitConstructed(5,
                Asn1Sequence.of(Asn1OctetString.of("age")));
        assertThatThrownBy(() -> LdapFilterCodec.decode(element))
                .isInstanceOf(LdapCodecException.class)
                .hasMessageContaining("GreaterOrEqual requires 2 elements");
    }

    @Test
    void lessOrEqualWithOneChildThrows() {
        var element = Asn1ContextSpecific.implicitConstructed(6,
                Asn1Sequence.of(Asn1OctetString.of("age")));
        assertThatThrownBy(() -> LdapFilterCodec.decode(element))
                .isInstanceOf(LdapCodecException.class)
                .hasMessageContaining("LessOrEqual requires 2 elements");
    }

    @Test
    void approxWithOneChildThrows() {
        var element = Asn1ContextSpecific.implicitConstructed(8,
                Asn1Sequence.of(Asn1OctetString.of("cn")));
        assertThatThrownBy(() -> LdapFilterCodec.decode(element))
                .isInstanceOf(LdapCodecException.class)
                .hasMessageContaining("ApproxMatch requires 2 elements");
    }

    @Test
    void presentWithoutContentThrows() {
        var element = new Asn1ContextSpecific(7, false, null, null);
        assertThatThrownBy(() -> LdapFilterCodec.decode(element))
                .isInstanceOf(LdapCodecException.class)
                .hasMessageContaining("Present filter has no content");
    }

    @Test
    void extensibleWithoutMatchValueThrows() {
        var element = Asn1ContextSpecific.implicitConstructed(9,
                Asn1Sequence.of(Asn1ContextSpecific.implicit(1, "2.5.13.12".getBytes(StandardCharsets.UTF_8))));
        assertThatThrownBy(() -> LdapFilterCodec.decode(element))
                .isInstanceOf(LdapCodecException.class)
                .hasMessageContaining("ExtensibleMatch missing matchValue");
    }

    @Test
    void unknownFilterTagThrows() {
        var element = Asn1ContextSpecific.implicitConstructed(10, Asn1Sequence.of());
        assertThatThrownBy(() -> LdapFilterCodec.decode(element))
                .isInstanceOf(LdapCodecException.class)
                .hasMessageContaining("Unknown filter tag: 10");
    }

    // ---- wire-form pins: golden vectors from reference evidence ----
    //
    // The round-trip tests above are NOT proof of wire correctness:
    // encode and decode in the same codebase agree with each other even
    // when the byte layout deviates from what real servers accept (the
    // wrapped-SEQUENCE filter forms passed every round-trip while
    // OpenLDAP refused them). These pins hold the exact bytes the
    // reference client sends / the reference server parses.

    private static byte[] berBytes(Asn1Type type) {
        var buffer = ssg.legoflow.network.common.ber.BerEncoder.encode(type);
        byte[] bytes = new byte[buffer.remaining()];
        buffer.get(bytes);
        return bytes;
    }

    @Test
    void equalityWireFormMatchesReferenceCapture() {
        // Golden vector: the exact bytes the ldap3 reference client sent
        // for (objectClass=dcObject) against osixia/openldap (live capture)
        // — and the form libldap produces (put_simple_filter:
        // ber_printf "t{soN}" — the [3] tag itself, then the two bare
        // assertion components, no wrapping SEQUENCE). OpenLDAP's
        // get_ava (ber_scanf "{mm}") parses exactly that.
        byte[] wire = berBytes(LdapFilterCodec.encode(
                SearchFilter.equalityMatch("objectClass", "dcObject")));
        assertThat(wire).isEqualTo(new byte[] {
                (byte) 0xA3, 0x17,
                0x04, 0x0B, 'o', 'b', 'j', 'e', 'c', 't', 'C', 'l', 'a', 's', 's',
                0x04, 0x08, 'd', 'c', 'O', 'b', 'j', 'e', 'c', 't'
        });
    }

    @Test
    void andWireFormIsFlatSequenceOf() {
        // (objectClass=*)(dc=*) → [0] with the two present filters DIRECTLY
        // inside (RFC 4511: and [0] SEQUENCE OF Filter — IMPLICIT tag
        // replacement). OpenLDAP's get_filter_list skips the [0] header and
        // iterates filter elements; a wrapping SEQUENCE is an unknown filter
        // tag, silently skipped as SLAPD_COMPARE_UNDEFINED (zero entries,
        // no error — the failure mode that hid this deviation).
        byte[] wire = berBytes(LdapFilterCodec.encode(
                SearchFilter.and(
                        new SearchFilter.Present("objectClass"),
                        new SearchFilter.Present("dc"))));
        assertThat(wire).isEqualTo(new byte[] {
                (byte) 0xA0, 0x11,
                (byte) 0x87, 0x0B, 'o', 'b', 'j', 'e', 'c', 't', 'C', 'l', 'a', 's', 's',
                (byte) 0x87, 0x02, 'd', 'c'
        });
    }

    @Test
    void extensibleWireFormIsFlat() {
        // (2.5.13.2:dc=example) → [9] with the [1]/[2]/[3] components
        // DIRECTLY inside — the libldap layout (ber_printf "t{...N}") and
        // the OpenLDAP get_mra parse (ber_scanf "{t" then the bare
        // elements). The RFC 4511 EXTENSIBLE OPTIONAL field list is flat.
        byte[] wire = berBytes(LdapFilterCodec.encode(
                new SearchFilter.ExtensibleMatch(
                        "2.5.13.2", "dc", "example".getBytes(StandardCharsets.UTF_8), false)));
        assertThat(wire).isEqualTo(new byte[] {
                (byte) 0xA9, 0x17,
                (byte) 0x81, 0x08, '2', '.', '5', '.', '1', '3', '.', '2',
                (byte) 0x82, 0x02, 'd', 'c',
                (byte) 0x83, 0x07, 'e', 'x', 'a', 'm', 'p', 'l', 'e'
        });
    }
}
