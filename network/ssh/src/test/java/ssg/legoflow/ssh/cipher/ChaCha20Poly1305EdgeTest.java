package ssg.legoflow.ssh.cipher;

import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.*;

/**
 * Edge behaviour of the hand-rolled ChaCha20-Poly1305: capability constants,
 * use-before-init, frame-size validation, the Poly1305 key-size guard, and
 * the RFC 8439 section 2.3.2 keystream block golden vector (the block
 * generator is package-private and pinned here so a core regression cannot
 * hide behind the encrypt/decrypt round trip).
 */
class ChaCha20Poly1305EdgeTest {

    private static final byte[] KEY64 = new byte[64];

    static {
        for (int i = 0; i < 64; i++) KEY64[i] = (byte) i;
    }

    private static ChaCha20Poly1305 init() {
        var c = new ChaCha20Poly1305();
        c.init(KEY64, new byte[0], true);
        return c;
    }

    @Test
    void capabilityConstants() {
        var c = new ChaCha20Poly1305();
        assertThat(c.name()).isEqualTo("chacha20-poly1305@openssh.com");
        assertThat(c.blockSize()).isEqualTo(8);
        assertThat(c.keySize()).isEqualTo(64);
        assertThat(c.ivSize()).isZero();
        assertThat(c.isAead()).isTrue();
        assertThat(c.authTagLength()).isEqualTo(16);
        assertThat(c.nonceLen()).isEqualTo(4);
        assertThat(c.isPayloadOnly()).isTrue();
    }

    @Test
    void useBeforeInitThrows() {
        var c = new ChaCha20Poly1305();
        assertThatThrownBy(() -> c.encryptPayload(new byte[1]))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not initialized");
        assertThatThrownBy(() -> c.decryptPayload(new byte[20]))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not initialized");
        assertThatThrownBy(() -> c.decryptHeaderLength(new byte[4], 0L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not initialized");
    }

    @Test
    void shortFrameIsRejected() {
        assertThatThrownBy(() -> init().decryptPayload(new byte[19]))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("frame too short");
    }

    @Test
    void shortEncLenIsRejected() {
        assertThatThrownBy(() -> init().decryptHeaderLength(new byte[3], 0L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Need 4 bytes");
    }

    @Test
    void poly1305KeySizeGuard() {
        var c = init();
        assertThatThrownBy(() -> c.poly1305(null, new byte[1]))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("32 bytes");
        assertThatThrownBy(() -> c.poly1305(new byte[16], new byte[1]))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("32 bytes");
    }

    @Test
    void rfc8439Section232KeystreamBlock() {
        // RFC 8439 section 2.3.2: key 00:01:...:1f, counter 1,
        // nonce 00:00:00:09:00:00:00:4a:00:00:00:00
        byte[] key = new byte[32];
        for (int i = 0; i < 32; i++) key[i] = (byte) i;
        byte[] nonce12 = {0, 0, 0, 9, 0, 0, 0, 0x4a, 0, 0, 0, 0};
        byte[] block = ChaCha20Poly1305.chacha20BlockRfc(key, 1, nonce12);
        assertThat(block).hasSize(64);
        // RFC 8439 2.3.2 result, first 16 bytes
        byte[] expected = {0x10, (byte) 0xf1, (byte) 0xe7, (byte) 0xe4, (byte) 0xd1, 0x3b,
                0x59, 0x15, 0x50, 0x0f, (byte) 0xdd, 0x1f, (byte) 0xa3, 0x20, 0x71, (byte) 0xc4};
        assertThat(Arrays.copyOf(block, 16)).isEqualTo(expected);
    }

    @Test
    void payloadFrameRoundTrip() {
        byte[] payload = "payload-with-padding-padding".getBytes();
        var enc = init();
        enc.setSequenceNumber(5);
        byte[] frame = enc.encryptPayload(payload);
        assertThat(frame).hasSize(4 + payload.length + 16);

        var dec = init();
        dec.setSequenceNumber(5);
        assertThat(dec.decryptPayload(frame)).isEqualTo(payload);
    }

    @Test
    void headerLengthMatchesEncryptedFrame() {
        byte[] payload = new byte[77];
        var enc = init();
        enc.setSequenceNumber(9);
        byte[] frame = enc.encryptPayload(payload);
        assertThat(frame).hasSize(4 + payload.length + 16);

        var dec = init();
        assertThat(dec.decryptHeaderLength(Arrays.copyOfRange(frame, 0, 4), 9L))
                .isEqualTo(payload.length);
    }

    @Test
    void corruptedFrameFailsTagVerification() {
        byte[] payload = "tamper-me".getBytes();
        var enc = init();
        byte[] frame = enc.encryptPayload(payload);
        frame[frame.length - 1] ^= 0x01; // flip a tag bit

        var dec = init();
        assertThatThrownBy(() -> dec.decryptPayload(frame))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("tag verification failed");
    }
}
