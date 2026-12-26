package ssg.legoflow.network.dns.rdata.dnssec;

import org.junit.jupiter.api.Test;

import java.math.BigInteger;

import static org.assertj.core.api.Assertions.*;

/**
 * Pins all three shapes of {@link BigInteger#toByteArray()} for a 256-bit
 * value — 33 bytes (high bit set), 32 bytes, and the 1/256-probability
 * 31-byte shape that flaked the random-key DNSSEC tests in CI:
 * {@code fixed32} must right-align every shape into the fixed RFC 6605
 * field.
 */
class DnssecTestKeysTest {

    private static byte[] zeros(int n) {
        return new byte[n];
    }

    private static byte[] withFirst(byte[] base, byte first) {
        var out = base.clone();
        out[0] = first;
        return out;
    }

    @Test
    void fixed32HandlesTheThirtyThreeByteEncoding() {
        // high bit set -> 33-byte two's-complement encoding with a
        // leading zero; the canonical form drops that byte
        byte[] out = DnssecTestKeys.fixed32(BigInteger.ONE.shiftLeft(255));
        assertThat(out).isEqualTo(withFirst(zeros(32), (byte) 0x80));
    }

    @Test
    void fixed32HandlesTheThirtyTwoByteEncoding() {
        byte[] out = DnssecTestKeys.fixed32(BigInteger.ONE.shiftLeft(255 - 1));
        assertThat(out).isEqualTo(withFirst(zeros(32), (byte) 0x40));
    }

    @Test
    void fixed32RightAlignsTheThirtyOneByteEncoding() {
        // A 31-byte encoding needs an unsigned 31-byte form whose high
        // byte is <= 0x7F (no sign byte prepended): values in
        // [2^240, 2^247). 2^246 encodes as 0x40 + 30 zero bytes — the
        // shape that made arraycopy(sourceIndex = -1) throw in CI.
        // Right-aligned, the coordinate is 0x00 + 0x40 + 30 zero bytes.
        byte[] expected = new byte[32];
        expected[1] = 0x40;
        assertThat(DnssecTestKeys.fixed32(BigInteger.ONE.shiftLeft(246)))
                .isEqualTo(expected);
    }
}
