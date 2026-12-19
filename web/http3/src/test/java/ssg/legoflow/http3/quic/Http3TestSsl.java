package ssg.legoflow.http3.quic;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;
import java.io.ByteArrayInputStream;
import java.security.KeyPair;
import java.security.KeyStore;
import java.security.KeyFactory;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;

/**
 * Test-only SSL contexts backed by a single embedded self-signed EC
 * P-256 key pair (CN=lego-flow-test, valid 2026-2036). The same key
 * material as the service module's {@code TestSsl} fixture. A permissive
 * trust manager accepts the self-signed peer, which the default trust
 * managers would reject.
 *
 * <p>For in-memory loopback tests only — never ship this key.
 */
final class Http3TestSsl {

    private static final String KEY_PEM = """
            -----BEGIN PRIVATE KEY-----
            MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQg6zN6QD9QuG31mTnC
            1SnoODaSoTSmZ5LNn8QbIVDaGBihRANCAAQydOojT0yMP4XgECWX1aVBHjNrVq0g
            vzukX8EmBd1McRlFgmyrbhG+Z319bwPE8wcAxJauGBh5iKhoq+iNoIQt
            -----END PRIVATE KEY-----
            """;

    private static final String CERT_PEM = """
            -----BEGIN CERTIFICATE-----
            MIIBITCByAIJAPBzcZUnMmjhMAoGCCqGSM49BAMCMBkxFzAVBgNVBAMMDmxlZ28t
            Zmxvdy10ZXN0MB4XDTI2MTIwNjEwNTUwNloXDTM2MTIwMzEwNTUwNlowGTEXMBUG
            A1UEAwwObGVnby1mbG93LXRlc3QwWTATBgcqhkjOPQIBBggqhkjOPQMBBwNCAAQy
            dOojT0yMP4XgECWX1aVBHjNrVq0gvzukX8EmBd1McRlFgmyrbhG+Z319bwPE8wcA
            xJauGBh5iKhoq+iNoIQtMAoGCCqGSM49BAMCA0gAMEUCIQCtE1egUHvNr5VT3p/g
            ndT2xeCd6CAPM3wD2Ej7djO0NgIgNYiBlbOqROJNl2A3idKzl7evGC6l/ChkA3Ux
            jrfce9o=
            -----END CERTIFICATE-----
            """;

    private static final TrustManager PERMISSIVE = new X509ExtendedTrustManager() {
        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) {}

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) {}

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType,
                                       java.net.Socket socket) {}

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType,
                                       java.net.Socket socket) {}

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType,
                                       javax.net.ssl.SSLEngine engine) {}

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType,
                                       javax.net.ssl.SSLEngine engine) {}
    };

    private static final KeyPair KEY_PAIR = load();

    private Http3TestSsl() {
    }

    private static byte[] pemBody(String pem) {
        return Base64.getMimeDecoder().decode(
                pem.lines().filter(l -> !l.startsWith("-----")).toList().toString());
    }

    private static KeyPair load() {
        try {
            var kf = KeyFactory.getInstance("EC");
            var key = kf.generatePrivate(new PKCS8EncodedKeySpec(pemBody(KEY_PEM)));
            var cf = CertificateFactory.getInstance("X.509");
            var cert = (X509Certificate) cf.generateCertificate(
                    new ByteArrayInputStream(pemBody(CERT_PEM)));
            return new KeyPair(cert.getPublicKey(), key);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to load test key material", e);
        }
    }

    /** An SSLContext with the embedded key as server credentials and permissive trust. */
    static SSLContext serverContext() throws Exception {
        var ks = KeyStore.getInstance(KeyStore.getDefaultType());
        ks.load(null);
        var cf = CertificateFactory.getInstance("X.509");
        var cert = (X509Certificate) cf.generateCertificate(
                new ByteArrayInputStream(pemBody(CERT_PEM)));
        ks.setKeyEntry("test", KEY_PAIR.getPrivate(), "changeit".toCharArray(),
                new java.security.cert.Certificate[]{cert});

        var kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, "changeit".toCharArray());

        var ctx = SSLContext.getInstance("TLSv1.3");
        ctx.init(kmf.getKeyManagers(), new TrustManager[]{PERMISSIVE}, null);
        return ctx;
    }
}
