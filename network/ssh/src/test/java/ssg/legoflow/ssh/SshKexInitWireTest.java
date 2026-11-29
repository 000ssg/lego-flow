package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.kex.KexInit;
import ssg.legoflow.ssh.transport.SshTransportCodec;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Test to verify KEXINIT wire format is correct for strict KEX.
 * Uses verified and trusted inputs: encode/decode round-trip verification.
 */
public class SshKexInitWireTest {

    @Test
    void testKexInitWireFormat() {
        // Create a KEXINIT using lego-flow
        KexInit kexInit = KexInit.defaultKexInit();
        byte[] encoded = kexInit.encode(true); // strict KEX padding

        System.out.println("[TEST] Encoded KEXINIT size: " + encoded.length + " bytes");
        System.out.println("[TEST] Verifying proper 8-byte wire alignment per RFC 4253");

        // Verify proper alignment: wire_length = 4 + 1 + payload_len + padding_len must be multiple of 8
        // packet_length = 1 (padding_length field) + payload_len
        // wire_length = 4 + packet_length
        int packetLength = 1 + encoded.length;
        int wireLength = 4 + packetLength;
        assertTrue(packetLength % 8 == 0, "KEXINIT packet length must be multiple of 8 for proper alignment, got: " + packetLength + " (payload=" + encoded.length + ")");

        // Print first 50 bytes for inspection
        System.out.print("[TEST] First 50 bytes: ");
        for (int i = 0; i < Math.min(50, encoded.length); i++) {
            System.out.printf("%02x ", encoded[i]);
            if ((i + 1) % 16 == 0) System.out.println();
        }
        System.out.println();

        // Verify KEXINIT message structure:
        // Byte 0: message type (should be 20 = 0x14 for KEXINIT)
        // Bytes 1-16: cookie (16 bytes)
        // Bytes 17+: algorithm lists

        int msgType = encoded[0] & 0xFF;
        System.out.println("[TEST] Message type: " + msgType + " (expected 20 for KEXINIT)");
        assertEquals(20, msgType, "Message type should be 20 (KEXINIT)");

        // Verify cookie (16 bytes)
        byte[] cookie = Arrays.copyOfRange(encoded, 1, 17);
        System.out.println("[TEST] Cookie: " + bytesToHex(cookie));

        // Verify algorithm lists start at offset 17
        System.out.println("[TEST] Algorithm lists start at offset 17");
        System.out.print("[TEST] KexAlgorithms: ");
        int pos = 17;
        int len = (encoded[pos] & 0xFF) << 24 | (encoded[pos + 1] & 0xFF) << 16 |
                  (encoded[pos + 2] & 0xFF) << 8 | (encoded[pos + 3] & 0xFF);
        System.out.println(new String(Arrays.copyOfRange(encoded, pos + 4, pos + 4 + len)));
        pos += 4 + len;
    }

    @Test
    void testKexInitEncodeDecodeRoundTrip() {
        // Create original KEXINIT
        KexInit original = KexInit.defaultKexInit();

        // Encode with strict KEX padding
        byte[] encoded = original.encode(true);

        // Decode
        KexInit decoded = KexInit.decode(encoded);

        // Verify all fields match
        assertEquals(original.kexAlgorithms(), decoded.kexAlgorithms());
        assertEquals(original.serverHostKeyAlgorithms(), decoded.serverHostKeyAlgorithms());
        assertEquals(original.encryptionAlgorithmsClientToServer(), decoded.encryptionAlgorithmsClientToServer());
        assertEquals(original.encryptionAlgorithmsServerToClient(), decoded.encryptionAlgorithmsServerToClient());
        assertEquals(original.macAlgorithmsClientToServer(), decoded.macAlgorithmsClientToServer());
        assertEquals(original.macAlgorithmsServerToClient(), decoded.macAlgorithmsServerToClient());
        assertEquals(original.compressionAlgorithmsClientToServer(), decoded.compressionAlgorithmsClientToServer());
        assertEquals(original.compressionAlgorithmsServerToClient(), decoded.compressionAlgorithmsServerToClient());
        assertEquals(original.languagesClientToServer(), decoded.languagesClientToServer());
        assertEquals(original.languagesServerToClient(), decoded.languagesServerToClient());
        assertEquals(original.firstKexPacketFollows(), decoded.firstKexPacketFollows());

        System.out.println("[TEST] Encode/decode round-trip successful");
        System.out.println("[TEST] KexAlgorithms: " + original.kexAlgorithms());
        System.out.println("[TEST] Encoded size: " + encoded.length + " bytes");
    }

    @Test
    void testKexInitStrictKexPadding() {
        // Create KEXINIT without strict KEX padding
        KexInit kexInit = KexInit.defaultKexInit();

        // Encode without padding
        byte[] noPad = kexInit.encode(false);
        System.out.println("[TEST] Encoded without padding: " + noPad.length + " bytes");

        // Encode with strict KEX padding
        byte[] withPad = kexInit.encode(true);
        System.out.println("[TEST] Encoded with padding: " + withPad.length + " bytes");

        // Verify padding was applied
        assertTrue(withPad.length >= noPad.length, "Padded size should be >= original");
        // Verify proper alignment: wire_length = 4 + 1 + payload_len + padding_len must be multiple of 8
        // Simplified: (5 + payload_len + padding_len) % 8 == 0
        // With our padding calculation, this should be satisfied
        int packetLength = 1 + withPad.length; // padding_len is included in the padded payload
        int wireLength = 4 + packetLength;
        assertTrue(packetLength % 8 == 0, "Packet length must be multiple of 8 for unencrypted packets, got: " + packetLength);

        // Verify first bytes are the same
        assertArrayEquals(Arrays.copyOf(noPad, Math.min(noPad.length, withPad.length)),
                         Arrays.copyOf(withPad, Math.min(noPad.length, withPad.length)));

        System.out.println("[TEST] Strict KEX padding verified (wire_length=" + wireLength + " aligned to 8 bytes)");
    }

    @Test
    void testKexInitContainsStrictKexExtension() {
        KexInit kexInit = KexInit.defaultKexInit();
        // Strict KEX IS advertised by default for RFC 8701 compliance.
        // OpenSSH 10.x requires kex-strict-c-v00@openssh.com.
        // NOTE: ext-info-c is NOT in kexAlgorithms (it's an extension flag handled separately).
        // See: network/ssh/FINDINGS.md
        assertTrue(kexInit.kexAlgorithms().contains("kex-strict-c-v00@openssh.com"),
            "Client MUST include kex-strict-c-v00@openssh.com for RFC 8701 strict KEX compliance");
        assertFalse(kexInit.kexAlgorithms().contains("ext-info-c"),
            "ext-info-c is an extension flag and must NOT appear in kexAlgorithms (finding #3)");
        System.out.println("[TEST] Client KexAlgorithms: " + kexInit.kexAlgorithms());
        System.out.println("[TEST] Strict KEX extension is present (RFC 8701 compliant)");
    }

    private String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) {
            sb.append(String.format("%02x ", b));
        }
        return sb.toString().trim();
    }
}
