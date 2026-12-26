package ssg.legoflow.http3.quic;

import org.junit.jupiter.api.Test;

import java.security.KeyPair;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static ssg.legoflow.http3.quic.QuicTls13Golden.DHE_SHARED;
import static ssg.legoflow.http3.quic.QuicTls13Golden.X25519_CLIENT_PRIVATE;
import static ssg.legoflow.http3.quic.QuicTls13Golden.X25519_CLIENT_PUBLIC;
import static ssg.legoflow.http3.quic.QuicTls13Golden.X25519_SERVER_PRIVATE;
import static ssg.legoflow.http3.quic.QuicTls13Golden.X25519_SERVER_PUBLIC;

/**
 * The x25519 key exchange pinned by the RFC 8448 Section 3 key pair:
 * both published private keys must derive the published public keys,
 * and the key agreement of either side with the other's public key
 * must reproduce the trace's 32-byte (EC)DHE value that feeds the
 * handshake-secret derivation.
 */
class QuicTls13EcdheTest {

    @Test
    void publishedPrivateKeysDeriveThePublishedPublicKeys() {
        assertThat(QuicTls13Ecdhe.publicKey(QuicTls13Ecdhe.fromPrivate(X25519_CLIENT_PRIVATE)))
                .isEqualTo(X25519_CLIENT_PUBLIC);
        assertThat(QuicTls13Ecdhe.publicKey(QuicTls13Ecdhe.fromPrivate(X25519_SERVER_PRIVATE)))
                .isEqualTo(X25519_SERVER_PUBLIC);
    }

    @Test
    void keyAgreementReproducesTheTraceSharedSecretBothWays() {
        KeyPair client = QuicTls13Ecdhe.fromPrivate(X25519_CLIENT_PRIVATE);
        KeyPair server = QuicTls13Ecdhe.fromPrivate(X25519_SERVER_PRIVATE);
        assertThat(QuicTls13Ecdhe.sharedSecret(client, X25519_SERVER_PUBLIC)).isEqualTo(DHE_SHARED);
        assertThat(QuicTls13Ecdhe.sharedSecret(server, X25519_CLIENT_PUBLIC)).isEqualTo(DHE_SHARED);
    }

    @Test
    void malformedPeerKeyIsAlert46() {
        byte[] truncated = new byte[31];
        assertThatThrownBy(() -> QuicTls13Ecdhe.peerKey(truncated))
                .isInstanceOf(QuicTlsException.class)
                .satisfies(e -> assertThat(((QuicTlsException) e).alert()).isEqualTo(46));
    }

    @Test
    void generatedPairAgreesBothWays() {
        KeyPair a = QuicTls13Ecdhe.generateKeyPair();
        KeyPair b = QuicTls13Ecdhe.generateKeyPair();
        byte[] ab = QuicTls13Ecdhe.sharedSecret(a, QuicTls13Ecdhe.publicKey(b));
        byte[] ba = QuicTls13Ecdhe.sharedSecret(b, QuicTls13Ecdhe.publicKey(a));
        assertThat(ab).isEqualTo(ba).hasSize(QuicTls13Ecdhe.PUBLIC_KEY_LENGTH);
    }
}
