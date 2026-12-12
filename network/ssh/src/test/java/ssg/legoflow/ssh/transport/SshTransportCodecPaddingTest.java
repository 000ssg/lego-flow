package ssg.legoflow.ssh.transport;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

/**
 * Comprehensive tests for SSH packet padding calculations.
 * Verifies RFC 4253 section 6 requirements.
 */
class SshTransportCodecPaddingTest {

    @Test
    void testPadLenCalculationFor388BytePayload() {
        // Strict KEX requires KEXINIT to be exactly 388 bytes payload
        // RFC 4253: total wire = 4 + packet_length must be multiple of 8
        // packet_length = 1 + 388 + padLen
        // For 388-byte payload: (4 + 1 + 388 + padLen) % 8 == 0
        // = (393 + padLen) % 8 == 0
        // padLen = 8 - (393 % 8) = 8 - 1 = 7, and 7 >= 4, so padLen = 7
        SshTransportCodec codec = new SshTransportCodec();

        // Create a 388-byte payload (strict KEX size)
        byte[] payload = new byte[388];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i & 0xFF);
        }

        byte[] encoded = codec.encode(payload);

        // Parse the encoded packet
        // Format: [pktLen:4][padLen:1][payload:388][padding]
        int pktLen = (encoded[0] & 0xFF) << 24 | (encoded[1] & 0xFF) << 16 |
                     (encoded[2] & 0xFF) << 8 | (encoded[3] & 0xFF);
        int padLen = encoded[4] & 0xFF;

        // Verify packet length
        assertThat(pktLen).isEqualTo(1 + 388 + padLen);

        // Verify total wire size: 4 + pktLen
        assertThat(encoded.length).isEqualTo(4 + pktLen);

        // For 388-byte payload:
        // padLen = 8 - ((4 + 1 + 388) % 8) = 8 - 1 = 7
        // Since 7 >= 4, padLen stays 7
        assertThat(padLen).isEqualTo(7);

        // Total packet = 4 + 1 + 388 + 7 = 400 bytes
        assertThat(encoded.length).isEqualTo(400);

        System.out.println("PadLen for 388-byte payload: " + padLen);
        System.out.println("Total packet size: " + encoded.length);
    }

    @Test
    void testPadLenCalculationForSmallPayload() {
        SshTransportCodec codec = new SshTransportCodec();

        byte[] payload = new byte[10];
        byte[] encoded = codec.encode(payload);

        int pktLen = (encoded[0] & 0xFF) << 24 | (encoded[1] & 0xFF) << 16 |
                     (encoded[2] & 0xFF) << 8 | (encoded[3] & 0xFF);
        int padLen = encoded[4] & 0xFF;

        // RFC 4253: total wire = 4 + packet_length must be multiple of 8
        // packet_length = 1 + payload + padLen
        // For 10-byte payload: (4 + 1 + 10 + padLen) % 8 == 0
        // padLen = 8 - ((15) % 8) = 1, but padLen >= 4, so padLen = 9
        assertThat(padLen).isEqualTo(9);

        // Total wire = 4 + 1 + 10 + 9 = 24
        assertThat(encoded.length).isEqualTo(24);

        System.out.println("PadLen for 10-byte payload: " + padLen);
    }

    @Test
    void testPadLenCalculationFor74ByteKexdhInit() {
        SshTransportCodec codec = new SshTransportCodec();

        // KEXDH_INIT payload is 74 bytes (type + public value + extensions)
        byte[] payload = new byte[74];
        payload[0] = 30; // SSH_MSG_KEX_ECDH_INIT
        byte[] pubValue = new byte[65];
        pubValue[0] = 0x04; // Uncompressed point format
        System.arraycopy(pubValue, 0, payload, 5, 65);

        byte[] encoded = codec.encode(payload);

        int pktLen = (encoded[0] & 0xFF) << 24 | (encoded[1] & 0xFF) << 16 |
                     (encoded[2] & 0xFF) << 8 | (encoded[3] & 0xFF);
        int padLen = encoded[4] & 0xFF;

        // RFC 4253: total wire = 4 + packet_length must be multiple of 8
        // For 74-byte payload: (4 + 1 + 74 + padLen) % 8 == 0
        // = (79 + padLen) % 8 == 0
        // padLen = 8 - (79 % 8) = 8 - 7 = 1, but padLen >= 4, so padLen = 9
        assertThat(padLen).isEqualTo(9);

        // Total packet = 4 + 1 + 74 + 9 = 88 bytes
        assertThat(encoded.length).isEqualTo(88);

        System.out.println("PadLen for 74-byte KEXDH_INIT: " + padLen);
        System.out.println("Total packet size: " + encoded.length);
    }

    @Test
    void testDecodeRoundTripWithPadding() throws Exception {
        SshTransportCodec codec = new SshTransportCodec();
        
        byte[] payload = new byte[388];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i & 0xFF);
        }
        
        byte[] encoded = codec.encode(payload);
        byte[] decoded = codec.decode(encoded);
        
        assertThat(decoded).isEqualTo(payload);
    }
}
