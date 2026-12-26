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
        return hmac("SHA-256", salt, ikm);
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
            t = hmac("SHA-256", prk, in);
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

    // ------------------------------------------------------------------
    // TLS 1.3 key schedule (RFC 8446 §7.1)
    //
    // The cipher-suite-hash-parameterized HKDF below implements the
    // RFC 8446 §7.1 key schedule for the 1-RTT-only QUIC profile
    // (no PSK, RFC 9001 §8). The hash algorithm is the cipher suite
    // hash; the HkdfLabel context is the TRANSCRIPT HASH (the
    // "Transcript-Hash(Messages)" of every Derive-Secret call), i.e.
    // the iterated handshake-message hash of QuicTls13Transcript.
    // ------------------------------------------------------------------

    /**
     * HKDF-Extract with the cipher suite hash.
     */
    public static byte[] hkdfExtract(String hashAlgorithm, byte[] salt, byte[] ikm) {
        return hmac(hashAlgorithm, salt, ikm);
    }

    /**
     * HKDF-Expand with the cipher suite hash.
     */
    public static byte[] hkdfExpand(String hashAlgorithm, byte[] prk, byte[] info, int len) {
        byte[] okm = new byte[len];
        int off = 0;
        byte[] t = new byte[0];
        int i = 1;
        while (off < len) {
            byte[] in = new byte[t.length + info.length + 1];
            System.arraycopy(t, 0, in, 0, t.length);
            System.arraycopy(info, 0, in, t.length, info.length);
            in[in.length - 1] = (byte) i;
            t = hmac(hashAlgorithm, prk, in);
            int n = Math.min(t.length, len - off);
            System.arraycopy(t, 0, okm, off, n);
            off += n;
            i++;
        }
        return okm;
    }

    /**
     * HKDF-Expand-Label (RFC 8446 §7.1) with an explicit context:
     * {@code info = uint16(Length) ‖ uint8(label-len) ‖ "tls13 "++label
     * ‖ uint8(context-len) ‖ context}.
     */
    public static byte[] hkdfExpandLabel(byte[] secret, String label, byte[] context, int len, String hashAlgorithm) {
        return hkdfExpand(hashAlgorithm, secret, labelInfoWithContext(len, label, context), len);
    }

    /**
     * The HkdfLabel {@code info} byte string with context:
     * {@code uint16(Length) ‖ uint8(label-len) ‖ "tls13 "++label ‖
     * uint8(context-len) ‖ context}.
     */
    public static byte[] labelInfoWithContext(int len, String label, byte[] context) {
        byte[] lb = (LABEL_PREFIX + label).getBytes(StandardCharsets.US_ASCII);
        byte[] out = new byte[2 + 1 + lb.length + 1 + context.length];
        out[0] = (byte) (len >>> 8);
        out[1] = (byte) len;
        out[2] = (byte) lb.length;
        System.arraycopy(lb, 0, out, 3, lb.length);
        out[3 + lb.length] = (byte) context.length;
        System.arraycopy(context, 0, out, 4 + lb.length, context.length);
        return out;
    }

    /**
     * Derives the key/iv/hp triple from a TLS secret with the cipher
     * suite hash (RFC 9001 §5.1: "the HKDF-Expand-Label function ...
     * is used with the hash function from the negotiated cipher
     * suite"). The SHA-256 overload above delegates here.
     */
    public static QuicTlsKeys deriveAeadKeys(byte[] secret, int keyLen, String hashAlgorithm) {
        return new QuicTlsKeys(
                hkdfExpandLabel(secret, "quic key", new byte[0], keyLen, hashAlgorithm),
                hkdfExpandLabel(secret, "quic iv", new byte[0], 12, hashAlgorithm),
                hkdfExpandLabel(secret, "quic hp", new byte[0], keyLen, hashAlgorithm));
    }

    /**
     * {@code early_secret = HKDF-Extract(0, 0)} — the no-PSK input
     * (RFC 8446 §7.1: the 0-value is a string of Hash.length zero
     * bytes; the round is not skipped).
     */
    public static byte[] earlySecret(QuicTls13Cipher cipher) {
        return hkdfExtract(cipher.hashAlgorithm, zeros(cipher.hashLen), zeros(cipher.hashLen));
    }

    /**
     * {@code derived_secret = Derive-Secret(early_secret, "derived",
     * "")} — the context is the transcript hash of zero messages,
     * h(0) = H(EMPTY).
     */
    public static byte[] derivedSecret(byte[] earlySecret, byte[] transcriptHash0, QuicTls13Cipher cipher) {
        return hkdfExpandLabel(earlySecret, "derived", transcriptHash0, cipher.hashLen, cipher.hashAlgorithm);
    }

    /**
     * {@code handshake_secret = HKDF-Extract(derived_secret, (EC)DHE)}.
     */
    public static byte[] handshakeSecret(byte[] derivedSecret, byte[] ecdhe, QuicTls13Cipher cipher) {
        return hkdfExtract(cipher.hashAlgorithm, derivedSecret, ecdhe);
    }

    /**
     * {@code client_/server_handshake_traffic_secret =
     * Derive-Secret(handshake_secret, "c|s hs traffic",
     * ClientHello..ServerHello)} — the context is the transcript hash
     * after the ServerHello.
     */
    public static byte[] handshakeTrafficSecret(byte[] handshakeSecret, boolean client, byte[] transcriptHash, QuicTls13Cipher cipher) {
        return hkdfExpandLabel(handshakeSecret, client ? "c hs traffic" : "s hs traffic",
                transcriptHash, cipher.hashLen, cipher.hashAlgorithm);
    }

    /**
     * {@code master_secret = HKDF-Extract(Derive-Secret(handshake_secret,
     * "derived", ""), 0)} — the inner context is again h(0).
     */
    public static byte[] masterSecret(byte[] handshakeSecret, byte[] transcriptHash0, QuicTls13Cipher cipher) {
        byte[] masterDerived = hkdfExpandLabel(handshakeSecret, "derived", transcriptHash0, cipher.hashLen, cipher.hashAlgorithm);
        return hkdfExtract(cipher.hashAlgorithm, masterDerived, zeros(cipher.hashLen));
    }

    /**
     * {@code client_/server_application_traffic_secret_0 =
     * Derive-Secret(master_secret, "c|s ap traffic",
     * ClientHello..server Finished)} — the context is the transcript
     * hash after the server's Finished.
     */
    public static byte[] applicationTrafficSecret(byte[] masterSecret, boolean client, byte[] transcriptHash, QuicTls13Cipher cipher) {
        return hkdfExpandLabel(masterSecret, client ? "c ap traffic" : "s ap traffic",
                transcriptHash, cipher.hashLen, cipher.hashAlgorithm);
    }

    /**
     * {@code resumption_master_secret = Derive-Secret(master_secret,
     * "res master", ClientHello..client Finished)} — the context is
     * the transcript hash after the client's Finished.
     */
    public static byte[] resumptionMasterSecret(byte[] masterSecret, byte[] transcriptHash, QuicTls13Cipher cipher) {
        return hkdfExpandLabel(masterSecret, "res master", transcriptHash, cipher.hashLen, cipher.hashAlgorithm);
    }

    /**
     * {@code finished_key = HKDF-Expand-Label(BaseKey, "finished",
     * "", Hash.length)} (RFC 8446 §4.4.4). The BaseKey is the
     * <em>signer's</em> handshake <em>traffic</em> secret, per the
     * §4.4.2 table: server_handshake_traffic_secret for the server's
     * CertificateVerify/Finished, client_handshake_traffic_secret for
     * the client's — pinned by the RFC 8448 Section 3 trace, where the
     * printed finished-key PRK is the s hs traffic secret b67b7d69...
     */
    public static byte[] finishedKey(byte[] baseKey, QuicTls13Cipher cipher) {
        return hkdfExpandLabel(baseKey, "finished", new byte[0], cipher.hashLen, cipher.hashAlgorithm);
    }

    /**
     * {@code verify_data = HMAC(finished_key, Transcript-Hash(...))} —
     * the FULL HMAC output (32 bytes for SHA-256), not truncated
     * (RFC 8446 §4.4.4).
     */
    public static byte[] verifyData(byte[] finishedKey, byte[] transcriptHash, QuicTls13Cipher cipher) {
        return hmac(cipher.hashAlgorithm, finishedKey, transcriptHash);
    }

    private static byte[] hmac(String hashAlgorithm, byte[] key, byte[] msg) {
        // MessageDigest names carry a dash (SHA-256); the JCE Mac
        // registration does not (HmacSHA256) — normalize per call site.
        String macName = "Hmac" + hashAlgorithm.replace("-", "");
        try {
            Mac m = Mac.getInstance(macName);
            m.init(new SecretKeySpec(key, macName));
            return m.doFinal(msg);
        } catch (GeneralSecurityException e) {
            throw new QuicTlsException("HMAC-" + hashAlgorithm + " failed", e);
        }
    }

    private static byte[] zeros(int len) {
        return new byte[len];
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
