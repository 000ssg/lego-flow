package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.kex.KexInit;
import ssg.legoflow.ssh.transport.SshTransportCodec;

import java.nio.ByteBuffer;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit test to verify KEXINIT encoding/decoding.
 */
class SshKexInitTest {

    @Test
    void testKexInitEncodeDecode() {
        KexInit original = KexInit.defaultKexInit();
        byte[] encoded = original.encode(true);

        System.out.println("[TEST] Encoded KEXINIT size: " + encoded.length);
        System.out.println("[TEST] Expected: payload >= 383 (strict KEX per RFC 8701)");

        // Size should be at least 383 (strict KEX payload size per RFC 8701: packet_length=384, payload=383)
        assertThat(encoded).hasSizeGreaterThanOrEqualTo(383);

        // Decode
        KexInit decoded = KexInit.decode(encoded);

        System.out.println("[TEST] Decoded KEXINIT size: " + encoded.length);
        System.out.println("[TEST] KexAlgorithms: " + decoded.kexAlgorithms());
        System.out.println("[TEST] HostKeyAlgorithms: " + decoded.serverHostKeyAlgorithms());

        assertThat(decoded.kexAlgorithms()).isEqualTo(original.kexAlgorithms());
        assertThat(decoded.serverHostKeyAlgorithms()).isEqualTo(original.serverHostKeyAlgorithms());
    }
    
    @Test
    void testKexInitEncodeDebug() {
        KexInit original = KexInit.defaultKexInit();
        
        // Encode without padding first
        ByteBuffer buf = ByteBuffer.allocate(8192);
        buf.put((byte) 20); // SSH_MSG_KEXINIT
        buf.put(original.cookie());
        SshTransportCodec.writeNameList(buf, original.kexAlgorithms());
        SshTransportCodec.writeNameList(buf, original.serverHostKeyAlgorithms());
        SshTransportCodec.writeNameList(buf, original.encryptionAlgorithmsClientToServer());
        SshTransportCodec.writeNameList(buf, original.encryptionAlgorithmsServerToClient());
        SshTransportCodec.writeNameList(buf, original.macAlgorithmsClientToServer());
        SshTransportCodec.writeNameList(buf, original.macAlgorithmsServerToClient());
        SshTransportCodec.writeNameList(buf, original.compressionAlgorithmsClientToServer());
        SshTransportCodec.writeNameList(buf, original.compressionAlgorithmsServerToClient());
        SshTransportCodec.writeNameList(buf, original.languagesClientToServer());
        SshTransportCodec.writeNameList(buf, original.languagesServerToClient());
        SshTransportCodec.writeBoolean(buf, original.firstKexPacketFollows());
        buf.putInt(0); // reserved
        buf.flip();
        
        byte[] originalEncoded = new byte[buf.remaining()];
        buf.get(originalEncoded);
        
        System.out.println("[TEST] Original encoded size (no padding): " + originalEncoded.length);
        System.out.println("[TEST] Padding needed: " + (383 - originalEncoded.length));
        
        // Now encode with padding
        byte[] padded = original.encode(true);
        System.out.println("[TEST] Padded size: " + padded.length);
        
        // Decode step by step
        ByteBuffer buf2 = ByteBuffer.wrap(padded);
        
        // Message type
        byte msgType = buf2.get();
        System.out.println("[TEST] msgType: " + msgType + ", position=" + buf2.position());
        
        // Cookie
        byte[] cookie = new byte[16];
        buf2.get(cookie);
        System.out.println("[TEST] cookie position=" + buf2.position());
        
        // Read all fields
        String kexAlgs = readString(buf2);
        System.out.println("[TEST] kexAlgs position=" + buf2.position());
        
        String hostKeyAlgs = readString(buf2);
        System.out.println("[TEST] hostKeyAlgs position=" + buf2.position());
        
        String encC2s = readString(buf2);
        System.out.println("[TEST] encC2s position=" + buf2.position());
        
        String encS2c = readString(buf2);
        System.out.println("[TEST] encS2c position=" + buf2.position());
        
        String macC2s = readString(buf2);
        System.out.println("[TEST] macC2s position=" + buf2.position());
        
        String macS2c = readString(buf2);
        System.out.println("[TEST] macS2c position=" + buf2.position());
        
        String compC2s = readString(buf2);
        System.out.println("[TEST] compC2s position=" + buf2.position());
        
        String compS2c = readString(buf2);
        System.out.println("[TEST] compS2c position=" + buf2.position());
        
        String langC2s = readString(buf2);
        System.out.println("[TEST] langC2s position=" + buf2.position());
        
        // Check if there's room for langS2c
        System.out.println("[TEST] Remaining before langS2c: " + buf2.remaining());
        System.out.println("[TEST] Buffer limit: " + buf2.limit());
        
        // Try to read langS2c
        try {
            String langS2c = readString(buf2);
            System.out.println("[TEST] langS2c: '" + langS2c + "', position=" + buf2.position());
        } catch (Exception e) {
            System.out.println("[TEST] ERROR reading langS2c: " + e.getMessage());
        }
    }
    
    private static String readString(ByteBuffer buf) {
        int length = buf.getInt();
        if (length < 0 || length > 35000) {
            throw new IllegalArgumentException("Invalid string length: " + length);
        }
        byte[] data = new byte[length];
        buf.get(data);
        return new String(data);
    }
}
