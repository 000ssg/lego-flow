package ssg.legoflow.http3.quic;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.ECKey;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.PSSParameterSpec;
import java.util.Arrays;

/**
 * CertificateVerify signing and verification (RFC 8446 §4.4.3, §4.4.2).
 *
 * <p>The signed data is the 64-byte signature context (0x20 repeated),
 * the fixed label ({@code "TLS 1.3, server CertificateVerify"} for the
 * server's message), a single 0 separator byte, and the running
 * transcript hash after the signed-for message. ECDSA schemes hash the
 * signed data with the scheme's hash before signing; RSA-PSS signs the
 * signed data directly with a salt length equal to the hash length.</p>
 *
 * <p>The schemes offered in the client's
 * {@code signature_algorithms} extension are checked against the
 * server's private key type: an EC key on P-256 signs with
 * ecdsa_secp256r1_sha256, on P-384 with ecdsa_secp384r1_sha384, and
 * an RSA key with rsa_pss_rsae_sha256 (RFC 8446 B.3.1.3).</p>
 *
 * @since 0.1.0
 */
public final class QuicTls13Signature {

    /** The 64-byte signature context (0x20 repeated, RFC 8446 §4.4.3). */
    private static final byte[] SIGNATURE_CONTEXT = new byte[64];

    /** The server CertificateVerify label (RFC 8446 §4.4.3). */
    static final byte[] SERVER_LABEL = "TLS 1.3, server CertificateVerify".getBytes(StandardCharsets.US_ASCII);

    /** The client CertificateVerify label (RFC 8446 §4.4.3). */
    static final byte[] CLIENT_LABEL = "TLS 1.3, client CertificateVerify".getBytes(StandardCharsets.US_ASCII);

    static {
        Arrays.fill(SIGNATURE_CONTEXT, (byte) 0x20);
    }

    private QuicTls13Signature() {
    }

    /**
     * Builds the signed data for one role (RFC 8446 §4.4.3):
     * {@code 0x20×64 ‖ label ‖ 0x00 ‖ transcriptHash} — the single 0
     * byte between the context string and the content is a
     * spec-mandated separator, not padding.
     *
     * @param client        true for the client's CertificateVerify
     * @param transcriptHash the running transcript hash after the signed-for message
     * @return the signed data
     */
    public static byte[] sigData(boolean client, byte[] transcriptHash) {
        byte[] label = client ? CLIENT_LABEL : SERVER_LABEL;
        byte[] out = new byte[64 + label.length + 1 + transcriptHash.length];
        System.arraycopy(SIGNATURE_CONTEXT, 0, out, 0, 64);
        System.arraycopy(label, 0, out, 64, label.length);
        out[64 + label.length] = 0; // separator byte
        System.arraycopy(transcriptHash, 0, out, 65 + label.length, transcriptHash.length);
        return out;
    }

    /**
     * The SignatureScheme of the server's key type (or 0 if the key
     * type is unsupported — EC P-256/P-384 and RSA only).
     *
     * @param key the private key
     * @return the scheme ID, or 0
     */
    public static int schemeForKey(PrivateKey key) {
        if (key instanceof ECKey ec) {
            // The field size discriminates the curves: 256 → P-256,
            // 384 → P-384 (any other curve is unsupported here).
            int fieldSize = ec.getParams().getCurve().getField().getFieldSize();
            if (fieldSize == 256) {
                return QuicTls13Messages.SCHEME_ECDSA_SECP256R1_SHA256;
            }
            if (fieldSize == 384) {
                return QuicTls13Messages.SCHEME_ECDSA_SECP384R1_SHA384;
            }
            return 0;
        }
        if ("RSA".equalsIgnoreCase(key.getAlgorithm())) {
            return QuicTls13Messages.SCHEME_RSA_PSS_RSAE_SHA256;
        }
        return 0;
    }

    /**
     * The first client-offered scheme the server's key can sign with,
     * or 0 if none is offered (the server then replies with an
     * {@code handshake_failure} alert, RFC 8446 §4.2).
     *
     * @param key     the server's private key
     * @param offered the client's signature_algorithms in preference order
     * @return the selected scheme ID, or 0
     */
    public static int selectScheme(PrivateKey key, int[] offered) {
        int mine = schemeForKey(key);
        if (mine == 0) {
            return 0;
        }
        for (int scheme : offered) {
            if (scheme == mine) {
                return scheme;
            }
        }
        return 0;
    }

    /**
     * Signs the CertificateVerify data (RFC 8446 §4.4.3).
     *
     * @param key            the signing private key
     * @param scheme         the selected SignatureScheme
     * @param client         true for the client's CertificateVerify
     * @param transcriptHash the running transcript hash after the signed-for message
     * @return the signature bytes (DER for ECDSA, PKCS#1 v2.2 for RSA-PSS)
     */
    public static byte[] sign(PrivateKey key, int scheme, boolean client, byte[] transcriptHash) {
        try {
            Signature sig = signatureFor(scheme);
            sig.initSign(key);
            sig.update(sigData(client, transcriptHash));
            return sig.sign();
        } catch (GeneralSecurityException e) {
            throw new QuicTlsException("CertificateVerify signing failed", e);
        }
    }

    /**
     * Verifies a CertificateVerify signature against the certificate's
     * public key.
     *
     * @param key            the public key from the end-entity certificate
     * @param scheme         the SignatureScheme from the message
     * @param client         true for the client's CertificateVerify
     * @param transcriptHash the running transcript hash after the signed-for message
     * @param signature      the signature bytes
     * @throws QuicTlsException (decrypt_error) if the signature does not verify
     */
    public static void verify(PublicKey key, int scheme, boolean client, byte[] transcriptHash, byte[] signature) {
        try {
            Signature sig = signatureFor(scheme);
            sig.initVerify(key);
            sig.update(sigData(client, transcriptHash));
            if (!sig.verify(signature)) {
                throw QuicTlsException.alert(51, "CertificateVerify signature does not verify");
            }
        } catch (QuicTlsException e) {
            throw e;
        } catch (GeneralSecurityException e) {
            throw QuicTlsException.alert(51, "CertificateVerify verification failed", e);
        }
    }

    /**
     * A fresh Signature instance for the scheme with the scheme's
     * hash/MGF parameters (RSA-PSS salt length = hash length).
     */
    private static Signature signatureFor(int scheme) throws GeneralSecurityException {
        return switch (scheme) {
            case QuicTls13Messages.SCHEME_ECDSA_SECP256R1_SHA256 -> Signature.getInstance("SHA256withECDSA");
            case QuicTls13Messages.SCHEME_ECDSA_SECP384R1_SHA384 -> Signature.getInstance("SHA384withECDSA");
            case QuicTls13Messages.SCHEME_RSA_PSS_RSAE_SHA256 -> {
                Signature sig = Signature.getInstance("RSASSA-PSS");
                sig.setParameter(new PSSParameterSpec(
                        "SHA-256", "MGF1", MGF1ParameterSpec.SHA256, 32, -1));
                yield sig;
            }
            default -> throw new QuicTlsException("Unsupported signature scheme: 0x" + Integer.toHexString(scheme));
        };
    }

}
