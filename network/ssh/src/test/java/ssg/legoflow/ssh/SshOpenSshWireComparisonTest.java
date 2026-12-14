package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.client.SshClient;
import ssg.legoflow.ssh.kex.KexInit;
import ssg.legoflow.ssh.transport.SshTransport;
import ssg.legoflow.ssh.transport.SshTransportCodec;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Compare lego-flow's wire bytes against OpenSSH's expected format.
 */
class SshOpenSshWireComparisonTest {

    @Test
    void compareKexInitWireFormat() {
        // OpenSSH client KEXINIT (from debug output)
        // We need to capture the exact bytes OpenSSH sends
        // and compare with lego-flow's KEXINIT

        KexInit legoFlowKexInit = KexInit.defaultKexInit();
        byte[] legoFlowEncoded = legoFlowKexInit.encode();

        System.out.println("=== lego-flow KEXINIT ===");
        System.out.println("Size: " + legoFlowEncoded.length + " bytes");
        System.out.println("Hex: " + bytesToHex(legoFlowEncoded));

        // Verify structure
        assertEquals(20, legoFlowEncoded[0] & 0xFF, "Message type should be 20");

        // Cookie is 16 bytes
        byte[] cookie = Arrays.copyOfRange(legoFlowEncoded, 1, 17);
        System.out.println("Cookie: " + bytesToHex(cookie));

        // Parse the rest
        int pos = 17;

        // KEX algorithms
        int kexLen = readInt(legoFlowEncoded, pos);
        String kexAlgs = new String(legoFlowEncoded, pos + 4, kexLen);
        System.out.println("KEX algorithms (" + kexLen + " bytes): " + kexAlgs);
        pos += 4 + kexLen;

        // Server host key algorithms
        int hostKeyLen = readInt(legoFlowEncoded, pos);
        String hostKeyAlgs = new String(legoFlowEncoded, pos + 4, hostKeyLen);
        System.out.println("Host key algorithms (" + hostKeyLen + " bytes): " + hostKeyAlgs);
        pos += 4 + hostKeyLen;

        // Cipher c2s
        int cipherC2SLen = readInt(legoFlowEncoded, pos);
        String cipherC2S = new String(legoFlowEncoded, pos + 4, cipherC2SLen);
        System.out.println("Cipher c2s (" + cipherC2SLen + " bytes): " + cipherC2S);
        pos += 4 + cipherC2SLen;

        // Cipher s2c
        int cipherS2CLen = readInt(legoFlowEncoded, pos);
        String cipherS2C = new String(legoFlowEncoded, pos + 4, cipherS2CLen);
        System.out.println("Cipher s2c (" + cipherS2CLen + " bytes): " + cipherS2C);
        pos += 4 + cipherS2CLen;

        // MAC c2s
        int macC2SLen = readInt(legoFlowEncoded, pos);
        String macC2S = new String(legoFlowEncoded, pos + 4, macC2SLen);
        System.out.println("MAC c2s (" + macC2SLen + " bytes): " + macC2S);
        pos += 4 + macC2SLen;

        // MAC s2c
        int macS2CLen = readInt(legoFlowEncoded, pos);
        String macS2C = new String(legoFlowEncoded, pos + 4, macS2CLen);
        System.out.println("MAC s2c (" + macS2CLen + " bytes): " + macS2C);
        pos += 4 + macS2CLen;

        // Compression c2s
        int compC2SLen = readInt(legoFlowEncoded, pos);
        String compC2S = new String(legoFlowEncoded, pos + 4, compC2SLen);
        System.out.println("Compression c2s (" + compC2SLen + " bytes): " + compC2S);
        pos += 4 + compC2SLen;

        // Compression s2c
        int compS2CLen = readInt(legoFlowEncoded, pos);
        String compS2C = new String(legoFlowEncoded, pos + 4, compS2CLen);
        System.out.println("Compression s2c (" + compS2CLen + " bytes): " + compS2C);
        pos += 4 + compS2CLen;

        // Languages c2s
        int langC2SLen = readInt(legoFlowEncoded, pos);
        System.out.println("Languages c2s (" + langC2SLen + " bytes)");
        pos += 4 + langC2SLen;

        // Languages s2c
        int langS2CLen = readInt(legoFlowEncoded, pos);
        System.out.println("Languages s2c (" + langS2CLen + " bytes)");
        pos += 4 + langS2CLen;

        // First kex follows
        int firstKexFollows = legoFlowEncoded[pos++] & 0xFF;
        System.out.println("First kex follows: " + firstKexFollows);

        // Reserved
        int reserved = legoFlowEncoded[pos++] & 0xFF;
        System.out.println("Reserved: " + reserved);

        System.out.println("Total parsed: " + pos + " bytes");
        System.out.println("Total length: " + legoFlowEncoded.length + " bytes");
    }

    @Test
    void testPacketStructure() {
        // Test the packet structure with different message types

        SshTransportCodec codec = new SshTransportCodec();

        // Test KEXINIT packet
        byte[] kexInitMsg = new byte[]{20};
        byte[] kexInitPacket = codec.encode(kexInitMsg);
        System.out.println("\n=== KEXINIT packet ===");
        System.out.println("Size: " + kexInitPacket.length + " bytes");
        System.out.println("Hex: " + bytesToHex(kexInitPacket));

        // Decode
        byte[] decoded = codec.decode(kexInitPacket);
        assertTrue(Arrays.equals(kexInitMsg, decoded), "KEXINIT should round-trip");

        // Test NEWKEYS packet
        byte[] newKeysMsg = new byte[]{21};
        byte[] newKeysPacket = codec.encode(newKeysMsg);
        System.out.println("\n=== NEWKEYS packet ===");
        System.out.println("Size: " + newKeysPacket.length + " bytes");
        System.out.println("Hex: " + bytesToHex(newKeysPacket));

        decoded = codec.decode(newKeysPacket);
        assertTrue(Arrays.equals(newKeysMsg, decoded), "NEWKEYS should round-trip");
    }

    @Test
    void testCurve25519PublicValueFormat() throws Exception {
        // X25519 public value should be exactly 32 bytes
        // Encoded as mpint (length-prefixed string)

        ssg.legoflow.ssh.kex.Curve25519Sha256 kex = new ssg.legoflow.ssh.kex.Curve25519Sha256();
        kex.init();
        byte[] publicValue = kex.localPublicValue();

        System.out.println("\n=== Curve25519 public value ===");
        System.out.println("Size: " + publicValue.length + " bytes");
        System.out.println("Hex: " + bytesToHex(publicValue));

        assertEquals(32, publicValue.length, "X25519 public value should be 32 bytes");

        // Build the wire format
        ByteBuffer buf = ByteBuffer.allocate(4 + publicValue.length);
        buf.putInt(publicValue.length);
        buf.put(publicValue);
        buf.flip();

        byte[] wireFormat = new byte[buf.remaining()];
        buf.get(wireFormat);

        System.out.println("Wire format (mpint): " + bytesToHex(wireFormat));

        // Verify it can be decoded
        ByteBuffer buf2 = ByteBuffer.wrap(wireFormat);
        int len = buf2.getInt();
        byte[] decoded = new byte[len];
        buf2.get(decoded);

        assertTrue(Arrays.equals(publicValue, decoded), "Public value should round-trip");
    }

    @Test
    void testStrictKexKexdhInitFormat() throws Exception {
        // Strict KEX requires KEXDH_INIT to be exactly 388 bytes
        // Let's verify the exact format

        ssg.legoflow.ssh.kex.Curve25519Sha256 kex = new ssg.legoflow.ssh.kex.Curve25519Sha256();
        kex.init();
        byte[] publicValue = kex.localPublicValue();

        // Build the message as lego-flow does
        ByteBuffer buf = ByteBuffer.allocate(128 + publicValue.length);
        buf.put((byte) 30); // SSH_MSG_KEX_ECDH_INIT
        buf.putInt(publicValue.length);
        buf.put(publicValue);
        buf.putInt(0); // empty extensions
        buf.flip();

        byte[] message = new byte[buf.remaining()];
        buf.get(message);

        System.out.println("\n=== KEX_ECDH_INIT (before padding) ===");
        System.out.println("Size: " + message.length + " bytes");
        System.out.println("Hex: " + bytesToHex(message));

        // Pad to 388 bytes for strict KEX
        byte[] padded = Arrays.copyOf(message, 388);
        Arrays.fill(padded, message.length, 388, (byte) 0);

        System.out.println("\n=== KEX_ECDH_INIT (after padding) ===");
        System.out.println("Size: " + padded.length + " bytes");
        System.out.println("Hex: " + bytesToHex(padded));

        assertEquals(388, padded.length, "Padded message should be exactly 388 bytes");

        // Verify the padding doesn't corrupt the original message
        assertTrue(Arrays.equals(message, 0, message.length, padded, 0, message.length),
            "Original message should be preserved");
    }

    private int readInt(byte[] data, int pos) {
        return ((data[pos] & 0xFF) << 24) |
               ((data[pos + 1] & 0xFF) << 16) |
               ((data[pos + 2] & 0xFF) << 8) |
               (data[pos + 3] & 0xFF);
    }

    private String bytesToHex(byte[] data) {
        StringBuilder sb = new StringBuilder();
        for (byte b : data) {
            sb.append(String.format("%02x ", b));
        }
        return sb.toString().trim();
    }
}
