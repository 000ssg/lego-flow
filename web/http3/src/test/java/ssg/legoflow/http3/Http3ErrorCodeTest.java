package ssg.legoflow.http3;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import static org.assertj.core.api.Assertions.*;

/**
 * Tests for the HTTP/3 error-code registry (RFC 9114 section 8, RFC 9204):
 * wire-code round trips for every constant and the unknown-code arm.
 */
class Http3ErrorCodeTest {

    @ParameterizedTest
    @EnumSource(Http3ErrorCode.class)
    void testFromCodeRoundTrip(Http3ErrorCode error) {
        assertThat(Http3ErrorCode.fromCode(error.code())).isEqualTo(error);
    }

    @Test
    void testCodeValues() {
        assertThat(Http3ErrorCode.H3_NO_ERROR.code()).isEqualTo(0x100);
        assertThat(Http3ErrorCode.H3_VERSION_FALLBACK.code()).isEqualTo(0x110);
        assertThat(Http3ErrorCode.QPACK_DECOMPRESSION_FAILED.code()).isEqualTo(0x200);
        assertThat(Http3ErrorCode.QPACK_DECODER_STREAM_ERROR.code()).isEqualTo(0x202);
    }

    @Test
    void testAllCodesDistinct() {
        var codes = java.util.Arrays.stream(Http3ErrorCode.values())
                .map(Http3ErrorCode::code)
                .toList();
        assertThat(codes).doesNotHaveDuplicates();
    }

    @Test
    void testFromCodeUnknownThrows() {
        assertThatThrownBy(() -> Http3ErrorCode.fromCode(0x1FF))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("0x1ff");
    }
}
