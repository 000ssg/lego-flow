package ssg.legoflow.ssh.cipher;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

public class Poly1305RFC8439Test {
    // 2^130 - 5
    private static final BigInteger PRIME = BigInteger.ONE
        .shiftLeft(130)
        .subtract(BigInteger.valueOf(5));

    @Test
    void testRFC8439Poly1305TestVector() {
        // RFC 8439 Section 2.5.2 test vector
        // Key: 85:d6:be:78:57:55:6d:33:7f:44:52:fe:42:d5:06:a8:01:03:80:8a:fb:0d:b2:fd:4a:bf:f6:af:41:49:f5:1b
        // Message: "Cryptographic Forum Research Group"
        // Expected tag: a8:06:1d:21:30:51:36:c6:c2:2b:8b:af:0c:01:27:a9
        byte[] key = hexDecode("85d6be7857556d337f4452fe42d506a80103808afb0db2fd4abff6af4149f51b");
        byte[] message = "Cryptographic Forum Research Group".getBytes();
        byte[] expected = hexDecode("a8061dc1305136c6c22b8baf0c0127a9");

        System.out.println("Key: " + bytesToHex(key));
        System.out.println("Message: " + new String(message));
        System.out.println("Expected: " + bytesToHex(expected));

        byte[] result = poly1305(key, message);
        System.out.println("Result:   " + bytesToHex(result));
        System.out.println("Expected: " + bytesToHex(expected));
        assertArrayEquals(expected, result, "RFC 8439 Poly1305 test vector mismatch");
    }

    private static byte[] poly1305(byte[] rKey, byte[] message) {
        long r0 = ByteBuffer.wrap(rKey, 0, 4).order(ByteOrder.LITTLE_ENDIAN).getInt() & 0xFFFFFFFFL;
        long r1 = ByteBuffer.wrap(rKey, 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt() & 0xFFFFFFFFL;
        long r2 = ByteBuffer.wrap(rKey, 8, 4).order(ByteOrder.LITTLE_ENDIAN).getInt() & 0xFFFFFFFFL;
        long r3 = ByteBuffer.wrap(rKey, 12, 4).order(ByteOrder.LITTLE_ENDIAN).getInt() & 0xFFFFFFFFL;
        long s0 = ByteBuffer.wrap(rKey, 16, 4).order(ByteOrder.LITTLE_ENDIAN).getInt() & 0xFFFFFFFFL;
        long s1 = ByteBuffer.wrap(rKey, 20, 4).order(ByteOrder.LITTLE_ENDIAN).getInt() & 0xFFFFFFFFL;
        long s2 = ByteBuffer.wrap(rKey, 24, 4).order(ByteOrder.LITTLE_ENDIAN).getInt() & 0xFFFFFFFFL;
        long s3 = ByteBuffer.wrap(rKey, 28, 4).order(ByteOrder.LITTLE_ENDIAN).getInt() & 0xFFFFFFFFL;

        // Clamp r per RFC 8439 Section 2.5.1
        byte[] rBytes = new byte[]{
            (byte)(r0 & 0xFF), (byte)(r0 >>> 8 & 0xFF), (byte)(r0 >>> 16 & 0xFF), (byte)(r0 >>> 24 & 0xFF),
            (byte)(r1 & 0xFF), (byte)(r1 >>> 8 & 0xFF), (byte)(r1 >>> 16 & 0xFF), (byte)(r1 >>> 24 & 0xFF),
            (byte)(r2 & 0xFF), (byte)(r2 >>> 8 & 0xFF), (byte)(r2 >>> 16 & 0xFF), (byte)(r2 >>> 24 & 0xFF),
            (byte)(r3 & 0xFF), (byte)(r3 >>> 8 & 0xFF), (byte)(r3 >>> 16 & 0xFF), (byte)(r3 >>> 24 & 0xFF)
        };
        rBytes[3] &= 0x0F;
        rBytes[7] &= 0x0F;
        rBytes[11] &= 0x0F;
        rBytes[15] &= 0x0F;
        rBytes[4] &= 0xFC;
        rBytes[8] &= 0xFC;
        rBytes[12] &= 0xFC;

        System.out.println("rBytes: " + bytesToHex(rBytes));

        // Construct r as little-endian number
        BigInteger bigR = new BigInteger(1, rBytes);
        System.out.println("bigR: " + bigR.toString(16));

        byte[] sBytes = new byte[]{
            (byte)(s0 & 0xFF), (byte)(s0 >>> 8 & 0xFF), (byte)(s0 >>> 16 & 0xFF), (byte)(s0 >>> 24 & 0xFF),
            (byte)(s1 & 0xFF), (byte)(s1 >>> 8 & 0xFF), (byte)(s1 >>> 16 & 0xFF), (byte)(s1 >>> 24 & 0xFF),
            (byte)(s2 & 0xFF), (byte)(s2 >>> 8 & 0xFF), (byte)(s2 >>> 16 & 0xFF), (byte)(s2 >>> 24 & 0xFF),
            (byte)(s3 & 0xFF), (byte)(s3 >>> 8 & 0xFF), (byte)(s3 >>> 16 & 0xFF), (byte)(s3 >>> 24 & 0xFF)
        };
        BigInteger bigS = new BigInteger(1, sBytes);

        System.out.println("message: " + bytesToHex(message));

        // RFC 8439 algorithm:
        // f = 0
        // for each 16-byte block:
        //   c = littleendian_to_number(block || 0x01)
        //   f = ((f + c) * r) mod p
        // t = f + s
        // return littleendian_from_number(t)

        BigInteger f = BigInteger.ZERO;
        for (int i = 0; i < message.length; i += 16) {
            int blockLen = Math.min(16, message.length - i);
            // Create block with 0x01 appended
            byte[] blockBytes = new byte[blockLen + 1];
            System.arraycopy(message, i, blockBytes, 0, blockLen);
            blockBytes[blockLen] = 0x01;

            // Interpret as little-endian
            // Reverse the bytes
            byte[] blockLE = new byte[blockBytes.length];
            for (int j = 0; j < blockBytes.length; j++) {
                blockLE[j] = blockBytes[blockBytes.length - 1 - j];
            }
            System.out.println("block: " + bytesToHex(blockBytes));
            System.out.println("blockLE: " + bytesToHex(blockLE));
            BigInteger c = new BigInteger(1, blockLE);
            System.out.println("c: " + c.toString(16));
            f = f.add(c).multiply(bigR).mod(PRIME);
            System.out.println("f: " + f.toString(16));
        }

        f = f.add(bigS).mod(PRIME);
        System.out.println("f + s: " + f.toString(16));

        byte[] fBytes = f.toByteArray();
        byte[] result = new byte[16];
        // Convert from big-endian (BigInteger) to little-endian
        // fBytes is big-endian, we need to reverse to get little-endian
        for (int i = 0; i < fBytes.length && i < 16; i++) {
            result[15 - i] = fBytes[i];
        }
        return result;
    }

    private static byte[] hexDecode(String hex) {
        byte[] bytes = new byte[hex.length() / 2];
        for (int i = 0; i < hex.length(); i += 2) {
            bytes[i / 2] = (byte) ((Character.digit(hex.charAt(i), 16) << 4)
                                 + Character.digit(hex.charAt(i + 1), 16));
        }
        return bytes;
    }

    private static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}
