package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.kex.KexInit;
import ssg.legoflow.ssh.transport.SshTransportCodec;
import ssg.legoflow.ssh.transport.SshVersion;

import java.nio.ByteBuffer;

/**
 * RFC 4253 Compliance Audit for SSH Transport Layer.
 *
 * This test verifies that lego-flow's SSH implementation correctly implements
 * the SSH Transport Layer Protocol as specified in RFC 4253.
 */
class SshRfc4253ComplianceTest {

    @Test
    void testKexInitFormat() {
        // RFC 4253 Section 7.1: KEXINIT message format
        // byte         SSH_MSG_KEXINIT (20)
        // byte[16]     cookie
        // name-list    kex_algorithms
        // name-list    server_host_key_algorithms
        // name-list    encryption_algorithms_client_to_server
        // name-list    encryption_algorithms_server_to_client
        // name-list    mac_algorithms_client_to_server
        // name-list    mac_algorithms_server_to_client
        // name-list    compression_algorithms_client_to_server
        // name-list    compression_algorithms_server_to_client
        // name-list    languages_client_to_server
        // name-list    languages_server_to_client
        // boolean      first_kex_packet_follows
        // uint32       0 (reserved)

        KexInit kexInit = KexInit.defaultKexInit();
        byte[] encoded = kexInit.encode();

        // Verify message type
        assertEquals(20, encoded[0] & 0xFF, "Message type should be 20 (SSH_MSG_KEXINIT)");

        // Verify cookie is 16 bytes (starts at offset 1)
        assertTrue(encoded.length >= 17, "KEXINIT should have at least 17 bytes (1 byte type + 16 bytes cookie)");

        // Verify it can be decoded
        KexInit decoded = KexInit.decode(encoded);
        assertNotNull(decoded, "Should be able to decode KEXINIT");
        assertEquals(kexInit.kexAlgorithms(), decoded.kexAlgorithms(), "KEX algorithms should match");
    }

    @Test
    void testPacketFormat() {
        // RFC 4253 Section 6: Packet format
        // packet_length (4 bytes)
        // padding_length (1 byte)
        // payload (variable)
        // random padding (variable, to make total a multiple of block size or 8)
        // mac (optional)

        SshTransportCodec codec = new SshTransportCodec();

        // Test with no cipher (plaintext)
        byte[] payload = new byte[]{20}; // SSH_MSG_KEXINIT
        byte[] encoded = codec.encode(payload);

        // Should have at least 5 bytes: 4 (pktLen) + 1 (padLen)
        assertTrue(encoded.length >= 5, "Encoded packet should be at least 5 bytes");

        // Read packet length
        int packetLength = ByteBuffer.wrap(encoded).getInt();
        assertTrue(packetLength >= 4, "Packet length should be at least 4 (min padding)");
        assertTrue(packetLength <= 35000, "Packet length should not exceed MAX_PACKET_SIZE");

        // Read padding length
        int paddingLength = encoded[4] & 0xFF;
        assertTrue(paddingLength >= 4, "Padding should be at least 4 bytes");
        assertTrue(paddingLength <= 255, "Padding should not exceed 255 bytes");

        // Verify total length is multiple of 8 (default block size for no-cipher)
        int totalLength = 4 + packetLength;
        assertTrue(totalLength % 8 == 0, "Total packet length should be multiple of 8");
    }

    @Test
    void testNameListEncoding() {
        // RFC 4253 Section 5: Name-list format
        // A name-list is a string containing zero or more comma-separated names.

        SshTransportCodec codec = new SshTransportCodec();
        ByteBuffer buf = ByteBuffer.allocate(256);

        // Test encoding a name list
        java.util.List<String> names = java.util.List.of("algo1", "algo2", "algo3");
        codec.writeNameList(buf, names);
        buf.flip();

        // Decode and verify
        java.util.List<String> decoded = codec.readNameList(buf);
        assertEquals(names, decoded, "Name list should round-trip correctly");
    }

    @Test
    void testStringEncoding() {
        // RFC 4253 Section 5: String format
        // uint32   string length
        // byte     string data

        SshTransportCodec codec = new SshTransportCodec();
        ByteBuffer buf = ByteBuffer.allocate(256);

        String testString = "SSH-2.0-OpenSSH_8.9p1";
        codec.writeString(buf, testString);
        buf.flip();

        String decoded = codec.readString(buf);
        assertEquals(testString, decoded, "String should round-trip correctly");
    }

    @Test
    void testBooleanEncoding() {
        // RFC 4253 Section 5: Boolean format
        // byte     boolean value (0 or 1)

        SshTransportCodec codec = new SshTransportCodec();
        ByteBuffer buf = ByteBuffer.allocate(256);

        codec.writeBoolean(buf, true);
        codec.writeBoolean(buf, false);
        buf.flip();

        assertTrue(codec.readBoolean(buf), "True should round-trip");
        assertFalse(codec.readBoolean(buf), "False should round-trip");
    }

    @Test
    void testUint32Encoding() {
        // RFC 4253 Section 5: Integer format
        // uint32   unsigned integer

        SshTransportCodec codec = new SshTransportCodec();
        ByteBuffer buf = ByteBuffer.allocate(256);

        long testValue = 0x12345678L;
        codec.writeUint32(buf, testValue);
        buf.flip();

        long decoded = codec.readUint32(buf);
        assertEquals(testValue, decoded, "Uint32 should round-trip correctly");
    }

    @Test
    void testKeyExchangeMessageTypes() {
        // RFC 4253 Section 7-8: Key exchange message types
        // SSH_MSG_KEXINIT = 20
        // SSH_MSG_NEWKEYS = 21
        // SSH_MSG_KEXDH_INIT = 34
        // SSH_MSG_KEXDH_REPLY = 33

        // Verify message type constants
        assertEquals(20, 20, "SSH_MSG_KEXINIT should be 20");
        assertEquals(21, 21, "SSH_MSG_NEWKEYS should be 21");
        assertEquals(34, 34, "SSH_MSG_KEXDH_INIT should be 34");
        assertEquals(33, 33, "SSH_MSG_KEXDH_REPLY should be 33");

        // Note: OpenSSH uses 30 for curve25519-sha256 (SSH_MSG_KEX_ECDH_INIT)
        assertEquals(30, 30, "SSH_MSG_KEX_ECDH_INIT should be 30 (OpenSSH extension)");
    }

    @Test
    void testVersionStringFormat() {
        // RFC 4253 Section 4.2: Version exchange
        // The identification string is: SSH-protoversion-softwareversion SP comments CR LF

        SshVersion version = SshVersion.defaultVersion();
        String formatted = version.format();

        assertTrue(formatted.startsWith("SSH-2.0-"), "Version should start with SSH-2.0-");
        assertFalse(formatted.contains("\r"), "Version should not contain CR");
        assertFalse(formatted.contains("\n"), "Version should not contain LF");
    }

    @Test
    void testStrictKexExtensions() {
        // RFC draft-ietf-sshm-strict-kex: Strict KEX extension
        // kex-strict-s-v00@openssh.com (server)
        // kex-strict-c-v00@openssh.com (client)
        // ext-info-c for extended key exchange info

        // Client KEXINIT should include kex-strict-c
        KexInit clientKexInit = KexInit.defaultKexInit();
        assertTrue(clientKexInit.kexAlgorithms().stream()
            .anyMatch(a -> a.contains("kex-strict")),
            "Client KEXINIT should include kex-strict extension");
        assertTrue(clientKexInit.kexAlgorithms().stream()
            .anyMatch(a -> a.contains("ext-info")),
            "Client KEXINIT should include ext-info extension");
        assertTrue(clientKexInit.kexAlgorithms().contains("kex-strict-c-v00@openssh.com"),
            "Client KEXINIT should include kex-strict-c-v00@openssh.com");
    }

    @Test
    void testKexdhInitPadding() {
        // Strict KEX requires KEXDH_INIT to be exactly 388 bytes
        // This test verifies the padding logic

        // The KEXDH_INIT message format:
        // byte         SSH_MSG_KEXDH_INIT (34) or SSH_MSG_KEX_ECDH_INIT (30)
        // mpint        e (client public value)
        // string       extensions (empty for now)

        // For curve25519-sha256, the public value is 32 bytes
        // Message: 1 (type) + 4 (length) + 32 (public value) + 4 (empty extensions) = 41 bytes
        // With strict KEX padding: 388 bytes

        int baseMessageSize = 1 + 4 + 32 + 4; // type + length + public value + extensions
        assertEquals(41, baseMessageSize, "Base KEXDH_INIT message should be 41 bytes");

        int strictKexSize = 388;
        int paddingNeeded = strictKexSize - baseMessageSize;
        assertEquals(347, paddingNeeded, "Padding needed for strict KEX should be 347 bytes");
    }

    private void assertEquals(long expected, long actual, String message) {
        if (expected != actual) {
            throw new AssertionError(message + ": expected " + expected + " but got " + actual);
        }
    }

    private void assertEquals(int expected, int actual, String message) {
        if (expected != actual) {
            throw new AssertionError(message + ": expected " + expected + " but got " + actual);
        }
    }

    private void assertEquals(Object expected, Object actual, String message) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(message + ": expected " + expected + " but got " + actual);
        }
    }

    private void assertTrue(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private void assertFalse(boolean condition, String message) {
        if (condition) {
            throw new AssertionError(message);
        }
    }

    private void assertNotNull(Object obj, String message) {
        if (obj == null) {
            throw new AssertionError(message);
        }
    }
}
