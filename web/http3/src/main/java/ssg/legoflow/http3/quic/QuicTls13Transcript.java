package ssg.legoflow.http3.quic;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * The running TLS 1.3 handshake transcript of RFC 8446 §4.4.1:
 *
 * <pre>
 *   Transcript-Hash(M1, M2, ... Mn) = Hash(M1 || M2 || ... || Mn)
 * </pre>
 *
 * <p>One hash over the concatenation of the handshake messages (each
 * with its type and length fields, no record-layer headers) — <em>not</em>
 * the iterated {@code h(n) = H(h(n-1) ‖ msg(n))} of TLS 1.2. The
 * implementation is a running {@link MessageDigest}: each message is
 * fed in with {@code update()} and never digested, so {@link #hash()}
 * at any point is exactly the Hash of the messages fed so far. With no
 * messages fed it yields {@code Hash(EMPTY)} — the zero-message
 * context of the "derived" / "master" schedule steps.</p>
 *
 * <p>Alerts and any non-handshake record content are not part of the
 * transcript, so in the QUIC profile the only content that ever enters
 * this hash are the CRYPTO-stream handshake messages. The values feed
 * the key schedule (the "Transcript-Hash(Messages)" context of every
 * Derive-Secret call, RFC 8446 §7.1), the CertificateVerify signature
 * (§4.4.3), and the Finished verify_data (§4.4.4).</p>
 *
 * <p>Pinned by RFC 8448 Section 3: folding the trace's ClientHello and
 * ServerHello must reproduce the printed transcript hash
 * 860c06ed... used by the c/s hs traffic derivations.</p>
 *
 * @since 0.1.0
 */
public final class QuicTls13Transcript {

    private final MessageDigest digest;

    private QuicTls13Transcript(String hashAlgorithm) {
        try {
            this.digest = MessageDigest.getInstance(hashAlgorithm);
        } catch (NoSuchAlgorithmException e) {
            throw new QuicTlsException("Missing hash algorithm: " + hashAlgorithm, e);
        }
    }

    /**
     * Creates a fresh transcript over zero messages (its hash is
     * {@code Hash(EMPTY)} until messages are fed).
     *
     * @param hashAlgorithm the cipher suite hash (e.g. {@code SHA-256})
     * @return a fresh transcript
     */
    public static QuicTls13Transcript fresh(String hashAlgorithm) {
        return new QuicTls13Transcript(hashAlgorithm);
    }

    /**
     * Feeds one full handshake message into the running hash: the
     * 1-byte message type, the 3-byte length, and the body, in wire
     * order.
     *
     * @param messageType the handshake message type (e.g. 1 for ClientHello)
     * @param body        the message body (after type and length)
     */
    public void updateMessage(int messageType, byte[] body) {
        int n = body.length;
        digest.update((byte) messageType);
        digest.update((byte) (n >> 16));
        digest.update((byte) (n >> 8));
        digest.update((byte) n);
        digest.update(body);
    }

    /**
     * Feeds an arbitrary pre-serialized handshake message (type +
     * length + body, wire form) into the running hash.
     *
     * @param wireMessage the complete handshake message as transmitted
     */
    public void updateMessage(byte[] wireMessage) {
        digest.update(wireMessage);
    }

    /**
     * Returns the current transcript hash: the Hash of all messages
     * fed so far (a copy — the running state is not disturbed).
     *
     * @return a copy of the current hash
     */
    public byte[] hash() {
        try {
            // digest() on this object would reset the running state; clone it instead.
            return ((MessageDigest) digest.clone()).digest();
        } catch (CloneNotSupportedException e) {
            throw new QuicTlsException("MessageDigest clone failed", e);
        }
    }
}
