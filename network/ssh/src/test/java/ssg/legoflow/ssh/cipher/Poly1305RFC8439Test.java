package ssg.legoflow.ssh.cipher;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * RFC 8439 Section 2.5.2 Poly1305 test vector verification with debug output.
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
        
        System.out.println("Result:   " + bytesToHex(result));
        System.out.println("Expected: " + bytesToHex(expected));
        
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

        System.out.println("r0=" + Long.toHexString(r0) + " r1=" + Long.toHexString(r1) + " r2=" + Long.toHexString(r2) + " r3=" + Long.toHexString(r3));
        System.out.println("s0=" + Long.toHexString(s0) + " s1=" + Long.toHexString(s1) + " s2=" + Long.toHexString(s2) + " s3=" + Long.toHexString(s3));

        // Clamp r per RFC 8439 Section 2.5.1
        // r[3] &= 15, r[7] &= 15, r[11] &= 15, r[15] &= 15
        // r[4] &= 252, r[8] &= 252, r[12] &= 252
        r0 &= 0x0FFFFFFFL;
        r1 &= 0x0FFFFFFCL;
        r2 &= 0x0FFFFFFCL;
        r3 &= 0x0FFFFFFCL;

        System.out.println("clamped r0=" + Long.toHexString(r0) + " r1=" + Long.toHexString(r1) + " r2=" + Long.toHexString(r2) + " r3=" + Long.toHexString(r3));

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

        System.out.println("bigR=" + bigR.toString(16));
        System.out.println("bigS=" + bigS.toString(16));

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

            System.out.println("block " + i + " len=" + blockLen + " n=" + n.toString(16));

            acc = acc.add(n).multiply(bigR).mod(PRIME);
            System.out.println("acc=" + acc.toString(16));
        }

        acc = acc.add(bigS);
        System.out.println("acc+s=" + acc.toString(16));
        acc = acc.mod(BigInteger.ONE.shiftLeft(128));
        System.out.println("acc mod 2^128=" + acc.toString(16));

        // Return low 128 bits as little-endian
        // Convert acc (big-endian) to little-endian bytes
        byte[] accBytes = acc.toByteArray();
        byte[] result = new byte[16];
        
        // Ensure we have at least 16 bytes (pad with zeros if needed)
        byte[] padded = new byte[16];
        int start = Math.max(0, accBytes.length - 16);
        for (int i = 0; i < accBytes.length - start; i++) {
            padded[i] = accBytes[start + i];
        }
        
        // Reverse to get little-endian
        for (int i = 0; i < 16; i++) {
            result[i] = padded[15 - i];
        }
        
        System.out.println("Result bytes: " + bytesToHex(result));
        return result;
    }

    private static String bytesToHex(byte[] data) {
        StringBuilder sb = new StringBuilder();
        for (byte b : data) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private static byte[] hexDecode(String hex) {
        byte[] result = new byte[hex.length() / 2];
        for (int i = 0; i < hex.length(); i += 2) {
            result[i / 2] = (byte) Integer.parseInt(hex.substring(i, i + 2), 16);
        }
        return result;
    }
}