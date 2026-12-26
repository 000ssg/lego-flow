package ssg.legoflow.http3.quic;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.cert.CertPath;
import java.security.cert.CertPathValidator;
import java.security.cert.CertificateFactory;
import java.security.cert.PKIXParameters;
import java.security.cert.TrustAnchor;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/**
 * Client-side server-certificate validation of the TLS 1.3 QUIC
 * profile (RFC 8446 §4.4.2, RFC 9001 §8.1): the client MUST verify
 * the server's certificate chain and the hostname, and abort with an
 * alert on failure.
 *
 * <p>Two trust roots are supported: the JVM's default CA store
 * (the CAs of {@code cacerts}) and an explicit set of pinned anchor
 * certificates (the self-signed interop keys). Certificate revocation
 * checking (OCSP/CRL) is out of scope for this profile and disabled
 * on the validator; name verification matches the RFC 6125
 * DNSName/IPAddress semantics against the SNI host name.</p>
 *
 * @since 0.1.0
 */
public final class QuicTls13Trust {

    private final Set<TrustAnchor> anchors;

    private QuicTls13Trust(Set<TrustAnchor> anchors) {
        this.anchors = anchors;
    }

    /**
     * Trusts the JVM's default CA store (the {@code cacerts} of the
     * running JDK).
     *
     * @return the trust manager
     */
    public static QuicTls13Trust system() {
        try {
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init((java.security.KeyStore) null);
            Set<TrustAnchor> anchors = new HashSet<>();
            for (javax.net.ssl.TrustManager tm : tmf.getTrustManagers()) {
                if (tm instanceof X509TrustManager x509) {
                    for (X509Certificate cert : x509.getAcceptedIssuers()) {
                        anchors.add(new TrustAnchor(cert, null));
                    }
                }
            }
            if (anchors.isEmpty()) {
                throw new QuicTlsException("No default trust anchors found (cacerts?)");
            }
            return new QuicTls13Trust(anchors);
        } catch (GeneralSecurityException e) {
            throw new QuicTlsException("Failed to read the default trust store", e);
        }
    }

    /**
     * Trusts exactly the given anchor certificates (self-signed
     * interop keys, test CAs).
     *
     * @param trusted the anchor certificates
     * @return the trust manager
     */
    public static QuicTls13Trust pinned(X509Certificate... trusted) {
        Set<TrustAnchor> anchors = new HashSet<>();
        for (X509Certificate cert : trusted) {
            anchors.add(new TrustAnchor(cert, null));
        }
        return new QuicTls13Trust(anchors);
    }

    /**
     * Verifies the server's certificate chain (DER encodings,
     * end-entity first) against the trust roots and checks the
     * hostname.
     *
     * @param certDer      the chain, end-entity first (at least one)
     * @param expectedHost the SNI host name the client connected to
     * @throws QuicTlsException (bad_certificate class alerts) on any
     *                          validation failure
     */
    public void verifyChain(byte[][] certDer, String expectedHost) {
        if (certDer.length == 0) {
            throw QuicTlsException.alert(42, "Empty certificate list in the server's Certificate message");
        }
        try {
            CertificateFactory factory = CertificateFactory.getInstance("X.509");
            List<X509Certificate> chain = new ArrayList<>();
            for (byte[] der : certDer) {
                chain.add((X509Certificate) factory.generateCertificate(new java.io.ByteArrayInputStream(der)));
            }
            CertPath path = factory.generateCertPath(chain);
            PKIXParameters params = new PKIXParameters(anchors);
            params.setRevocationEnabled(false); // out of scope for this profile
            CertPathValidator validator = CertPathValidator.getInstance("PKIX");
            validator.validate(path, params);
            verifyHost(chain.get(0), expectedHost);
        } catch (QuicTlsException e) {
            throw e;
        } catch (GeneralSecurityException e) {
            throw QuicTlsException.alert(42, "Certificate path validation failed: " + e.getMessage(), e);
        }
    }

    /**
     * The RFC 6125 hostname check against the end-entity certificate's
     * SANs (dNSName / iPAddress), falling back to the subject CN when
     * no SAN is present.
     */
    private static void verifyHost(X509Certificate leaf, String host) {
        if (host == null || host.isEmpty()) {
            throw QuicTlsException.alert(42, "No host name to verify against (missing SNI?)");
        }
        List<java.util.Map.Entry<Integer, Object>> sans = readSans(leaf);
        for (var entry : sans) {
            int type = entry.getKey();
            Object value = entry.getValue();
            if (type == 2 && matchName((String) value, host)) {
                return;
            }
            if (type == 7 && matchIp((java.util.List<Byte>) value, host)) {
                return;
            }
        }
        if (sans.isEmpty()) {
            // RFC 6125: fall back to the subject CN when no SAN is present.
            String cn = extractCn(leaf.getSubjectX500Principal().getName(javax.security.auth.x500.X500Principal.RFC2253));
            if (cn != null && matchName(cn, host)) {
                return;
            }
        }
        throw QuicTlsException.alert(120, "Server certificate does not match host: " + host);
    }

    private static List<java.util.Map.Entry<Integer, Object>> readSans(X509Certificate leaf) {
        try {
            var raw = leaf.getSubjectAlternativeNames();
            if (raw == null) {
                return List.of();
            }
            List<java.util.Map.Entry<Integer, Object>> out = new ArrayList<>();
            for (var entry : raw) {
                out.add(java.util.Map.entry((Integer) entry.get(0), entry.get(1)));
            }
            return out;
        } catch (java.security.cert.CertificateParsingException e) {
            throw QuicTlsException.alert(42, "Certificate SAN parsing failed", e);
        }
    }

    /** Wildcard-aware name match (RFC 6125: one leading wildcard label). */
    static boolean matchName(String pattern, String host) {
        String lower = pattern.toLowerCase(java.util.Locale.ROOT);
        String want = host.toLowerCase(java.util.Locale.ROOT);
        if (lower.startsWith("*.")) {
            String suffix = lower.substring(2);
            int dot = want.indexOf('.');
            return dot > 0 && want.substring(dot).equals("." + suffix);
        }
        return lower.equals(want);
    }

    private static boolean matchIp(java.util.List<Byte> ip, String host) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ip.size(); i++) {
            if (i > 0) {
                sb.append('.');
            }
            sb.append(ip.get(i) & 0xFF);
        }
        return sb.toString().equals(host);
    }

    private static String extractCn(String rfc2253) {
        for (String part : rfc2253.split("(?<!\\\\),")) {
            String p = part.trim();
            if (p.startsWith("CN=")) {
                return p.substring(3);
            }
        }
        return null;
    }
}
