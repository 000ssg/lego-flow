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
}
