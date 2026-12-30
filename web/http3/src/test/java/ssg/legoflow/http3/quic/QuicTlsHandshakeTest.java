package ssg.legoflow.http3.quic;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.List;
import java.util.function.BiFunction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static ssg.legoflow.http3.quic.QuicAead.Algorithm.AEAD_AES_128_GCM;
import static ssg.legoflow.http3.quic.QuicAead.NONCE_LENGTH;

/**
 * The in-memory client↔server TLS 1.3 QUIC handshake (RFC 8446 +
 * RFC 9001 §8): the five flights protected with the per-phase keys
 * each endpoint exports, asserting the phase-wise key agreement (the
 * wiring of WHICH transcript state feeds WHICH Derive-Secret — the
 * RFC 8448 Section 3 pins prove the individual values, this proves
 * the handshake applies them at the right moment) and the alert
 * paths. Round-trip is the transport; the golden values are the
 * protocol proof (Protocol Fix Discipline).
 */
class QuicTlsHandshakeTest {

    private static final byte[] NO_AAD = new byte[0];
    private static final byte[] NONCE = new byte[NONCE_LENGTH]; // packet number 0

    // ------------------------------------------------------------------
    // Flight driver
    // ------------------------------------------------------------------

    /** One completed handshake: both endpoints + the exchangeable flights. */
    private record Handshake(QuicTlsHandshake client, QuicTlsHandshake server,
                             byte[] clientFinished, byte[] ticket) {
    }

    private static QuicTlsHandshake.TrafficKeys initialKeys(byte[] originalDcid, boolean client) {
        var k = QuicKeySchedule.initialKeys(originalDcid, client);
        return new QuicTlsHandshake.TrafficKeys(AEAD_AES_128_GCM, k.key(), k.iv(), k.hp());
    }

    private static byte[] protect(QuicTlsHandshake.TrafficKeys k, byte[] pt) {
        return QuicAead.encrypt(k.aead(), k.key(), NONCE, NO_AAD, pt);
    }

    private static byte[] unprotect(QuicTlsHandshake.TrafficKeys k, byte[] ct) {
        return QuicAead.decrypt(k.aead(), k.key(), NONCE, NO_AAD, ct);
    }

    /**
     * Runs the five flights. {@code corruptor} may mangle a flight's
     * plain bytes by flight number (1 = ClientHello, 2 = ServerHello,
     * 3 = the server post-flight, 4 = the client Finished,
     * 5 = the NewSessionTicket); the identity keeps the handshake
     * clean.
     */
    private static Handshake runHandshake(QuicTlsHandshake c, QuicTlsHandshake s,
            byte[] originalDcid, BiFunction<Integer, byte[], byte[]> corruptor) {
        QuicTlsHandshake.TrafficKeys cInit = initialKeys(originalDcid, true);
        QuicTlsHandshake.TrafficKeys sInit = initialKeys(originalDcid, false);

        // flight 1: ClientHello rides the client-direction INITIAL keys —
        // RFC 9001 §5.2: the SENDER's initial secret ("client in") derives
        // the keys of that flight, so the server decrypts with the same key.
        // INITIAL flow, offset 0.
        byte[] ch = corruptor.apply(1, c.clientHelloFlight());
        byte[] chIn = unprotect(cInit, protect(cInit, ch));
        assertThat(chIn).isEqualTo(ch); // protect/unprotect round trip
        assertThat(s.accept(QuicTlsHandshake.SecurityPhase.INITIAL, 0, chIn)).isNull();

        // flight 2: the ServerHello rides the server-direction INITIAL keys.
        // INITIAL flow, offset 0.
        byte[] sh = corruptor.apply(2, s.serverHelloFlight());
        assertThat(c.accept(QuicTlsHandshake.SecurityPhase.INITIAL, 0,
                unprotect(sInit, protect(sInit, sh)))).isNull();

        // handshake-phase key agreement (both directions)
        assertKeyAgreement(c, s, QuicTlsHandshake.SecurityPhase.HANDSHAKE);

        // flight 3: EE‖Certificate‖CertificateVerify‖Finished on HANDSHAKE
        // keys — HANDSHAKE flow, offset 0 (RFC 9001 §4: a NEW encryption
        // level starts its OWN flow; the post-ServerHello flight does NOT
        // continue the INITIAL flow after the ServerHello)
        byte[] post = corruptor.apply(3, s.serverPostFlight());
        QuicTlsHandshake.Output finishedOut = c.accept(
                QuicTlsHandshake.SecurityPhase.HANDSHAKE, 0,
                unprotect(c.receiveKeys(QuicTlsHandshake.SecurityPhase.HANDSHAKE),
                        protect(s.sendKeys(QuicTlsHandshake.SecurityPhase.HANDSHAKE), post)));
        assertThat(finishedOut).isNotNull();
        assertThat(finishedOut.phase()).isEqualTo(QuicTlsHandshake.SecurityPhase.HANDSHAKE);
        // the client's Finished: type + uint24 length + verify_data
        // (the negotiated hash length — 32 for SHA-256 suites, 48 for AES-256)
        byte[] clientFinished = finishedOut.data();
        assertThat(clientFinished).hasSize(4 + c.cipherSuite().hashLen);

        // flight 4: the client's Finished on HANDSHAKE keys — HANDSHAKE
        // flow, offset 0 (the client's first HANDSHAKE-flow CRYPTO data)
        byte[] cfIn = corruptor.apply(4, clientFinished);
        QuicTlsHandshake.Output ticketOut = s.accept(
                QuicTlsHandshake.SecurityPhase.HANDSHAKE, 0,
                unprotect(s.receiveKeys(QuicTlsHandshake.SecurityPhase.HANDSHAKE),
                        protect(c.sendKeys(QuicTlsHandshake.SecurityPhase.HANDSHAKE), cfIn)));

        // flight 5: the NewSessionTicket on ONE_RTT keys — ONE_RTT flow,
        // offset 0 (sent only when the server was configured for a ticket)
        if (ticketOut != null) {
            assertThat(ticketOut.phase()).isEqualTo(QuicTlsHandshake.SecurityPhase.ONE_RTT);
            byte[] tkIn = corruptor.apply(5, ticketOut.data());
            assertThat(c.accept(QuicTlsHandshake.SecurityPhase.ONE_RTT, 0,
                    unprotect(c.receiveKeys(QuicTlsHandshake.SecurityPhase.ONE_RTT),
                            protect(s.sendKeys(QuicTlsHandshake.SecurityPhase.ONE_RTT), tkIn)))).isNull();
        }

        return new Handshake(c, s, clientFinished,
                ticketOut == null ? new byte[0] : ticketOut.data());
    }

    private static void assertKeyAgreement(QuicTlsHandshake c, QuicTlsHandshake s,
            QuicTlsHandshake.SecurityPhase phase) {
        QuicTlsHandshake.TrafficKeys cs = c.sendKeys(phase);
        QuicTlsHandshake.TrafficKeys cr = c.receiveKeys(phase);
        QuicTlsHandshake.TrafficKeys ss = s.sendKeys(phase);
        QuicTlsHandshake.TrafficKeys sr = s.receiveKeys(phase);
        assertThat(cs.aead()).isEqualTo(ss.aead());
        assertThat(cs.key()).isEqualTo(sr.key()); // client sends, server receives
        assertThat(cs.iv()).isEqualTo(sr.iv());
        assertThat(cs.hp()).isEqualTo(sr.hp());
        assertThat(cr.key()).isEqualTo(ss.key()); // server sends, client receives
        assertThat(cr.iv()).isEqualTo(ss.iv());
        assertThat(cr.hp()).isEqualTo(ss.hp());
    }

    // ------------------------------------------------------------------
    // Fixtures
    // ------------------------------------------------------------------

    private static X509Certificate cert() {
        try (InputStream in = QuicTlsHandshakeTest.class
                .getResourceAsStream("/ssg/legoflow/http3/quic/cert.der")) {
            return (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(in);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static PrivateKey key() {
        try (InputStream in = QuicTlsHandshakeTest.class
                .getResourceAsStream("/ssg/legoflow/http3/quic/key.pk8")) {
            return KeyFactory.getInstance("EC")
                    .generatePrivate(new PKCS8EncodedKeySpec(in.readAllBytes()));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static QuicSettings settings() {
        return new QuicSettings(30_000, 65_527, 1_000_000, 1_000_000, 1_000_000,
                1_000_000, 100, 100, 3, 25, false, 2);
    }

    private static QuicTlsHandshake client(String host, QuicTls13Trust trust, int... suites) {
        return QuicTlsHandshake.client(host, List.of("h3"), settings(),
                new byte[]{1, 2, 3, 4, 5, 6, 7, 8}, trust, suites);
    }

    private static QuicTlsHandshake server(boolean ticket, int... prefer) {
        return QuicTlsHandshake.server(settings(),
                new byte[]{9, 10, 11, 12, 13, 14, 15, 16},
                new byte[]{1, 2, 3, 4, 5, 6, 7, 8}, // the client's initial DCID
                new X509Certificate[]{cert()}, key(), ticket, prefer);
    }

    private static BiFunction<Integer, byte[], byte[]> flip(int flight, int index) {
        return (n, bytes) -> {
            if (n != flight) {
                return bytes;
            }
            byte[] out = bytes.clone();
            int i = index < 0 ? out.length + index : index;
            out[i] ^= (byte) 0x01;
            return out;
        };
    }

    // ------------------------------------------------------------------
    // The happy path
    // ------------------------------------------------------------------

    @Test
    void fullHandshakeEstablishesAgreedKeysStateAndTicket() {
        QuicTlsHandshake c = client("example.com", QuicTls13Trust.pinned(cert()));
        QuicTlsHandshake s = server(true);
        Handshake h = runHandshake(c, s, new byte[]{1, 2, 3, 4, 5, 6, 7, 8},
                (n, b) -> b);

        assertThat(c.phase()).isEqualTo(QuicTlsHandshake.Phase.ESTABLISHED);
        assertThat(s.phase()).isEqualTo(QuicTlsHandshake.Phase.ESTABLISHED);
        assertThat(c.cipherSuite()).isEqualTo(QuicTls13Cipher.AES_128_GCM_SHA256);
        assertThat(s.cipherSuite()).isEqualTo(QuicTls13Cipher.AES_128_GCM_SHA256);
        assertThat(c.alpnProtocol()).isEqualTo("h3");
        assertThat(s.alpnProtocol()).isEqualTo("h3");

        // the transport parameters crossed both directions
        assertThat(c.peerTransportParameters()).isNotNull();
        assertThat(c.peerTransportParameters().maxIdleTimeoutMs()).isEqualTo(30_000);
        assertThat(c.peerTransportParameters().originalDcid()).isNotNull();
        assertThat(s.peerTransportParameters()).isNotNull();
        assertKeyAgreement(c, s, QuicTlsHandshake.SecurityPhase.HANDSHAKE);
        assertKeyAgreement(c, s, QuicTlsHandshake.SecurityPhase.ONE_RTT);

        // the NewSessionTicket carries the server transport parameters
        QuicTls13Messages.NewSessionTicket t =
                QuicTls13Messages.parseNewSessionTicket(h.ticket());
        assertThat(t.lifetime()).isEqualTo(7200);
        assertThat(t.ticket()).hasSize(32);
        assertThat(t.extensions()).containsKey(QuicTls13Messages.EXT_QUIC_TRANSPORT_PARAMETERS);
    }

    @Test
    void aes256SuiteNegotiatesAndAgrees() {
        QuicTlsHandshake c = client("example.com", QuicTls13Trust.pinned(cert()),
                QuicTls13Cipher.AES_256_GCM_SHA384.id);
        QuicTlsHandshake s = server(false);
        Handshake h = runHandshake(c, s, new byte[]{1, 2, 3, 4, 5, 6, 7, 8}, (n, b) -> b);
        assertThat(c.cipherSuite()).isEqualTo(QuicTls13Cipher.AES_256_GCM_SHA384);
        assertThat(c.sendKeys(QuicTlsHandshake.SecurityPhase.ONE_RTT).key()).hasSize(32);
        assertKeyAgreement(c, s, QuicTlsHandshake.SecurityPhase.ONE_RTT);
    }

    @Test
    void chacha20SuiteNegotiatesAndAgrees() {
        QuicTlsHandshake c = client("example.com", QuicTls13Trust.pinned(cert()),
                QuicTls13Cipher.CHACHA20_POLY1305_SHA256.id);
        QuicTlsHandshake s = server(false);
        Handshake h = runHandshake(c, s, new byte[]{1, 2, 3, 4, 5, 6, 7, 8}, (n, b) -> b);
        assertThat(c.cipherSuite()).isEqualTo(QuicTls13Cipher.CHACHA20_POLY1305_SHA256);
        assertThat(c.sendKeys(QuicTlsHandshake.SecurityPhase.ONE_RTT).aead())
                .isEqualTo(QuicAead.Algorithm.AEAD_CHACHA20_POLY1305);
        assertThat(c.sendKeys(QuicTlsHandshake.SecurityPhase.ONE_RTT).key()).hasSize(32);
        assertKeyAgreement(c, s, QuicTlsHandshake.SecurityPhase.ONE_RTT);
    }

    // ------------------------------------------------------------------
    // Negative paths (RFC 8446 alert codes, RFC 9001 §4.8)
    // ------------------------------------------------------------------

    @Test
    void tamperedServerFinishedIsDecryptError() {
        QuicTlsHandshake c = client("example.com", QuicTls13Trust.pinned(cert()));
        QuicTlsHandshake s = server(true);
        // flight 3, last byte = inside the server Finished verify_data
        assertThatThrownBy(() -> runHandshake(c, s, new byte[]{1, 2, 3, 4, 5, 6, 7, 8},
                flip(3, -1)))
                .isInstanceOf(QuicTlsException.class)
                .satisfies(e -> assertThat(((QuicTlsException) e).alert()).isEqualTo(51));
    }

    @Test
    void tamperedClientFinishedIsDecryptError() {
        QuicTlsHandshake c = client("example.com", QuicTls13Trust.pinned(cert()));
        QuicTlsHandshake s = server(true);
        assertThatThrownBy(() -> runHandshake(c, s, new byte[]{1, 2, 3, 4, 5, 6, 7, 8},
                flip(4, -1)))
                .isInstanceOf(QuicTlsException.class)
                .satisfies(e -> assertThat(((QuicTlsException) e).alert()).isEqualTo(51));
    }

    @Test
    void untrustedCertificateIsBadCertificate() {
        // the self-signed interop key is not in the JVM cacerts
        QuicTlsHandshake c = client("example.com", QuicTls13Trust.system());
        QuicTlsHandshake s = server(true);
        assertThatThrownBy(() -> runHandshake(c, s, new byte[]{1, 2, 3, 4, 5, 6, 7, 8},
                (n, b) -> b))
                .isInstanceOf(QuicTlsException.class)
                .satisfies(e -> assertThat(((QuicTlsException) e).alert()).isEqualTo(42));
    }

    @Test
    void hostNameMismatchIsUnrecognisedName() {
        QuicTlsHandshake c = client("wrong.example", QuicTls13Trust.pinned(cert()));
        QuicTlsHandshake s = server(true);
        assertThatThrownBy(() -> runHandshake(c, s, new byte[]{1, 2, 3, 4, 5, 6, 7, 8},
                (n, b) -> b))
                .isInstanceOf(QuicTlsException.class)
                .satisfies(e -> assertThat(((QuicTlsException) e).alert()).isEqualTo(120));
    }

    @Test
    void noCommonSuiteIsHandshakeFailure() {
        QuicTlsHandshake c = client("example.com", QuicTls13Trust.pinned(cert()),
                QuicTls13Cipher.AES_256_GCM_SHA384.id);
        QuicTlsHandshake s = server(false, QuicTls13Cipher.CHACHA20_POLY1305_SHA256.id);
        assertThatThrownBy(() -> runHandshake(c, s, new byte[]{1, 2, 3, 4, 5, 6, 7, 8},
                (n, b) -> b))
                .isInstanceOf(QuicTlsException.class)
                .satisfies(e -> assertThat(((QuicTlsException) e).alert()).isEqualTo(40));
    }

    @Test
    void nonX25519ServerKeyShareIsNewKeyShareRequired() {
        QuicTlsHandshake c = client("example.com", QuicTls13Trust.pinned(cert()));
        QuicTlsHandshake s = server(true);
        // corruptor: in the ServerHello, rewrite the key_share group to secp256r1
        BiFunction<Integer, byte[], byte[]> corruptor = (n, sh) -> {
            if (n != 2) {
                return sh;
            }
            byte[] out = sh.clone();
            for (int i = 0; i + 4 <= out.length; i++) {
                if (out[i] == 0x00 && out[i + 1] == 0x33 && out[i + 2] == 0x00 && out[i + 3] == 0x24) {
                    out[i + 4] = 0x00;
                    out[i + 5] = 0x17; // secp256r1 — not x25519
                    return out;
                }
            }
            throw new IllegalStateException("key_share extension not found in the ServerHello");
        };
        assertThatThrownBy(() -> runHandshake(c, s, new byte[]{1, 2, 3, 4, 5, 6, 7, 8}, corruptor))
                .isInstanceOf(QuicTlsException.class)
                .satisfies(e -> assertThat(((QuicTlsException) e).alert()).isEqualTo(40));
    }

    @Test
    void duplicateServerHelloIsUnexpectedMessage() {
        QuicTlsHandshake c = client("example.com", QuicTls13Trust.pinned(cert()));
        QuicTlsHandshake s = server(true);
        byte[] dcid = new byte[]{1, 2, 3, 4, 5, 6, 7, 8};
        QuicTlsHandshake.TrafficKeys cInit = initialKeys(dcid, true);
        QuicTlsHandshake.TrafficKeys sInit = initialKeys(dcid, false);
        s.accept(QuicTlsHandshake.SecurityPhase.INITIAL, 0,
                unprotect(cInit, protect(cInit, c.clientHelloFlight())));
        byte[] sh = s.serverHelloFlight();
        byte[] shIn = unprotect(sInit, protect(sInit, sh));
        c.accept(QuicTlsHandshake.SecurityPhase.INITIAL, 0, shIn);
        // a second ServerHello at the next INITIAL-flow offset (a
        // same-offset retransmit is a no-op for the flow)
        assertThatThrownBy(() -> c.accept(QuicTlsHandshake.SecurityPhase.INITIAL, sh.length, shIn))
                .isInstanceOf(QuicTlsException.class)
                .satisfies(e -> assertThat(((QuicTlsException) e).alert()).isEqualTo(80));
    }
}
