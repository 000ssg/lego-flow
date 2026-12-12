package ssg.legoflow.network.syslog.transport;

import org.junit.jupiter.api.Test;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import static org.assertj.core.api.Assertions.*;

/**
 * L1 tests for the shared RFC 6587 frame decoder (enforce_dpdf Phase 3.4):
 * framing modes, auto-detection, and arbitrary chunk splitting at every
 * boundary (header digits, length delimiter, payload, LF).
 */
class SyslogFrameDecoderTest {

    /** RFC 6587 octet-counting frame for the given payload. */
    private static String octet(String payload) {
        return payload.length() + " " + payload;
    }

    private static List<String> decodeAll(SyslogFrameDecoder d, String data) {
        return d.append(ByteBuffer.wrap(data.getBytes(StandardCharsets.UTF_8))).stream()
                .map(b -> new String(b, StandardCharsets.UTF_8))
                .toList();
    }

    @Test
    void testOctetCountingSingleFrame() {
        var d = new SyslogFrameDecoder();
        assertThat(decodeAll(d, octet("<14>1 msg"))).containsExactly("<14>1 msg");
        assertThat(d.detectedMode()).isEqualTo(SyslogFrameDecoder.Mode.OCTET_COUNTING);
    }

    @Test
    void testOctetCountingSplitAtEveryBoundary() {
        // Frame "12 hello syslog" split as "1" | "2" | " " | "hello s" | "yslog".
        var d = new SyslogFrameDecoder();
        assertThat(octet("hello syslog")).isEqualTo("12 hello syslog");
        assertThat(d.append(ByteBuffer.wrap("1".getBytes()))).isEmpty();
        assertThat(d.append(ByteBuffer.wrap("2".getBytes()))).isEmpty();
        assertThat(d.append(ByteBuffer.wrap(" ".getBytes()))).isEmpty();
        assertThat(d.append(ByteBuffer.wrap("hello s".getBytes()))).isEmpty();
        assertThat(decodeAll(d, "yslog")).containsExactly("hello syslog");
    }

    @Test
    void testNonTransparentSplitAtLf() {
        var d = new SyslogFrameDecoder();
        assertThat(d.append(ByteBuffer.wrap("<14>1 - -".getBytes()))).isEmpty();
        assertThat(decodeAll(d, " app - - m1\n")).containsExactly("<14>1 - - app - - m1");
        assertThat(d.detectedMode()).isEqualTo(SyslogFrameDecoder.Mode.NON_TRANSPARENT);
    }

    @Test
    void testMultipleFramesInOneChunk() {
        var d = new SyslogFrameDecoder();
        assertThat(decodeAll(d, octet(" abcde") + octet(" fghijk")))
                .containsExactly(" abcde", " fghijk");
        // Mode is fixed per connection (RFC 6587) — still octet counting.
        assertThat(decodeAll(d, octet(" ok"))).containsExactly(" ok");
    }

    @Test
    void testZeroLengthOctetCountingFrame() {
        var d = new SyslogFrameDecoder();
        var frames = d.append(ByteBuffer.wrap((octet("") + octet("abcde")).getBytes(StandardCharsets.UTF_8)));
        assertThat(frames).hasSize(2);
        assertThat(frames.get(0)).isEmpty();
        assertThat(new String(frames.get(1), StandardCharsets.UTF_8)).isEqualTo("abcde");
    }

    @Test
    void testMalformedHeaderThrows() {
        var d = new SyslogFrameDecoder();
        d.append(ByteBuffer.wrap("1".getBytes()));
        assertThatThrownBy(() -> d.append(ByteBuffer.wrap("x".getBytes())))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void testResetRedetectsMode() {
        var d = new SyslogFrameDecoder();
        d.append(ByteBuffer.wrap(octet("a").getBytes()));
        assertThat(d.detectedMode()).isEqualTo(SyslogFrameDecoder.Mode.OCTET_COUNTING);
        d.reset();
        assertThat(d.detectedMode()).isEqualTo(SyslogFrameDecoder.Mode.PENDING);
        assertThat(decodeAll(d, "hi\n")).containsExactly("hi");
    }
}
