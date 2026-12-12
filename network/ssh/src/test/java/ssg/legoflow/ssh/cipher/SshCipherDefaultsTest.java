package ssg.legoflow.ssh.cipher;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.*;

/**
 * The {@link SshCipher} interface doubles as a capability probe: real
 * ciphers override only what they support and the defaults must behave as
 * documented — inert no-ops for state setters, {@code false} for
 * {@link SshCipher#isPayloadOnly()}, a zero-length nonce from
 * {@link SshCipher#makeNonce(long)}, and {@link UnsupportedOperationException}
 * for the operations the implementing cipher does not provide.
 */
class SshCipherDefaultsTest {

    /** A cipher that overrides only the abstract members — every default is live. */
    private static final class BareCipher implements SshCipher {
        @Override public String name() { return "bare-test-cipher"; }
        @Override public int blockSize() { return 16; }
        @Override public int keySize() { return 16; }
        @Override public int ivSize() { return 16; }
        @Override public int nonceLen() { return 12; }
        @Override public boolean isAead() { return false; }
        @Override public int authTagLength() { return 0; }
        @Override public void init(byte[] key, byte[] iv, boolean encrypt) { }
    }

    @Test
    void stateSettersAreInertNoOps() {
        var cipher = new BareCipher();
        assertThatCode(() -> cipher.setSequenceNumber(42L)).doesNotThrowAnyException();
        assertThatCode(() -> cipher.setAad(new byte[]{1, 2, 3, 4})).doesNotThrowAnyException();
        assertThatCode(() -> cipher.clearAad()).doesNotThrowAnyException();
    }

    @Test
    void isPayloadOnlyDefaultsFalse() {
        assertThat(new BareCipher().isPayloadOnly()).isFalse();
    }

    @Test
    void makeNonceDefaultsToZeroLengthNonce() {
        byte[] nonce = new BareCipher().makeNonce(7L);
        assertThat(nonce).hasSize(12);
        assertThat(nonce).containsOnly((byte) 0);
    }

    @Test
    void unsupportedOperationsThrow() {
        var cipher = new BareCipher();
        assertThatThrownBy(() -> cipher.encryptWithAad(new byte[16], new byte[4]))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> cipher.decryptWithAad(new byte[32], new byte[4]))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> cipher.encrypt(new byte[16]))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> cipher.decrypt(new byte[16]))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> cipher.decryptHeaderLength(new byte[4], 0L))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("does not encrypt its length field");
        assertThatThrownBy(() -> cipher.encryptPayload(new byte[16]))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("does not support payload-level encryption");
        assertThatThrownBy(() -> cipher.decryptPayload(new byte[20]))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("does not support payload-level decryption");
    }
}
