package ssg.legoflow.network.snmp.security;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
/**
 * Tests for {@link UsmKeyUtils} key derivation and localization.
 *
 * @since 0.1.0
 */
class UsmKeyUtilsTest {

    @Test
    void testPasswordToKeyMd5ProducesCorrectLength() {
        byte[] key = UsmKeyUtils.passwordToKey("maplesyrup", "MD5");
        assertThat(key).hasSize(16); // MD5 produces 16 bytes
    }

    @Test
    void testPasswordToKeySha1ProducesCorrectLength() {
        byte[] key = UsmKeyUtils.passwordToKey("maplesyrup", "SHA-1");
        assertThat(key).hasSize(20); // SHA-1 produces 20 bytes
    }

    @Test
    void testPasswordToKeyIsDeterministic() {
        byte[] key1 = UsmKeyUtils.passwordToKey("testpassword", "MD5");
        byte[] key2 = UsmKeyUtils.passwordToKey("testpassword", "MD5");
        assertThat(key1).isEqualTo(key2);
    }

    @Test
    void testDifferentPasswordsProduceDifferentKeys() {
        byte[] key1 = UsmKeyUtils.passwordToKey("password1", "MD5");
        byte[] key2 = UsmKeyUtils.passwordToKey("password2", "MD5");
        assertThat(key1).isNotEqualTo(key2);
    }

    @Test
    void testLocalizeKeyMd5() {
        byte[] masterKey = UsmKeyUtils.passwordToKey("maplesyrup", "MD5");
        byte[] engineId = new byte[]{0x01, 0x02, 0x03, 0x04};
        byte[] localizedKey = UsmKeyUtils.localizeKey(masterKey, engineId, "MD5");

        assertThat(localizedKey).hasSize(16);
        assertThat(localizedKey).isNotEqualTo(masterKey);
    }

    @Test
    void testLocalizeKeySha1() {
        byte[] masterKey = UsmKeyUtils.passwordToKey("maplesyrup", "SHA-1");
        byte[] engineId = new byte[]{0x01, 0x02, 0x03, 0x04};
        byte[] localizedKey = UsmKeyUtils.localizeKey(masterKey, engineId, "SHA-1");

        assertThat(localizedKey).hasSize(20);
    }

    @Test
    void testLocalizeKeyWithDifferentEngineIds() {
        byte[] masterKey = UsmKeyUtils.passwordToKey("testpw", "MD5");
        byte[] key1 = UsmKeyUtils.localizeKey(masterKey, new byte[]{0x01}, "MD5");
        byte[] key2 = UsmKeyUtils.localizeKey(masterKey, new byte[]{0x02}, "MD5");

        assertThat(key1).isNotEqualTo(key2);
    }

    @Test
    void testDeriveLocalizedKey() {
        byte[] engineId = new byte[]{0x0A, 0x0B, 0x0C};
        byte[] key = UsmKeyUtils.deriveLocalizedKey("secret", engineId, AuthProtocol.HMAC_MD5_96);
        assertThat(key).hasSize(16);
    }

    @Test
    void testDeriveLocalizedKeyNoneReturnsEmpty() {
        byte[] key = UsmKeyUtils.deriveLocalizedKey("secret", new byte[]{1}, AuthProtocol.NONE);
        assertThat(key).isEmpty();
    }

    @Test
    void testDerivePrivLocalizedKey() {
        byte[] engineId = new byte[]{0x01, 0x02};
        byte[] key = UsmKeyUtils.derivePrivLocalizedKey("privpass", engineId,
                AuthProtocol.HMAC_SHA_96, PrivProtocol.AES_128_CFB);
        assertThat(key).hasSize(16);
    }

    @Test
    void testDerivePrivLocalizedKeyDesFromMd5() {
        byte[] engineId = new byte[]{0x01, 0x02};
        byte[] key = UsmKeyUtils.derivePrivLocalizedKey("privpass", engineId,
                AuthProtocol.HMAC_MD5_96, PrivProtocol.DES_CBC);
        assertThat(key).hasSize(16);
    }

    @Test
    void testDerivePrivLocalizedKeyNoneReturnsEmpty() {
        byte[] key = UsmKeyUtils.derivePrivLocalizedKey("secret", new byte[]{1},
                AuthProtocol.HMAC_MD5_96, PrivProtocol.NONE);
        assertThat(key).isEmpty();
    }

    @Test
    void testDerivationMatchesRfc3414A2GoldenVectors() {
        // RFC 3414 A.2 end to end: password -> (cyclic repetition to
        // 1,048,576 bytes, SHA-1) master key -> SHA-1(master||engineID||
        // master) localized key. The golden values were computed with an
        // INDEPENDENT implementation (Python hashlib, the spec's exact
        // block loop) and PROVEN LIVE against net-snmp 5.9.4: the agent
        // verified a request HMAC signed with the derived authpass key and
        // the manager verified the agent's response HMAC with the same
        // derivation (the live authPriv round trip). A derivation
        // regression (wrong expansion size, wrong localization order,
        // wrong hash) cannot survive this pin.
        byte[] engineId = hex("80001f8880e08ea4772e9f2b6b00000000"); // live capture
        assertThat(hex(UsmKeyUtils.passwordToKey("authpass", "SHA-1")))
                .as("master key (1 MB expansion, SHA-1)")
                .isEqualTo("bb2f2d7f6cc9ede895e13213e49ab2da97c1b86a");
        assertThat(hex(UsmKeyUtils.passwordToKey("privpass", "SHA-1")))
                .isEqualTo("d76f7a7893bae9e0bb614a7470dccaa4740bb5f8");
        assertThat(hex(UsmKeyUtils.deriveLocalizedKey("authpass", engineId,
                AuthProtocol.HMAC_SHA_96)))
                .as("localized auth key")
                .isEqualTo("b013059ef9f4b60943d307b8b341d68e4720fec1");
        assertThat(hex(UsmKeyUtils.derivePrivLocalizedKey("privpass", engineId,
                AuthProtocol.HMAC_SHA_96, PrivProtocol.AES_128_CFB)))
                .as("localized privacy key truncated to the AES-128 key length")
                .isEqualTo("ad43e816d43ae1f15e0053ae579f6943");
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private static byte[] hex(String s) {
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) {
            b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        }
        return b;
    }

    @Test
    void testPasswordToKeyRejectsNull() {
        assertThatThrownBy(() -> UsmKeyUtils.passwordToKey(null, "MD5"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void testPasswordToKeyRejectsEmpty() {
        assertThatThrownBy(() -> UsmKeyUtils.passwordToKey("", "MD5"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
