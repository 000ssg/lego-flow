package ssg.legoflow.coap.protocol;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
/**
 * Tests for {@link CoapOption}.
 *
 * @since 0.1.0
 */
class CoapOptionTest {

    @Test
    void testUriPathFactory() {
        var option = CoapOption.uriPath("sensors");

        assertThat(option.number()).isEqualTo(CoapOption.URI_PATH);
        assertThat(option.asString()).isEqualTo("sensors");
    }

    @Test
    void testContentFormatFactory() {
        var option = CoapOption.contentFormat(ContentFormat.APPLICATION_JSON.value());

        assertThat(option.number()).isEqualTo(CoapOption.CONTENT_FORMAT);
        assertThat(option.asInt()).isEqualTo(50);
    }

    @Test
    void testEtagFactory() {
        var etag = new byte[]{0x01, 0x02, 0x03};
        var option = CoapOption.etag(etag);

        assertThat(option.number()).isEqualTo(CoapOption.ETAG);
        assertThat(option.value()).containsExactly(0x01, 0x02, 0x03);
    }

    @Test
    void testAsInt() {
        var option = new CoapOption(CoapOption.URI_PORT, new byte[]{0x1F, (byte) 0x90}); // 8080

        assertThat(option.asInt()).isEqualTo(8080);
    }

    @Test
    void testAsLong() {
        var option = CoapOption.maxAge(86400);

        assertThat(option.asLong()).isEqualTo(86400L);
    }

    @Test
    void testEncodeUintZero() {
        var option = CoapOption.contentFormat(0);

        // Zero encodes as empty byte array
        assertThat(option.value()).isEmpty();
        assertThat(option.asInt()).isZero();
    }

    @Test
    void testDefensiveCopy() {
        var value = new byte[]{0x01, 0x02};
        var option = new CoapOption(CoapOption.ETAG, value);

        // Modify original
        value[0] = (byte) 0xFF;

        // Option should be unchanged
        assertThat(option.value()[0]).isEqualTo((byte) 0x01);
    }

    @Test
    void testNegativeNumberThrows() {
        assertThatThrownBy(() -> new CoapOption(-1, new byte[0]))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void testRemainingFactoryMethods() {
        assertThat(CoapOption.uriHost("example.com").number()).isEqualTo(CoapOption.URI_HOST);
        assertThat(CoapOption.uriHost("example.com").asString()).isEqualTo("example.com");
        assertThat(CoapOption.uriPort(5683).number()).isEqualTo(CoapOption.URI_PORT);
        assertThat(CoapOption.uriPort(5683).asInt()).isEqualTo(5683);
        assertThat(CoapOption.locationQuery("q=1").number()).isEqualTo(CoapOption.LOCATION_QUERY);
        assertThat(CoapOption.proxyUri("coap://x/y").number()).isEqualTo(CoapOption.PROXY_URI);
        assertThat(CoapOption.proxyScheme("coaps").number()).isEqualTo(CoapOption.PROXY_SCHEME);
        assertThat(CoapOption.ifMatch(new byte[]{1, 2}).number()).isEqualTo(CoapOption.IF_MATCH);
        assertThat(CoapOption.size1(100).number()).isEqualTo(CoapOption.SIZE1);
        assertThat(CoapOption.size1(100).asInt()).isEqualTo(100);
        assertThat(CoapOption.size2(200).number()).isEqualTo(CoapOption.SIZE2);
        assertThat(CoapOption.size2(200).asInt()).isEqualTo(200);
    }

    @Test
    void testObjectContract() {
        var a = CoapOption.uriHost("x");
        var b = CoapOption.uriHost("x");
        var c = CoapOption.uriHost("y");
        assertThat(a).isEqualTo(a);   // this == o short-circuit
        assertThat(a).isEqualTo(b);
        assertThat(a.hashCode()).isEqualTo(b.hashCode());
        assertThat(a).isNotEqualTo(c);
        assertThat(a).isNotEqualTo(null);
        assertThat(a.toString()).contains("CoapOption");
    }
}
