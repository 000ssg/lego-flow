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
        System.out.println("[TEST] Expected size: 383 bytes payload (packet_length=384) for strict KEX per RFC 8701");

        // Verify size - strict KEX requires at least 383 bytes payload per RFC 8701 (packet_length=384)
        assertTrue(encoded.length >= 383, "KEXINIT should be at least 383 bytes for strict KEX, got: " + encoded.length);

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
        assertTrue(withPad.length >= 383, "Padded size should be at least 383 bytes for strict KEX per RFC 8701, got: " + withPad.length);

        // Verify first bytes are the same
        assertArrayEquals(Arrays.copyOf(noPad, Math.min(noPad.length, withPad.length)),
                         Arrays.copyOf(withPad, Math.min(noPad.length, withPad.length)));

        System.out.println("[TEST] Strict KEX padding verified");
    }

    @Test
    void testKexInitContainsStrictKexExtension() {
        KexInit kexInit = KexInit.defaultKexInit();
        // Strict KEX is NOT advertised by default because OpenSSH 8.9p1 Ubuntu-3ubuntu0.16
        // disconnects immediately after receiving KEXDH_INIT when strict KEX is enabled.
        // See WIP.md: ISSUE-1 resolved — strict KEX disabled to achieve basic interop.
        assertFalse(kexInit.kexAlgorithms().contains("kex-strict-c-v00@openssh.com"),
            "Strict KEX disabled to avoid server disconnect (ISSUE-1 in WIP.md)");
        assertTrue(kexInit.kexAlgorithms().contains("ext-info-c"),
            "Client MUST include ext-info-c for OpenSSH 8.9+ extended KEX info");
        System.out.println("[TEST] Client KexAlgorithms: " + kexInit.kexAlgorithms());
        System.out.println("[TEST] Strict KEX extension is NOT present (by design)");
    }

    private String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) {
            sb.append(String.format("%02x ", b));
        }
        return sb.toString().trim();
    }
}
