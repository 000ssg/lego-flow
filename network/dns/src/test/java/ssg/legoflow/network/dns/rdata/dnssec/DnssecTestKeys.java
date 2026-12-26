package ssg.legoflow.network.dns.rdata.dnssec;

import java.math.BigInteger;
import java.security.KeyPair;
import java.security.interfaces.ECPublicKey;

/**
 * Shared DNSSEC test-key encodings.
 *
 * <p>{@link BigInteger#toByteArray()} is a minimum-length big-endian
 * two's-complement form with a prepended sign byte when the unsigned
 * high byte exceeds 0x7F: a random P-256 coordinate (a 256-bit value)
 * encodes as 33 bytes when its high bit is set (probability 1/2),
 * 32 bytes, — and, with probability ~1/512, 31 bytes (values below
 * 2^247 whose high byte is ≤ 0x7F; below 2^240, even shorter).
 * Any fixed-width assumption of "32 or 33 bytes" flakes on the
 * shorter shapes, so the coordinate helpers here right-align into the
 * fixed 32-byte RFC 6605 field instead of assuming a source offset.
 */
final class DnssecTestKeys {

    private DnssecTestKeys() {
    }

    /** Fixed-width 32-byte big-endian form of a P-256 coordinate. */
    static byte[] fixed32(BigInteger value) {
        byte[] b = value.toByteArray();
        if (b.length > 33) {
            // a P-256 coordinate is < 2^256, so its encoding never exceeds
            // 33 bytes — anything longer is a wrong key, not a wide coord
            throw new AssertionError("P-256 coordinate encoding over 33 bytes: " + b.length);
        }
        byte[] out = new byte[32];
        System.arraycopy(b, Math.max(0, b.length - 32),
                out, 32 - Math.min(32, b.length), Math.min(32, b.length));
        return out;
    }

    /** RFC 6605 DNSKEY key encoding: uncompressed X(32) || Y(32). */
    static byte[] ecDnskeyBytes(KeyPair pair) {
        var w = ((ECPublicKey) pair.getPublic()).getW();
        byte[] out = new byte[64];
        System.arraycopy(fixed32(w.getAffineX()), 0, out, 0, 32);
        System.arraycopy(fixed32(w.getAffineY()), 0, out, 32, 32);
        return out;
    }
}
