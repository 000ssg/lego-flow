package ssg.legoflow.ssh.cipher;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public class Poly1305RFC8439Test {

    private static final BigInteger PRIME = BigInteger.ONE.shiftLeft(130).subtract(BigInteger.valueOf(5));
    private static final BigInteger TWO_POW_128 = BigInteger.ONE.shiftLeft(128);

    @Test
    void testRFC8439Poly1305TestVector() {
        // RFC 8439 Section 2.5.2 test vector
        byte[] key = hexDecode("85d6be7857556d337f4452fe42d506a80103808afb0db2fd4abff6af4149f51b");
        byte[] message = "Cryptographic Forum Research Group".getBytes();
        byte[] expected = hexDecode("a8061dc1305136c6c22b8baf0c0127a9");

        byte[] result = poly1305(key, message);

        System.out.println("Result:   " + bytesToHex(result));
        System.out.println("Expected: " + bytesToHex(expected));

        assertArrayEquals(expected, result);
    }

    @Test
    void testInterOpPoly1305Debug() {
        // Debug test using the actual interop key
        byte[] polyKey = hexDecode("319fcb2da9650e3da96c9d785900aa2637a1f3396d94b08723187cd02c40d096bb");
        byte[] encLen = hexDecode("00000000"); // 4 zero bytes
        byte[] encPayload = hexDecode("0c000000000000000a7373682d636f6e6e656374"); // sample payload

        // Combine encLen and encPayload as the cipher does
        byte[] msg = new byte[encLen.length + encPayload.length];
        System.arraycopy(encLen, 0, msg, 0, encLen.length);
        System.arraycopy(encPayload, 0, msg, encLen.length, encPayload.length);

        byte[] tag = poly1305(polyKey, msg);
        System.out.println("InterOp Tag: " + bytesToHex(tag));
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
        r0 &= 0x0FFFFFFFL;
        r1 &= 0x0FFFFFFCL;
        r2 &= 0x0FFFFFFCL;
        r3 &= 0x0FFFFFFCL;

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

        // RFC 8439 algorithm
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
        acc = acc.mod(TWO_POW_128);

        // Return low 128 bits as little-endian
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

        return result;
    }

    private byte[] hexDecode(String hex) {
        byte[] bytes = new byte[hex.length() / 2];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) ((Character.digit(hex.charAt(2 * i), 16) << 4)
                             + Character.digit(hex.charAt(2 * i + 1), 16));
        }
        return bytes;
    }

    private String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) {
            sb.append(String.format("%02x", b & 0xFF));
        }
        return sb.toString();
    }
}
