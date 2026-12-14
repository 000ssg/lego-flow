package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.transport.SshTransportCodec;

import java.nio.ByteBuffer;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Test to verify OpenSSH packet format compliance.
 */
public class SshOpenSshPacketFormatTest {

    @Test
    public void testKexInitPacketSize() {
        // Simulate a KEXINIT payload
        byte[] payload = new byte[100];
        Arrays.fill(payload, (byte) 0x42);
        payload[0] = 20; // SSH_MSG_KEXINIT

        // Encode using our codec
        SshTransportCodec codec = new SshTransportCodec();
        byte[] encoded = codec.encode(payload);

        System.err.println("[PACKET-FORMAT] payload=" + payload.length + "B encoded=" + encoded.length + "B");
        System.err.println("[PACKET-FORMAT] first16=" + java.util.Arrays.toString(Arrays.copyOf(encoded, Math.min(16, encoded.length))));

        // Decode
        byte[] decoded = codec.decode(encoded);
        assertArrayEquals(payload, decoded);
        System.err.println("[PACKET-FORMAT] roundtrip: OK");
    }

    @Test
    public void testPaddingCalculation() {
        // Test various payload sizes
        for (int payloadLen = 1; payloadLen <= 100; payloadLen++) {
            byte[] payload = new byte[payloadLen];
            Arrays.fill(payload, (byte) 0x42);
            payload[0] = 20; // SSH_MSG_KEXINIT

            SshTransportCodec codec = new SshTransportCodec();
            byte[] encoded = codec.encode(payload);

            // Decode and verify
            byte[] decoded = codec.decode(encoded);
            assertArrayEquals(payload, decoded, "Roundtrip failed for payload=" + payloadLen);

            // Check padding
            int pktLen = ByteBuffer.wrap(encoded).getInt();
            int padLen = encoded[4] & 0xFF;
            int totalLen = encoded.length - 4; // exclude prefix

            // Per RFC 4253: (packet_length + 4) % block_size == 0
            // packet_length includes the 4-byte length field
            int packetLength = pktLen;
            assertTrue((packetLength + 4) % 8 == 0, "Padding not aligned for payload=" + payloadLen);
            // Per RFC 4253: padLen >= 4
            assertTrue(padLen >= 4, "Padding < 4 for payload=" + payloadLen);
            // Per RFC 4253: totalLen = packet_length (which includes padLen byte)
            assertEquals(pktLen, totalLen, "Total len mismatch for payload=" + payloadLen);
        }
        System.err.println("[PACKET-FORMAT] padding calculation: OK");
    }

    @Test
    public void testKexdhInitPacketFormat() {
        // Simulate KEXDH_INIT: type=30, e=65 bytes (0x04 + 32 bytes x + 32 bytes y)
        byte[] e = new byte[65];
        e[0] = 0x04; // uncompressed point
        Arrays.fill(e, (byte) 0x42);

        ByteBuffer buf = ByteBuffer.allocate(4 + 1 + 4 + e.length);
        buf.put((byte) 30); // SSH_MSG_KEX_ECDH_INIT
        buf.putInt(e.length);
        buf.put(e);
        byte[] payload = buf.array();

        System.err.println("[KEXDH-INIT] payload=" + payload.length + "B");
        System.err.println("[KEXDH-INIT] hex=" + bytesToHex(payload));

        // Encode with no cipher
        SshTransportCodec codec = new SshTransportCodec();
        byte[] encoded = codec.encode(payload);

        System.err.println("[KEXDH-INIT] encoded=" + encoded.length + "B");
        System.err.println("[KEXDH-INIT] first16=" + java.util.Arrays.toString(Arrays.copyOf(encoded, Math.min(16, encoded.length))));

        // Decode
        byte[] decoded = codec.decode(encoded);
        assertArrayEquals(payload, decoded);
        System.err.println("[KEXDH-INIT] roundtrip: OK");
    }

    private static String bytesToHex(byte[] data) {
        StringBuilder sb = new StringBuilder();
        for (byte b : data) {
            sb.append(String.format("%02x ", b));
        }
        return sb.toString().trim();
    }
}
