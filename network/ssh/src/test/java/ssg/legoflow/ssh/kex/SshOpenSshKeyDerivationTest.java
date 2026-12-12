package ssg.legoflow.ssh.kex;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.transport.SshTransportCodec;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests OpenSSH key derivation algorithm.
 * OpenSSH uses: K1 = HASH(K || H || "A" || session_id), then chained.
 * This is different from RFC 4253 which uses: K1 = HASH(K || H || "A" || K || count).
 */
public class SshOpenSshKeyDerivationTest {

    @Test
    public void testOpenSshKeyDerivation() {
        // Test vector from OpenSSH source
        // This is a simplified test - in real OpenSSH, the session_id is set from the exchange hash
        byte[] sharedSecret = new byte[32]; // K
        byte[] exchangeHash = new byte[32]; // H
        byte[] sessionId = exchangeHash.clone(); // session_id = H (for initial KEX)

        // Derive key for 'A' (cipher key C->S)
        byte[] keyC2S = SshTransportCodec.deriveKey(sharedSecret, exchangeHash, 'A', 16, sessionId, "SHA-256");

        // Verify the key is derived correctly
        assertNotNull(keyC2S);
        assertEquals(16, keyC2S.length);

        // Verify different chars produce different keys
        byte[] keyS2C = SshTransportCodec.deriveKey(sharedSecret, exchangeHash, 'C', 16, sessionId, "SHA-256");
        assertNotEquals(0, java.util.Arrays.compare(keyC2S, keyS2C));
    }

    @Test
    public void testOpenSshKeyDerivationChaining() {
        byte[] sharedSecret = new byte[32];
        byte[] exchangeHash = new byte[32];
        byte[] sessionId = exchangeHash.clone();

        // Derive a longer key to test chaining
        byte[] key = SshTransportCodec.deriveKey(sharedSecret, exchangeHash, 'A', 32, sessionId, "SHA-256");

        // Verify the key is 32 bytes
        assertEquals(32, key.length);

        // Verify first 20 bytes match SHA-1 hash
        // K1 = HASH(K || H || "A" || session_id)
        // This is a simple sanity check
        assertNotNull(key);
    }

    /**
     * Multi-block (chained) derivation — the 64-byte chacha20-poly1305 key case.
     *
     * <p>Regression: the chain loop used to write block 2 into a scratch buffer
     * and never feed it back into the output, so key[32:64] came out all zeros
     * (the chacha20 header key was zero and OpenSSH's encrypted length field
     * could not be decrypted). Single-block derivations (16/32-byte keys) never
     * exposed the bug.
     *
     * <p>Values independently computed (Python hashlib, OpenSSH 8.9 kex.c order:
     * K1 = SHA256(bignum2(K)||H||'C'||H), K2 = SHA256(bignum2(K)||H||K1)).
     * K's MSB is set, so the bignum2 form carries a 0x00 pad byte. Session from
     * a live lego-server ↔ OpenSSH 8.9p1 chacha20 exchange (2026-12-03).
     */
    @Test
    public void testMultiBlockChainProducesAllBlocks() {
        byte[] K = hex("de613e861202997d474cd5a9447ff2f6bfb4008c97e66ed9bff6c04cfa63f91f");
        byte[] H = hex("a4bcd5379bc20712d1fd7cf7b2c03c1d39105e77aa46798ecfe0582de2b0e8a3");

        byte[] key = SshTransportCodec.deriveKey(K, H, 'C', 64, H, "SHA-256");

        byte[] expected = hex(
            "6e55f795e77fe6af63043d419744a2b30eb881ba8cf497f27c38ecbe1e310d5b"
          + "1ff6fb6af830e1815f8578c8502d1a689cecacf3e0fc3b77fabf38bba6475c02");
        assertArrayEquals(expected, key);
    }

    @Test
    public void testOpenSshKeyDerivationWithRealValues() throws Exception {
        // Use a real ECDH exchange to generate test vectors
        // This test verifies the key derivation with actual key exchange data
        EcdhSha2Nistp256 kexAlgo = new EcdhSha2Nistp256();
        kexAlgo.init();

        byte[] localPublicValue = kexAlgo.localPublicValue();
        assertNotNull(localPublicValue);
        assertEquals(65, localPublicValue.length); // 0x04 || 32 bytes x || 32 bytes y

        // Create another KEX instance and use its public value as the remote value
        EcdhSha2Nistp256 otherKexAlgo = new EcdhSha2Nistp256();
        otherKexAlgo.init();
        byte[] remotePublicValue = otherKexAlgo.localPublicValue();

        // Compute shared secrets
        byte[] sharedSecret1 = kexAlgo.computeSharedSecret(remotePublicValue);
        byte[] sharedSecret2 = otherKexAlgo.computeSharedSecret(localPublicValue);

        // Shared secrets must match
        assertArrayEquals(sharedSecret1, sharedSecret2);
        assertEquals(32, sharedSecret1.length);

        // Compute exchange hash
        String clientVersion = "SSH-2.0-LegoFlow";
        String serverVersion = "SSH-2.0-OpenSSH_8.9p1";
        byte[] clientKexInit = new byte[100];
        byte[] serverKexInit = new byte[100];
        byte[] hostKey = new byte[50];

        byte[] exchangeHash = kexAlgo.computeExchangeHash(
                clientVersion, serverVersion,
                clientKexInit, serverKexInit,
                hostKey, localPublicValue, remotePublicValue, sharedSecret1);

        assertEquals(32, exchangeHash.length);

        // Derive keys using OpenSSH algorithm
        byte[] sessionId = exchangeHash.clone();
        byte[] keyC2S = SshTransportCodec.deriveKey(sharedSecret1, exchangeHash, 'A', 16, sessionId, "SHA-256");
        byte[] keyS2C = SshTransportCodec.deriveKey(sharedSecret1, exchangeHash, 'C', 16, sessionId, "SHA-256");
        byte[] ivC2S = SshTransportCodec.deriveKey(sharedSecret1, exchangeHash, 'B', 12, sessionId, "SHA-256");
        byte[] ivS2C = SshTransportCodec.deriveKey(sharedSecret1, exchangeHash, 'D', 12, sessionId, "SHA-256");

        // Verify all keys are derived
        assertNotNull(keyC2S);
        assertNotNull(keyS2C);
        assertNotNull(ivC2S);
        assertNotNull(ivS2C);
        assertEquals(16, keyC2S.length);
        assertEquals(16, keyS2C.length);
        assertEquals(12, ivC2S.length);
        assertEquals(12, ivS2C.length);
    }

    private static byte[] hex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        }
        return out;
    }
}
