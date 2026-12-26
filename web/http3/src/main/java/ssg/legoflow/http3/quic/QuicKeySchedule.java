package ssg.legoflow.http3.quic;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * The QUIC key schedule of RFC 9001: HKDF (RFC 5869) over
 * HkdfLabel, the initial-secret derivation (§5.2), the per-key-phase
 * key/iv/hp expansions (§5.1/§5.3/§5.4), the "quic ku" key-update
 * derivation, and the Retry integrity constants (§5.8).
 *
 * <p>The HkdfLabel {@code info} layout follows the byte strings printed
 * in RFC 9001 Appendix A.1 —
 * {@code uint16(Length) ‖ uint8(label-len) ‖ "tls13 "++label ‖
 * uint8(context-len)} — which is verified by the A.1 golden values:
 * expanding {@code "client in"} from the derived initial secret must
 * reproduce the printed client_initial_secret byte-for-byte. (Protocol
 * Fix Discipline: the KDF byte layout is pinned by the golden vectors,
 * not by the prose.)
 *
 * <p>Pinned by every derived value of RFC 9001 Appendix A.1 (initial
 * secret, client/server initial secrets, and both roles' key/iv/hp),
 * the A.5 key/iv/hp/ku derivation, and the §5.2 initial salt plus §5.8
 * retry key/nonce constants.
 */
public final class QuicKeySchedule {

    /**
     * The RFC 9001 §5.2 initial salt for the QUIC v1
     * AES_128_GCM_SHA256 cipher suite.
     */
    public static final byte[] INITIAL_SALT = fromHex(
            "38762cf7f55934b34d179ae6a4c80cadccbb7f0a");

    /**
     * The RFC 9001 §5.8 fixed retry secret for the QUIC v1
     * AES_128_GCM_SHA256 cipher suite; the retry key/nonce below are
     * derived from it.
     */
    public static final byte[] RETRY_SECRET = fromHex(
            "d9c9943e6101fd200021506bcc02814c73030f25c79d71ce876eca876e6fca8e");

    /** The HkdfLabel prefix that marks the TLS 1.3 label domain. */
    private static final String LABEL_PREFIX = "tls13 ";

    /**
     * The derived per-connection keys for one key phase.
     *
     * @param key      AEAD encryption key (16 bytes for AES-128-GCM, 32 for ChaCha20-Poly1305)
     * @param iv       12-byte initial value; the packet nonce is iv XOR the packet number
     * @param hp       header-protection key (16 bytes for AES-128, 32 for ChaCha20)
     */
    public record QuicTlsKeys(byte[] key, byte[] iv, byte[] hp) {
    }

    private QuicKeySchedule() {
    }

    /**
     * HKDF-Extract (RFC 5869 §2.2): {@code HMAC-Hash(salt, IKM)}.
     */
    public static byte[] hkdfExtract(byte[] salt, byte[] ikm) {
        return hmacSha256(salt, ikm);
    }

    /**
     * HKDF-Expand (RFC 5869 §2.3).
     */
    public static byte[] hkdfExpand(byte[] prk, byte[] info, int len) {
        byte[] okm = new byte[len];
        int off = 0;
        byte[] t = new byte[0];
        int i = 1;
        while (off < len) {
            byte[] in = new byte[t.length + info.length + 1];
            System.arraycopy(t, 0, in, 0, t.length);
            System.arraycopy(info, 0, in, t.length, info.length);
            in[in.length - 1] = (byte) i;
            t = hmacSha256(prk, in);
            int n = Math.min(32, len - off);
            System.arraycopy(t, 0, okm, off, n);
            off += n;
            i++;
        }
        return okm;
    }

    /**
     * HKDF-Expand-Label with the RFC 9001 A.1 {@code info} layout
     * ({@code uint16(Length) ‖ uint8(label-len) ‖ "tls13 "++label ‖
     * uint8(context-len)}; the context is empty).
     */
    public static byte[] hkdfExpandLabel(byte[] secret, String label, int len) {
        return hkdfExpand(secret, labelInfo(len, label), len);
    }

    /**
     * The HkdfLabel {@code info} byte string in the A.1 printed form:
     * {@code uint16(Length) ‖ uint8(label-len) ‖ "tls13 "++label ‖
     * uint8(context-len)} with an empty context.
     */
    public static byte[] labelInfo(int len, String label) {
        byte[] lb = (LABEL_PREFIX + label).getBytes(StandardCharsets.US_ASCII);
        byte[] out = new byte[2 + 1 + lb.length + 1];
        out[0] = (byte) (len >>> 8);
        out[1] = (byte) len;
        out[2] = (byte) lb.length;
        System.arraycopy(lb, 0, out, 3, lb.length);
        // out[out.length - 1] = 0 — the empty context length
        return out;
    }

    /**
     * The initial secret (RFC 9001 §5.2):
     * {@code HKDF-Extract(initial_salt, DCID)} with the client's
     * original DCID.
     */
    public static byte[] initialSecret(byte[] dcid) {
        return hkdfExtract(INITIAL_SALT, dcid);
    }

    /**
     * The client or server initial secret:
     * {@code HKDF-Expand-Label(initial_secret, "client in"|"server in", 32)}.
     */
    public static byte[] initialSecret(byte[] initialSecret, boolean client) {
        return hkdfExpandLabel(initialSecret, client ? "client in" : "server in", 32);
    }

    /**
     * The full client/server initial key triple (key/iv/hp) from the
     * connection's original DCID (RFC 9001 §5.2).
     */
    public static QuicTlsKeys initialKeys(byte[] originalDcid, boolean client) {
        byte[] prk = initialSecret(originalDcid);
        return deriveAeadKeys(initialSecret(prk, client), 16);
    }

    /**
     * Derives the key/iv/hp triple from a TLS secret (RFC 9001 §5.1):
     * {@code "quic key"} → key (keyLen bytes), {@code "quic iv"} → 12-byte
     * iv, {@code "quic hp"} → hp (keyLen bytes).
     */
    public static QuicTlsKeys deriveAeadKeys(byte[] secret, int keyLen) {
        return new QuicTlsKeys(
                hkdfExpandLabel(secret, "quic key", keyLen),
                hkdfExpandLabel(secret, "quic iv", 12),
                hkdfExpandLabel(secret, "quic hp", keyLen));
    }

    /**
     * The key-update key (RFC 9001, "quic ku" label): a 32-byte
     * HKDF-Expand-Label over the updated key-update secret.
     */
    public static byte[] keyUpdate(byte[] secret) {
        return hkdfExpandLabel(secret, "quic ku", 32);
    }

    /**
     * The Retry integrity key (RFC 9001 §5.8): "quic key" (16 bytes)
     * over the fixed {@link #RETRY_SECRET} — the printed spec constant
     * be0c690b..., pinned by the golden vector.
     */
    public static byte[] retryIntegrityKey() {
        return hkdfExpandLabel(RETRY_SECRET, "quic key", 16);
    }

    /**
     * The Retry integrity nonce (RFC 9001 §5.8): "quic iv" (12 bytes)
     * over the fixed {@link #RETRY_SECRET} — the printed spec constant
     * 461599d3..., pinned by the golden vector.
     */
    public static byte[] retryIntegrityNonce() {
        return hkdfExpandLabel(RETRY_SECRET, "quic iv", 12);
    }

    private static byte[] hmacSha256(byte[] key, byte[] msg) {
        try {
            Mac m = Mac.getInstance("HmacSHA256");
            m.init(new SecretKeySpec(key, "HmacSHA256"));
            return m.doFinal(msg);
        } catch (GeneralSecurityException e) {
            throw new QuicTlsException("HMAC-SHA256 failed", e);
        }
    }

    static byte[] fromHex(String hex) {
        int n = hex.length() / 2;
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) {
            b[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
        }
        return b;
    }
}
