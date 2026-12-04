package ssg.legoflow.ssh.cipher;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;

import org.junit.jupiter.api.Test;

/**
 * Golden vectors pinning the chacha20-poly1305@openssh.com SSH construction to
 * real captured OpenSSH 8.9p1 wire bytes.
 *
 * <p>Round-trip tests (encrypt then decrypt with the same implementation)
 * cannot catch a state-layout or endianness mistake because both directions
 * share the error. These vectors are independent: each ciphertext was
 * produced by OpenSSH 8.9p1 itself (or a reference implementation verified
 * byte-for-byte against the compiled OpenSSH {@code cipher-chachapoly.c}),
 * so a passing test proves interop at the byte level.
 *
 * @since 0.2.0
 */
class ChaCha20Poly1305GoldenTest {

    /**
     * Golden vector from a real OpenSSH 8.9p1 session: first client->server packet (seqnr=3) of a captured chacha20-poly1305@openssh.com / curve25519-sha256 handshake. Plaintext is a 24-byte SERVICE_REQUEST for "ssh-userauth". Pins the seqnr state-word placement against real wire bytes.
     */
    @Test
    void testOpenSsh89CaptureFirstPacket() {
        byte[] key = hexDecode(
        "e344f3d6ba1e21c7ce460eea7ca218a4ca924a3dd4f7bdbcdebc37cb45179104" +
        "b40b5f0698618004c9e22960032bcae2f76d8dbe16825b8e3198ddba21e98e20");
        byte[] plaintext = hexDecode(
        "06050000000c7373682d7573657261757468385a454a9ffe");
        byte[] expectedFrame = hexDecode(
        "9586f672b47029bfb22bda89ec605c0faa087e6c5c82112aad92bac2b6504e96" +
        "d7faa767d44290253532f14c");

        // encrypt must reproduce the exact wire bytes
        ChaCha20Poly1305 encrypt = new ChaCha20Poly1305();
        encrypt.init(key, null, true);
        encrypt.setSequenceNumber(3);
        assertThat(encrypt.encryptPayload(plaintext)).isEqualTo(expectedFrame);

        // stateless header recovery: the encrypted length field decrypts to the body length
        assertThat(encrypt.decryptHeaderLength(Arrays.copyOf(expectedFrame, 4), 3)).isEqualTo(24);

        // decrypt returns the exact plaintext
        ChaCha20Poly1305 decrypt = new ChaCha20Poly1305();
        decrypt.init(key, null, false);
        decrypt.setSequenceNumber(3);
        assertThat(decrypt.decryptPayload(expectedFrame)).isEqualTo(plaintext);
    }

    /**
     * 130-byte body spans two full 64-byte ChaCha20 blocks plus 2 bytes: pins the counter increment across blocks (body stream starts at counter 1).
     */
    @Test
    void testGoldenVectorMultiBlockBody() {
        byte[] key = hexDecode(
        "59d8690dad94cb2c88ed9a7e605fc13b7bfbb0695ad3f7aa615082d1d1075ad5" +
        "2327bc61a67a0dbd9549ff8fa7d1d95e589a380c3ad200e04e9f278a8bb7c718");
        byte[] plaintext = hexDecode(
        "49cc90046167289471d4072a73762e2e1978f0e2e1a374e291ddfbdfab3a5ca2" +
        "b15511a49299596161280db63a61b6c824280c73f877de6fe7f087094189c86f" +
        "8165a78aa4ebce72c5d355ed701773a1dd82cdb37748eaa4b68bb906cbe2a834" +
        "4d073d575712e05db8d3d6bd7346d6ced6ff462a56a459bb36a50f3e2ace055e" +
        "b087");
        byte[] expectedFrame = hexDecode(
        "0d888d54988a54f52dd868c83e26bd30d744f6d9a351f93291603742237a008c" +
        "c55e01f0a5edf450535599670bee87872121ca838205e92ed961828c5cc97a39" +
        "6d2892faa9fd20d47b0adbc2fb810bad5ce465ed5fcf5bb934b88416708659b9" +
        "19ea8758823c61ec008d5bc85116045d3af2981bcd9004f663a7271b517351cf" +
        "bb91f66dbe263392b5ebda21e55d68d3c7eb7a2b8eb7");

        // encrypt must reproduce the exact wire bytes
        ChaCha20Poly1305 encrypt = new ChaCha20Poly1305();
        encrypt.init(key, null, true);
        encrypt.setSequenceNumber(7);
        assertThat(encrypt.encryptPayload(plaintext)).isEqualTo(expectedFrame);

        // stateless header recovery: the encrypted length field decrypts to the body length
        assertThat(encrypt.decryptHeaderLength(Arrays.copyOf(expectedFrame, 4), 7)).isEqualTo(130);

        // decrypt returns the exact plaintext
        ChaCha20Poly1305 decrypt = new ChaCha20Poly1305();
        decrypt.init(key, null, false);
        decrypt.setSequenceNumber(7);
        assertThat(decrypt.decryptPayload(expectedFrame)).isEqualTo(plaintext);
    }

    /**
     * seqnr = 0xFFFFFFFF (maximum 32-bit SSH sequence number): pins the seqnr word at the u32 boundary in state[15].
     */
    @Test
    void testGoldenVectorMaxSequenceNumber() {
        byte[] key = hexDecode(
        "dd6c168ef7770c6c4ef505e74d2f22c8ea5d93fc032a0d19db9023e359748d1d" +
        "81a034f049f6ef98c3aaadf05b7eddb2c85a82461a117d67155947308ff0b363");
        byte[] plaintext = hexDecode(
        "2c2cf2a97838ac9e117087df80fe4ea0e13d056b169402d5854cac8e12c5d552" +
        "917888c4f3de9aadcc6ccd2a7d90f65abd5ddaa06ef7f408c1fbe4f35df6f3a9" +
        "1d");
        byte[] expectedFrame = hexDecode(
        "08e29cd55e2aecbc66f3bda7b60063cf913e472b84392e3cd93f6290bf8dbb29" +
        "43be93201b0a9510c207c36e46c15f652f4187a1f14d4a17ea6c6b56d4a41d59" +
        "61e156bc67c72bd495227305be435f7e0ca1f05cc6");

        // encrypt must reproduce the exact wire bytes
        ChaCha20Poly1305 encrypt = new ChaCha20Poly1305();
        encrypt.init(key, null, true);
        encrypt.setSequenceNumber(0xFFFFFFFFL);
        assertThat(encrypt.encryptPayload(plaintext)).isEqualTo(expectedFrame);

        // stateless header recovery: the encrypted length field decrypts to the body length
        assertThat(encrypt.decryptHeaderLength(Arrays.copyOf(expectedFrame, 4), 0xFFFFFFFFL)).isEqualTo(65);

        // decrypt returns the exact plaintext
        ChaCha20Poly1305 decrypt = new ChaCha20Poly1305();
        decrypt.init(key, null, false);
        decrypt.setSequenceNumber(0xFFFFFFFFL);
        assertThat(decrypt.decryptPayload(expectedFrame)).isEqualTo(plaintext);
    }

    private static byte[] hexDecode(String hex) {
        byte[] bytes = new byte[hex.length() / 2];
        for (int i = 0; i < hex.length(); i += 2) {
            bytes[i / 2] = (byte) Integer.parseInt(hex.substring(i, i + 2), 16);
        }
        return bytes;
    }
}
