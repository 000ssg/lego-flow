package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.kex.EcdhSha2Nistp256;
import ssg.legoflow.ssh.kex.KexAlgorithm;
import ssg.legoflow.ssh.transport.SshTransportCodec;

import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Compare our KEXDH_INIT with expected format.
 */
public class SshOpenSshKexDhInitTest {

    @Test
    void testKexDhInitFormat() throws Exception {
        // Generate our ECDH key pair
        KexAlgorithm kexAlgo = new EcdhSha2Nistp256();
        kexAlgo.init();
        byte[] e = kexAlgo.localPublicValue();

        System.err.println("[ECDH] Public value length: " + e.length);
        System.err.println("[ECDH] Public value hex: " + bytesToHex(e));
        System.err.println("[ECDH] Public value first byte: 0x" + Integer.toHexString(e[0] & 0xFF));

        // Build KEXDH_INIT message
        byte[] kexInitMsg = buildKexInitMessage(kexAlgo, e);
        System.err.println("[KEXDH_INIT] Total length: " + kexInitMsg.length);
        System.err.println("[KEXDH_INIT] Hex: " + bytesToHex(kexInitMsg));

        // Parse and validate
        ByteBuffer buf = ByteBuffer.wrap(kexInitMsg);

        // Message type
        byte msgType = buf.get();
        assertEquals(30, msgType, "Message type should be SSH_MSG_KEX_ECDH_INIT (30)");
        System.err.println("[KEXDH_INIT] Message type: " + msgType);

        // Length of public value
        int length = buf.getInt();
        assertEquals(e.length, length, "Length should match public value length");
        System.err.println("[KEXDH_INIT] Length: " + length);

        // Public value
        byte[] publicValue = new byte[length];
        buf.get(publicValue);

        // Validate EC point format
        assertEquals(0x04, publicValue[0], "EC point should use uncompressed format (0x04)");
        assertEquals(65, publicValue.length, "EC point should be 65 bytes (0x04 || 32B x || 32B y)");
        System.err.println("[KEXDH_INIT] EC point format: valid (uncompressed)");
        System.err.println("[KEXDH_INIT] EC point hex: " + bytesToHex(publicValue));

        // Verify no extra bytes
        assertFalse(buf.hasRemaining(), "No extra bytes should remain");

        System.err.println("[KEXDH_INIT] Format validation: PASSED");
    }

    private byte[] buildKexInitMessage(KexAlgorithm kexAlgo, byte[] e) throws Exception {
        ByteBuffer buf = ByteBuffer.allocate(1024);
        buf.put((byte) 30); // SSH_MSG_KEX_ECDH_INIT
        buf.putInt(e.length);
        buf.put(e);
        buf.flip();
        byte[] result = new byte[buf.remaining()];
        buf.get(result);
        return result;
    }

    private String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) {
            sb.append(String.format("%02x ", b & 0xFF));
        }
        return sb.toString().trim();
    }
}
