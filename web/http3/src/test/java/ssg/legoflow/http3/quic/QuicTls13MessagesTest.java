package ssg.legoflow.http3.quic;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static ssg.legoflow.http3.quic.QuicTls13Golden.CERTIFICATE_VERIFY_WIRE;
import static ssg.legoflow.http3.quic.QuicTls13Golden.CERTIFICATE_WIRE;
import static ssg.legoflow.http3.quic.QuicTls13Golden.CLIENT_FINISHED_VERIFY;
import static ssg.legoflow.http3.quic.QuicTls13Golden.CLIENT_FINISHED_WIRE;
import static ssg.legoflow.http3.quic.QuicTls13Golden.CLIENT_HELLO_WIRE;
import static ssg.legoflow.http3.quic.QuicTls13Golden.ENCRYPTED_EXTENSIONS_WIRE;
import static ssg.legoflow.http3.quic.QuicTls13Golden.SERVER_FINISHED_VERIFY;
import static ssg.legoflow.http3.quic.QuicTls13Golden.SERVER_FINISHED_WIRE;
import static ssg.legoflow.http3.quic.QuicTls13Golden.SERVER_HELLO_WIRE;
import static ssg.legoflow.http3.quic.QuicTls13Golden.X25519_CLIENT_PUBLIC;
import static ssg.legoflow.http3.quic.QuicTls13Golden.X25519_SERVER_PUBLIC;

/**
 * Wire-format pins for the TLS 1.3 handshake messages: the RFC 8448
 * Section 3 messages parsed field-by-field (the spec's own bytes —
 * round-trips cannot prove the layout), plus serializer round-trips
 * for the messages our endpoints build.
 */
class QuicTls13MessagesTest {

    @Test
    void clientHelloParsesThePublishedTraceMessage() {
        QuicTls13Messages.ClientHello ch = QuicTls13Messages.parseClientHello(CLIENT_HELLO_WIRE);
        assertThat(ch.random()).hasSize(32);
        assertThat(ch.random()[0]).isEqualTo((byte) 0xCB); // cb 34 ec b1... per the spec
        assertThat(ch.sessionId()).isEmpty();
        assertThat(ch.cipherSuites()).containsExactly(0x1301, 0x1303, 0x1302);
        assertThat(ch.serverName()).isEqualTo("server");
        assertThat(ch.supportedVersions()).containsExactly(0x0304);
        assertThat(ch.keyShares())
                .containsEntry(QuicTls13Messages.GROUP_X25519, X25519_CLIENT_PUBLIC);
        assertThat(ch.signatureSchemes())
                .contains(QuicTls13Messages.SCHEME_ECDSA_SECP256R1_SHA256,
                        QuicTls13Messages.SCHEME_ECDSA_SECP384R1_SHA384,
                        QuicTls13Messages.SCHEME_RSA_PSS_RSAE_SHA256);
    }

    @Test
    void clientHelloRoundTrips() {
        byte[] wire = QuicTls13Messages.clientHello(
                new byte[32],
                new int[]{QuicTls13Cipher.AES_128_GCM_SHA256.id},
                "example.com", List.of("h3"),
                Map.of(QuicTls13Messages.GROUP_X25519, new byte[32]),
                new int[]{QuicTls13Messages.SCHEME_RSA_PSS_RSAE_SHA256},
                new byte[]{1, 2, 3});
        QuicTls13Messages.ClientHello ch = QuicTls13Messages.parseClientHello(wire);
        assertThat(ch.serverName()).isEqualTo("example.com");
        assertThat(ch.alpnProtocols()).containsExactly("h3");
        assertThat(ch.cipherSuites()).containsExactly(QuicTls13Cipher.AES_128_GCM_SHA256.id);
        assertThat(ch.transportParameters()).containsExactly(1, 2, 3);
        assertThat(ch.keyShares().get(QuicTls13Messages.GROUP_X25519)).hasSize(32);
    }

    @Test
    void serverHelloParsesThePublishedTraceMessage() {
        QuicTls13Messages.ServerHello sh = QuicTls13Messages.parseServerHello(SERVER_HELLO_WIRE);
        assertThat(sh.random()).hasSize(32);
        assertThat(sh.random()[0]).isEqualTo((byte) 0xA6); // a6 af 06 a4... per the spec
        assertThat(sh.sessionIdEcho()).isEmpty();
        assertThat(sh.cipherSuite()).isEqualTo(QuicTls13Cipher.AES_128_GCM_SHA256.id);
        QuicTls13Messages.KeyShareEntry ks = sh.keyShare();
        assertThat(ks.group()).isEqualTo(QuicTls13Messages.GROUP_X25519);
        assertThat(ks.key()).isEqualTo(X25519_SERVER_PUBLIC);
        // the trace ServerHello carries no ALPN or transport parameters
        assertThat(sh.alpnProtocol()).isNull();
        assertThat(sh.transportParameters()).isNull();
    }

    @Test
    void serverHelloRoundTrips() {
        byte[] wire = QuicTls13Messages.serverHello(
                new byte[32], new byte[0], QuicTls13Cipher.AES_128_GCM_SHA256.id,
                new QuicTls13Messages.KeyShareEntry(QuicTls13Messages.GROUP_X25519, new byte[32]));
        QuicTls13Messages.ServerHello sh = QuicTls13Messages.parseServerHello(wire);
        assertThat(sh.cipherSuite()).isEqualTo(QuicTls13Cipher.AES_128_GCM_SHA256.id);
        // ALPN must NOT appear in the ServerHello — the RFC 8446 constraint
        // table allows it in ClientHello and EncryptedExtensions only, and a
        // strict client rejects a ServerHello that carries it (C6b).
        assertThat(sh.alpnProtocol()).isNull();
        assertThat(sh.keyShare().key()).hasSize(32);
    }

    @Test
    void encryptedExtensionsParsesThePublishedTraceMessage() {
        Map<Integer, byte[]> exts = QuicTls13Messages.parseEncryptedExtensions(ENCRYPTED_EXTENSIONS_WIRE);
        // the trace EE: supported_groups (0x0a), a reserved extension
        // 0x1c preserved verbatim, and an empty SNI (0x00)
        assertThat(exts).containsKeys(
                QuicTls13Messages.EXT_SUPPORTED_GROUPS, 0x001C, QuicTls13Messages.EXT_SERVER_NAME);
        assertThat(exts.get(0x001C)).containsExactly(0x40, 0x01);
        assertThat(exts.get(QuicTls13Messages.EXT_SERVER_NAME)).isEmpty();
    }

    @Test
    void encryptedExtensionsRoundTrips() {
        byte[] wire = QuicTls13Messages.encryptedExtensions("h3", new byte[]{9, 8, 7});
        Map<Integer, byte[]> exts = QuicTls13Messages.parseEncryptedExtensions(wire);
        assertThat(exts).containsKeys(
                QuicTls13Messages.EXT_ALPN, QuicTls13Messages.EXT_QUIC_TRANSPORT_PARAMETERS);
        assertThat(exts.get(QuicTls13Messages.EXT_QUIC_TRANSPORT_PARAMETERS)).containsExactly(9, 8, 7);
    }

    @Test
    void certificateParsesThePublishedTraceMessage() {
        byte[][] der = QuicTls13Messages.parseCertificate(CERTIFICATE_WIRE);
        assertThat(der.length).isEqualTo(1);
        // the trace carries exactly one 432-byte RSA certificate
        assertThat(der[0]).hasSize(0x1B0);
        assertThat(der[0][0]).isEqualTo((byte) 0x30);
        assertThat(der[0][1]).isEqualTo((byte) 0x82);
    }

    @Test
    void certificateRoundTrips() {
        byte[] wire = QuicTls13Messages.certificate(new byte[][]{{1, 2}, {3, 4, 5}});
        byte[][] der = QuicTls13Messages.parseCertificate(wire);
        assertThat(der[0]).containsExactly(1, 2);
        assertThat(der[1]).containsExactly(3, 4, 5);
    }

    @Test
    void certificateVerifyParsesThePublishedTraceMessage() {
        QuicTls13Messages.CertificateVerify cv = QuicTls13Messages.parseCertificateVerify(CERTIFICATE_VERIFY_WIRE);
        // the trace signs with RSA-PSS SHA-256 (0x0804) and a 128-byte signature
        assertThat(cv.scheme()).isEqualTo(QuicTls13Messages.SCHEME_RSA_PSS_RSAE_SHA256);
        assertThat(cv.signature()).hasSize(128);
    }

    @Test
    void certificateVerifyRoundTrips() {
        byte[] signature = new byte[64];
        byte[] wire = QuicTls13Messages.certificateVerify(
                QuicTls13Messages.SCHEME_ECDSA_SECP256R1_SHA256, signature);
        QuicTls13Messages.CertificateVerify cv = QuicTls13Messages.parseCertificateVerify(wire);
        assertThat(cv.scheme()).isEqualTo(QuicTls13Messages.SCHEME_ECDSA_SECP256R1_SHA256);
        assertThat(cv.signature()).isEqualTo(signature);
    }

    @Test
    void finishedParsesThePublishedTraceMessages() {
        assertThat(QuicTls13Messages.parseFinished(SERVER_FINISHED_WIRE)).isEqualTo(SERVER_FINISHED_VERIFY);
        assertThat(QuicTls13Messages.parseFinished(CLIENT_FINISHED_WIRE)).isEqualTo(CLIENT_FINISHED_VERIFY);
    }

    @Test
    void finishedRoundTrips() {
        byte[] verifyData = new byte[32];
        verifyData[31] = 0x7E;
        assertThat(QuicTls13Messages.parseFinished(QuicTls13Messages.finished(verifyData)))
                .isEqualTo(verifyData);
    }

    @Test
    void newSessionTicketRoundTripsWithExtensions() {
        byte[] wire = QuicTls13Messages.newSessionTicket(
                7200, 0x1234, new byte[0], new byte[]{5, 6},
                Map.of(QuicTls13Messages.EXT_QUIC_TRANSPORT_PARAMETERS, new byte[]{1}));
        QuicTls13Messages.NewSessionTicket t = QuicTls13Messages.parseNewSessionTicket(wire);
        assertThat(t.lifetime()).isEqualTo(7200);
        assertThat(t.ageAdd()).isEqualTo(0x1234);
        assertThat(t.ticket()).containsExactly(5, 6);
        assertThat(t.extensions().get(QuicTls13Messages.EXT_QUIC_TRANSPORT_PARAMETERS))
                .containsExactly(1);
    }
}
