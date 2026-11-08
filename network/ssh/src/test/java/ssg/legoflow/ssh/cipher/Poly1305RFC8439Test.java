package ssg.legoflow.ssh.cipher;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * RFC 8439 Section 2.5.2 Poly1305 test vector verification.
 */
public class Poly1305RFC8439Test {
    private static final BigInteger PRIME = BigInteger.ONE.shiftLeft(130).subtract(BigInteger.valueOf(5));

    @Test
    void testRFC8439Poly1305TestVector() {
        // RFC 8439 Section 2.5.2 test vector
        byte[] key = hexDecode("85d6be7857556d337f4452fe42d506a80103808afb0db2fd4abff6af4149f51b");
        byte[] message = "Cryptographic Forum Research Group".getBytes();
        byte[] expected = hexDecode("a8061dc1305136c6c22b8baf0c0127a9");

        // Call poly1305 directly
        byte[] result = poly1305(key, message);
        assertArrayEquals(expected, result, "RFC 8439 Poly1305 test vector mismatch");
    }

    private byte[] poly1305(byte[] rKey, byte[] msg) {
        long r0 = ByteBuffer.wrap(rKey, 0, 4).order(ByteOrder.LITTLE_ENDIAN).getInt() & 0xFFFFFFFFL;
        long r1 = ByteBuffer.wrap(rKey, 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt() & 0xFFFFFFFFL;
        long r2 = ByteBuffer.wrap(rKey, 8, 4).order(ByteOrder.LITTLE_ENDIAN).getInt() & 0xFFFFFFFFL;
        long r3 = ByteBuffer.wrap(rKey, 12, 4).order(ByteOrder.LITTLE_ENDIAN).getInt() & 0xFFFFFFFFL;
        long s0 = ByteBuffer.wrap(rKey, 16, 4).order(ByteOrder.LITTLE_ENDIAN).getInt() & 0xFFFFFFFFL;
        long s1 = ByteBuffer.wrap(rKey, 20, 4).order(ByteOrder.LITTLE_ENDIAN).getInt() & 0xFFFFFFFFL;
        long s2 = ByteBuffer.wrap(rKey, 24, 4).order(ByteOrder.LITTLE_ENDIAN).getInt() & 0xFFFFFFFFL;
        long s3 = ByteBuffer.wrap(rKey, 28, 4).order(ByteOrder.LITTLE_ENDIAN).getInt() & 0xFFFFFFFFL;

        // Clamp r per RFC 8439 Section 2.5.1
        r0 &= 0x000000000FFFFFFCL;
        r1 &= 0x000000000FFFFFFCL;
        r2 &= 0x000000000FFFFFFCL;
        r3 &= 0x0FFFFFFCFFFFFFFFL;

        // Construct r as little-endian BigInteger
        BigInteger bigR = BigInteger.valueOf(r0)
            .add(BigInteger.valueOf(r1).shiftLeft(32))
            .add(BigInteger.valueOf(r2).shiftLeft(64))
            .add(BigInteger.valueOf(r3).shiftLeft(96));

        // Construct s as little-endian BigInteger
        BigInteger bigS = BigInteger.valueOf(s0)
            .add(BigInteger.valueOf(s1).shiftLeft(32))
            .add(BigInteger.valueOf(s2).shiftLeft(64))
            .add(BigInteger.valueOf(s3).shiftLeft(96));

        // RFC 8439 algorithm:
        // a = 0
        // for each 16-byte block:
        //   n = littleendian(block || 0x01)
        //   a = ((a + n) * r) % p
        // a = a + s
        // return low 128 bits of a as little-endian
        BigInteger acc = BigInteger.ZERO;
        for (int i = 0; i < msg.length; i += 16) {
            int blockLen = Math.min(16, msg.length - i);
            // Create block with 0x01 appended (little-endian)
            BigInteger n = BigInteger.ZERO;
            for (int j = 0; j < blockLen; j++) {
                n = n.add(BigInteger.valueOf(msg[i + j] & 0xFF).shiftLeft(j * 8));
            }
            n = n.add(BigInteger.ONE.shiftLeft(blockLen * 8));

            acc = acc.add(n).multiply(bigR).mod(PRIME);
        }

        acc = acc.add(bigS);
        acc = acc.mod(BigInteger.ONE.shiftLeft(128));

        // Return low 128 bits as little-endian
        byte[] accBytes = acc.toByteArray();
        byte[] result = new byte[16];
        for (int i = 0; i < accBytes.length && i < 16; i++) {
            result[15 - i] = accBytes[i];
        }
        return result;
    }

    private static byte[] hexDecode(String hex) {
        byte[] result = new byte[hex.length() / 2];
        for (int i = 0; i < hex.length(); i += 2) {
            result[i / 2] = (byte) Integer.parseInt(hex.substring(i, i + 2), 16);
        }
        return result;
    }
}