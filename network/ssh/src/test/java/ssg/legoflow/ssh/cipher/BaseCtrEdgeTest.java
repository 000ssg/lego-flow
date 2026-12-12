package ssg.legoflow.ssh.cipher;

import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.*;

/**
 * Edge behaviour of the AES-CTR base cipher: capability constants, IV
 * validation, use-before-init, and the update/doFinal output join (a
 * non-block-aligned input exercises both halves of the join).
 */
class BaseCtrEdgeTest {

    private static final byte[] KEY = new byte[32];
    private static final byte[] IV = new byte[16];

    private static Aes256Ctr cipher() {
        var c = new Aes256Ctr();
        c.init(KEY, IV, true);
        return c;
    }

    @Test
    void capabilityConstants() {
        var c = new Aes256Ctr();
        assertThat(c.name()).isEqualTo("aes256-ctr");
        assertThat(c.blockSize()).isEqualTo(16);
        assertThat(c.ivSize()).isEqualTo(16);
        assertThat(c.nonceLen()).isEqualTo(16);
        assertThat(c.isAead()).isFalse();
        assertThat(c.authTagLength()).isZero();
        assertThat(c.isPayloadOnly()).isFalse();
    }

    @Test
    void shortIvIsRejected() {
        assertThatThrownBy(() -> new Aes256Ctr().init(KEY, new byte[15], true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("16 bytes");
    }

    @Test
    void useBeforeInitThrows() {
        var c = new Aes256Ctr();
        assertThatThrownBy(c::currentIv)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not initialized");
        assertThatThrownBy(() -> c.encrypt(new byte[16]))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not initialized");
        assertThatThrownBy(() -> c.decrypt(new byte[16]))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not initialized");
    }

    @Test
    void nonBlockAlignedInputJoinsUpdateAndDoFinal() {
        byte[] input = new byte[17]; // 1 full block + 1 byte -> both halves non-empty
        Arrays.fill(input, (byte) 0x42);
        var c = cipher();
        byte[] out = c.encrypt(input);
        assertThat(out).hasSameSizeAs(input);

        // decrypting with a fresh cipher in the same state must recover the input
        var d = new Aes256Ctr();
        d.init(KEY, IV, false);
        assertThat(d.decrypt(out)).isEqualTo(input);
    }

    @Test
    void emptyInputRoundTripsToEmpty() {
        var c = cipher();
        assertThat(c.encrypt(new byte[0])).isEmpty();
    }

    @Test
    void currentIvAdvancesWithConsumedBlocks() {
        var c = cipher();
        byte[] base = c.currentIv().clone();
        c.encrypt(new byte[48]); // 3 blocks
        byte[] after = c.currentIv();
        // counter lives in the low 64 bits (bytes 8..15), default big-endian order
        long ctrBefore = java.nio.ByteBuffer.wrap(base, 8, 8).getLong();
        long ctrAfter = java.nio.ByteBuffer.wrap(after, 8, 8).getLong();
        assertThat(ctrAfter).isEqualTo(ctrBefore + 3);
    }
}
