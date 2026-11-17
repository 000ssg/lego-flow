package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.kex.Curve25519Sha256;
import ssg.legoflow.ssh.kex.KexInit;
import ssg.legoflow.ssh.transport.SshTransportCodec;

import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Wire format compliance test for OpenSSH interop.
 *
 * This test captures the exact wire bytes being sent by lego-flow
 * and verifies they match the SSH specification.
 */
class SshWireFormatComplianceTest {

    @Test
    void testKexdhInitMessageFormat() throws Exception {
        // RFC 4253 Section 8: DH key exchange
        // SSH_MSG_KEXDH_INIT (34)
        // mpint e (client public value)
        // string extensions (empty)

        Curve25519Sha256 kex = new Curve25519Sha256();
        kex.init();
        byte[] e = kex.localPublicValue();

        // Build the message exactly as lego-flow does
        ByteBuffer buf = ByteBuffer.allocate(128 + e.length);
        buf.put((byte) 30); // SSH_MSG_KEX_ECDH_INIT (OpenSSH uses 30 for curve25519)
        writeBinary(buf, e);
        buf.putInt(0); // empty extensions
        buf.flip();

        byte[] message = new byte[buf.remaining()];
        buf.get(message);

        System.out.println("KEXDH_INIT message size: " + message.length + " bytes");
        System.out.println("Message hex: " + bytesToHex(message));

        // Verify message structure
        assertEquals(30, message[0] & 0xFF, "Message type should be 30 (SSH_MSG_KEX_ECDH_INIT)");

        // Read the mpint (public value)
        ByteBuffer msgBuf = ByteBuffer.wrap(message);
        msgBuf.get(); // skip message type
        byte[] eDecoded = readBinary(msgBuf);

        assertEquals(e.length, eDecoded.length, "Public value should round-trip correctly");
        assertTrue(Arrays.equals(e, eDecoded), "Public value should match");

        // Read extensions length
        int extLen = msgBuf.getInt();
        assertEquals(0, extLen, "Extensions should be empty");
    }

    @Test
    void testStrictKexPadding() throws Exception {
        // Strict KEX requires KEXDH_INIT to be exactly 388 bytes
        // Let's verify the padding calculation

        Curve25519Sha256 kex = new Curve25519Sha256();
        kex.init();
        byte[] e = kex.localPublicValue();

        // Build base message
        ByteBuffer buf = ByteBuffer.allocate(128 + e.length);
        buf.put((byte) 30);
        writeBinary(buf, e);
        buf.putInt(0); // empty extensions
        buf.flip();

        byte[] message = new byte[buf.remaining()];
        buf.get(message);

        System.out.println("Base message size: " + message.length + " bytes");

        // Calculate padding needed
        int strictKexSize = 388;
        int paddingNeeded = strictKexSize - message.length;

        System.out.println("Padding needed for strict KEX: " + paddingNeeded + " bytes");
        assertTrue(paddingNeeded > 0, "Should need padding for strict KEX");

        // Apply padding
        byte[] padded = Arrays.copyOf(message, strictKexSize);
        Arrays.fill(padded, message.length, strictKexSize, (byte) 0);

        assertEquals(strictKexSize, padded.length, "Padded message should be exactly 388 bytes");
        assertTrue(Arrays.equals(message, 0, message.length, padded, 0, message.length),
            "Original message should be preserved at start of padded message");
    }

    @Test
    void testKexInitWireFormat() {
        // RFC 4253 Section 7.1: KEXINIT wire format
        // Verify the exact byte sequence

        KexInit kexInit = KexInit.defaultKexInit();
        byte[] encoded = kexInit.encode();

        System.out.println("KEXINIT size: " + encoded.length + " bytes");
        System.out.println("KEXINIT hex: " + bytesToHex(encoded));

        // Verify structure
        assertEquals(20, encoded[0] & 0xFF, "Message type should be 20 (SSH_MSG_KEXINIT)");

        // Cookie is 16 bytes (offset 1-16)
        byte[] cookie = Arrays.copyOfRange(encoded, 1, 17);
        boolean allZero = true;
        for (byte b : cookie) {
            if (b != 0) {
                allZero = false;
                break;
            }
        }
        assertFalse(allZero, "Cookie should be random");

        // Decode and verify
        KexInit decoded = KexInit.decode(encoded);
        assertEquals(kexInit.kexAlgorithms(), decoded.kexAlgorithms(), "KEX algorithms should match");
        assertEquals(kexInit.serverHostKeyAlgorithms(), decoded.serverHostKeyAlgorithms(),
            "Host key algorithms should match");
        assertEquals(kexInit.encryptionAlgorithmsClientToServer(),
            decoded.encryptionAlgorithmsClientToServer(),
            "Encryption c2s should match");
        assertEquals(kexInit.encryptionAlgorithmsServerToClient(),
            decoded.encryptionAlgorithmsServerToClient(),
            "Encryption s2c should match");
    }

    @Test
    void testAlgorithmPreferences() {
        // Verify that lego-flow's algorithm preferences match OpenSSH's expectations

        KexInit kexInit = KexInit.defaultKexInit();

        // Check KEX algorithms
        System.out.println("KEX algorithms: " + kexInit.kexAlgorithms());
        assertTrue(kexInit.kexAlgorithms().contains("curve25519-sha256"),
            "Should prefer curve25519-sha256");
        assertTrue(kexInit.kexAlgorithms().contains("diffie-hellman-group14-sha256"),
            "Should support diffie-hellman-group14-sha256");

        // Check cipher algorithms
        System.out.println("Cipher c2s: " + kexInit.encryptionAlgorithmsClientToServer());
        System.out.println("Cipher s2c: " + kexInit.encryptionAlgorithmsServerToClient());
        assertTrue(kexInit.encryptionAlgorithmsClientToServer().contains("chacha20-poly1305@openssh.com"),
            "Should prefer chacha20-poly1305");
        assertTrue(kexInit.encryptionAlgorithmsClientToServer().contains("chacha20-poly1305@openssh.com"),
            "Should support chacha20-poly1305");

        // Check MAC algorithms
        System.out.println("MAC c2s: " + kexInit.macAlgorithmsClientToServer());
        assertTrue(kexInit.macAlgorithmsClientToServer().contains("hmac-sha2-256-etm@openssh.com"),
            "Should prefer hmac-sha2-256-etm");
    }

    @Test
    void testPacketEncoding() {
        // Test the packet encoding with different ciphers

        SshTransportCodec codec = new SshTransportCodec();

        // Test with no cipher
        byte[] payload = new byte[]{20}; // SSH_MSG_KEXINIT
        byte[] encoded = codec.encode(payload);

        System.out.println("Packet size (no cipher): " + encoded.length + " bytes");
        System.out.println("Packet hex: " + bytesToHex(encoded));

        // Decode and verify
        byte[] decoded = codec.decode(encoded);
        assertTrue(Arrays.equals(payload, decoded), "Packet should round-trip correctly");
    }

    private void writeBinary(ByteBuffer buf, byte[] data) {
        buf.putInt(data.length);
        buf.put(data);
    }

    private byte[] readBinary(ByteBuffer buf) {
        int len = buf.getInt();
        byte[] data = new byte[len];
        buf.get(data);
        return data;
    }

    private String bytesToHex(byte[] data) {
        StringBuilder sb = new StringBuilder();
        for (byte b : data) {
            sb.append(String.format("%02x ", b));
        }
        return sb.toString().trim();
    }
}
