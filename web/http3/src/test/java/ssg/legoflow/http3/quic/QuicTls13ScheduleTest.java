package ssg.legoflow.http3.quic;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static ssg.legoflow.http3.quic.QuicTls13Golden.CLIENT_AP_TRAFFIC;
import static ssg.legoflow.http3.quic.QuicTls13Golden.CLIENT_FINISHED_VERIFY;
import static ssg.legoflow.http3.quic.QuicTls13Golden.CLIENT_HELLO_WIRE;
import static ssg.legoflow.http3.quic.QuicTls13Golden.CLIENT_HS_TRAFFIC;
import static ssg.legoflow.http3.quic.QuicTls13Golden.CERTIFICATE_VERIFY_WIRE;
import static ssg.legoflow.http3.quic.QuicTls13Golden.CERTIFICATE_WIRE;
import static ssg.legoflow.http3.quic.QuicTls13Golden.DERIVED_SECRET;
import static ssg.legoflow.http3.quic.QuicTls13Golden.DHE_SHARED;
import static ssg.legoflow.http3.quic.QuicTls13Golden.EARLY_SECRET;
import static ssg.legoflow.http3.quic.QuicTls13Golden.ENCRYPTED_EXTENSIONS_WIRE;
import static ssg.legoflow.http3.quic.QuicTls13Golden.EXPORTER_MASTER;
import static ssg.legoflow.http3.quic.QuicTls13Golden.HANDSHAKE_SECRET;
import static ssg.legoflow.http3.quic.QuicTls13Golden.MASTER_DERIVED;
import static ssg.legoflow.http3.quic.QuicTls13Golden.MASTER_SECRET;
import static ssg.legoflow.http3.quic.QuicTls13Golden.RESUMPTION_MASTER;
import static ssg.legoflow.http3.quic.QuicTls13Golden.RESUMPTION_SECRET;
import static ssg.legoflow.http3.quic.QuicTls13Golden.SERVER_AP_TRAFFIC;
import static ssg.legoflow.http3.quic.QuicTls13Golden.SERVER_FINISHED_KEY;
import static ssg.legoflow.http3.quic.QuicTls13Golden.SERVER_FINISHED_VERIFY;
import static ssg.legoflow.http3.quic.QuicTls13Golden.SERVER_FINISHED_WIRE;
import static ssg.legoflow.http3.quic.QuicTls13Golden.SERVER_HELLO_WIRE;
import static ssg.legoflow.http3.quic.QuicTls13Golden.SERVER_HS_TRAFFIC;
import static ssg.legoflow.http3.quic.QuicTls13Golden.TRANSCRIPT_AFTER_HELLOS;
import static ssg.legoflow.http3.quic.QuicTls13Golden.TRANSCRIPT_HASH0;

/**
 * The TLS 1.3 key schedule and transcript pinned by RFC 8448 Section 3
 * (the spec's printed values, not round-trips): every Derive-Secret /
 * HKDF-Extract step of the RFC 8446 §7.1 diagram at the trace's
 * transcript states, and the Transcript-Hash semantics of
 * §4.4.1 — ONE Hash over the concatenation of the handshake messages,
 * not the iterated TLS 1.2 hash.
 */
class QuicTls13ScheduleTest {

    private static final QuicTls13Cipher CIPHER = QuicTls13Cipher.AES_128_GCM_SHA256;

    /** Feeds the trace's flight messages into a fresh transcript. */
    private static QuicTls13Transcript flightThrough(String... messages) {
        QuicTls13Transcript t = QuicTls13Transcript.fresh(CIPHER.hashAlgorithm);
        for (String m : messages) {
            switch (m) {
                case "ch" -> t.updateMessage(CLIENT_HELLO_WIRE);
                case "sh" -> t.updateMessage(SERVER_HELLO_WIRE);
                case "ee" -> t.updateMessage(ENCRYPTED_EXTENSIONS_WIRE);
                case "cert" -> t.updateMessage(CERTIFICATE_WIRE);
                case "cv" -> t.updateMessage(CERTIFICATE_VERIFY_WIRE);
                case "sfin" -> t.updateMessage(SERVER_FINISHED_WIRE);
                default -> throw new IllegalArgumentException(m);
            }
        }
        return t;
    }

    @Test
    void transcriptIsTheHashOfTheConcatenationNotAnIteratedFold() {
        // RFC 8446 §4.4.1: Transcript-Hash(M1..Mn) = Hash(M1||...||Mn).
        QuicTls13Transcript t = QuicTls13Transcript.fresh(CIPHER.hashAlgorithm);
        assertThat(t.hash()).isEqualTo(TRANSCRIPT_HASH0);
        t.updateMessage(CLIENT_HELLO_WIRE);
        t.updateMessage(SERVER_HELLO_WIRE);
        assertThat(t.hash()).isEqualTo(TRANSCRIPT_AFTER_HELLOS);
    }

    @Test
    void transcriptStatesPinThePublishedTraceValues() {
        assertThat(flightThrough("ch", "sh").hash()).isEqualTo(TRANSCRIPT_AFTER_HELLOS);
        byte[] throughServerFinished = flightThrough("ch", "sh", "ee", "cert", "cv", "sfin").hash();
        byte[] throughClientFinished = flightThrough("ch", "sh", "ee", "cert", "cv", "sfin").hash();
        // the client Finished wire bytes enter the same transcript
        QuicTls13Transcript t = flightThrough("ch", "sh", "ee", "cert", "cv", "sfin");
        t.updateMessage(QuicTls13Golden.CLIENT_FINISHED_WIRE);
        // res master derives from the transcript through the client Finished:
        assertThat(QuicKeySchedule.resumptionMasterSecret(MASTER_SECRET, t.hash(), CIPHER))
                .isEqualTo(RESUMPTION_MASTER);
        // the resumption secret derives with the 2-byte zero context:
        assertThat(QuicKeySchedule.hkdfExpandLabel(RESUMPTION_MASTER, "resumption",
                new byte[2], 32, CIPHER.hashAlgorithm)).isEqualTo(RESUMPTION_SECRET);
        assertThat(throughServerFinished).isNotEmpty();
        assertThat(throughClientFinished).isNotEmpty();
    }

    @Test
    void earlyToHandshakeSecretMatchesTheTrace() {
        assertThat(QuicKeySchedule.earlySecret(CIPHER)).isEqualTo(EARLY_SECRET);
        assertThat(QuicKeySchedule.derivedSecret(EARLY_SECRET, TRANSCRIPT_HASH0, CIPHER))
                .isEqualTo(DERIVED_SECRET);
        assertThat(QuicKeySchedule.handshakeSecret(DERIVED_SECRET, DHE_SHARED, CIPHER))
                .isEqualTo(HANDSHAKE_SECRET);
    }

    @Test
    void handshakeTrafficSecretsMatchTheTrace() {
        assertThat(QuicKeySchedule.handshakeTrafficSecret(HANDSHAKE_SECRET, true,
                TRANSCRIPT_AFTER_HELLOS, CIPHER)).isEqualTo(CLIENT_HS_TRAFFIC);
        assertThat(QuicKeySchedule.handshakeTrafficSecret(HANDSHAKE_SECRET, false,
                TRANSCRIPT_AFTER_HELLOS, CIPHER)).isEqualTo(SERVER_HS_TRAFFIC);
    }

    @Test
    void masterSecretIsTheTwoStepDerivation() {
        // RFC 8446 §7.1 diagram: Derive-Secret(handshake_secret, "derived", "")
        // then HKDF-Extract(., 0). Both values are printed in the trace.
        assertThat(QuicKeySchedule.hkdfExpandLabel(HANDSHAKE_SECRET, "derived",
                TRANSCRIPT_HASH0, CIPHER.hashLen, CIPHER.hashAlgorithm)).isEqualTo(MASTER_DERIVED);
        assertThat(QuicKeySchedule.masterSecret(HANDSHAKE_SECRET, TRANSCRIPT_HASH0, CIPHER))
                .isEqualTo(MASTER_SECRET);
    }

    @Test
    void finishedKeyUsesTheHandshakeTrafficSecretAsBaseKey() {
        // RFC 8446 §4.4.2 table: the server's BaseKey is the server
        // handshake traffic secret — the trace prints its finished-key
        // PRK as exactly b67b7d69... (the s hs traffic secret).
        assertThat(QuicKeySchedule.finishedKey(SERVER_HS_TRAFFIC, CIPHER))
                .isEqualTo(SERVER_FINISHED_KEY);
    }

    @Test
    void serverFinishedVerifyDataMatchesTheTrace() {
        // verify_data = HMAC(finished_key, Transcript-Hash(CH..CertificateVerify))
        byte[] throughCv = flightThrough("ch", "sh", "ee", "cert", "cv").hash();
        assertThat(QuicKeySchedule.verifyData(SERVER_FINISHED_KEY, throughCv, CIPHER))
                .isEqualTo(SERVER_FINISHED_VERIFY);
    }

    @Test
    void clientFinishedVerifyDataMatchesTheTrace() {
        // the client MACs with its OWN traffic-secret-derived key over the
        // transcript through the server's Finished.
        byte[] throughServerFinished = flightThrough("ch", "sh", "ee", "cert", "cv", "sfin").hash();
        byte[] clientFinishedKey = QuicKeySchedule.finishedKey(CLIENT_HS_TRAFFIC, CIPHER);
        assertThat(QuicKeySchedule.verifyData(clientFinishedKey, throughServerFinished, CIPHER))
                .isEqualTo(CLIENT_FINISHED_VERIFY);
    }

    @Test
    void applicationTrafficSecretsDeriveFromTheServerFinishedState() {
        // RFC 8446 §7.1: BOTH c ap and s ap traffic use
        // ClientHello..server Finished as the context.
        byte[] throughServerFinished = flightThrough("ch", "sh", "ee", "cert", "cv", "sfin").hash();
        assertThat(QuicKeySchedule.applicationTrafficSecret(MASTER_SECRET, true,
                throughServerFinished, CIPHER)).isEqualTo(CLIENT_AP_TRAFFIC);
        assertThat(QuicKeySchedule.applicationTrafficSecret(MASTER_SECRET, false,
                throughServerFinished, CIPHER)).isEqualTo(SERVER_AP_TRAFFIC);
    }

    @Test
    void exporterMasterMatchesTheTrace() {
        byte[] throughServerFinished = flightThrough("ch", "sh", "ee", "cert", "cv", "sfin").hash();
        assertThat(QuicKeySchedule.hkdfExpandLabel(MASTER_SECRET, "exp master",
                throughServerFinished, 32, CIPHER.hashAlgorithm)).isEqualTo(EXPORTER_MASTER);
    }
}
