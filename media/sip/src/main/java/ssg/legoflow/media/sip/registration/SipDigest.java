package ssg.legoflow.media.sip.registration;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
/**
 * SIP HTTP Digest authentication per RFC 3261 section 22.2.3.
 *
 * <p>Computes the {@code Authorization: Digest ...} credential from a
 * {@code WWW-Authenticate} challenge and verifies the response against
 * Asterisk (pjsip 2.17): unauthenticated REGISTER is challenged with
 * {@code realm/nonce/qop="auth"}, and the computed response must be
 * accepted on the re-sent REGISTER.
 *
 * <p>Formulae (RFC 3261 22.2.3):
 * <pre>{@code
 * HA1      = MD5(username:realm:password)
 * HA2      = MD5(method:digest-uri)
 * response = MD5(HA1:nonce:nc:cnonce:qop:HA2)   // qop present
 * response = MD5(HA1:nonce:HA2)                 // no qop
 * }</pre>
 *
 * @since 0.1.0
 */
public final class SipDigest {

    /**
     * A parsed Digest authentication challenge.
     *
     * @param realm the authentication realm
     * @param nonce the challenge nonce (server-generated)
     * @param qop   the quality-of-protection value, or null if absent
     * @since 0.1.0
     */
    public record Challenge(String realm, String nonce, String qop) {
    }

    private SipDigest() {
    }

    /**
     * Parses a {@code WWW-Authenticate: Digest ...} (or
     * {@code Proxy-Authenticate}) header value.
     *
     * @param wwwAuthenticate the header value (scheme prefix included,
     *                        e.g. {@code Digest realm="asterisk",nonce="..."});
     *                        must not be null
     * @return the parsed challenge
     * @throws IllegalArgumentException if the value is not a Digest challenge
     * @since 0.1.0
     */
    public static Challenge parseChallenge(String wwwAuthenticate) {
        if (wwwAuthenticate == null || !wwwAuthenticate.regionMatches(true, 0, "Digest", 0, 6)) {
            throw new IllegalArgumentException("Not a Digest challenge: " + wwwAuthenticate);
        }
        String realm = null;
        String nonce = null;
        String qop = null;
        for (String param : wwwAuthenticate.substring(6).split(",")) {
            String trimmed = param.trim();
            int eq = trimmed.indexOf('=');
            if (eq < 0) {
                continue;
            }
            String key = trimmed.substring(0, eq).trim().toLowerCase(Locale.ROOT);
            String value = unquote(trimmed.substring(eq + 1).trim());
            switch (key) {
                case "realm" -> realm = value;
                case "nonce" -> nonce = value;
                case "qop" -> qop = value;
                default -> { }
            }
        }
        if (realm == null || nonce == null) {
            throw new IllegalArgumentException("Challenge missing realm/nonce: " + wwwAuthenticate);
        }
        return new Challenge(realm, nonce, qop);
    }

    /**
     * Computes HA1 = MD5(username:realm:password).
     *
     * @param username the username
     * @param realm    the realm
     * @param password the password
     * @return the hex-encoded HA1
     * @since 0.1.0
     */
    public static String ha1(String username, String realm, String password) {
        return md5(username + ":" + realm + ":" + password);
    }

    /**
     * Computes HA2 = MD5(method:digest-uri).
     *
     * @param method    the SIP method (e.g. "REGISTER")
     * @param digestUri the request URI
     * @return the hex-encoded HA2
     * @since 0.1.0
     */
    public static String ha2(String method, String digestUri) {
        return md5(method + ":" + digestUri);
    }

    /**
     * Computes the digest response value.
     *
     * @param ha1    the HA1 hash
     * @param nonce  the challenge nonce
     * @param nc     the request-count (8-digit counter)
     * @param cnonce the client nonce
     * @param qop    the quality-of-protection, or null for the no-qop form
     * @param ha2    the HA2 hash
     * @return the hex-encoded response
     * @since 0.1.0
     */
    public static String response(String ha1, String nonce, String nc, String cnonce, String qop, String ha2) {
        return (qop != null && !qop.isEmpty())
                ? md5(ha1 + ":" + nonce + ":" + nc + ":" + cnonce + ":" + qop + ":" + ha2)
                : md5(ha1 + ":" + nonce + ":" + ha2);
    }

    /**
     * Formats a request counter as the 8-digit {@code nc} parameter.
     *
     * @param value the counter value
     * @return the zero-padded 8-digit string
     * @since 0.1.0
     */
    public static String formatCounter(long value) {
        return String.format("%08d", value);
    }

    /**
     * Builds the full {@code Authorization} header value for a challenge.
     *
     * <p>Counter semantics (RFC 3261 22.2.3): within one challenge the
     * {@code nc} value MUST increase monotonically; a re-used counter
     * (replay) is rejected.
     *
     * @param username  the username
     * @param password  the password
     * @param method    the SIP method
     * @param digestUri the request URI (must match the REGISTER request-URI)
     * @param challenge the parsed challenge
     * @param counter   the request counter for this challenge (>= 1)
     * @param cnonce    the client nonce (arbitrary unique token)
     * @return the Authorization header value
     * @since 0.1.0
     */
    public static String authorizationHeader(String username, String password, String method,
            String digestUri, Challenge challenge, long counter, String cnonce) {
        String nc = formatCounter(counter);
        String resp = response(
                ha1(username, challenge.realm(), password),
                challenge.nonce(), nc, cnonce, challenge.qop(),
                ha2(method, digestUri));
        StringBuilder sb = new StringBuilder("Digest username=\"")
                .append(username)
                .append("\", realm=\"").append(challenge.realm())
                .append("\", nonce=\"").append(challenge.nonce()).append('"');
        if (challenge.qop() != null) {
            sb.append(", cnonce=\"").append(cnonce).append('"')
                    .append(", nc=").append(nc)
                    .append(", qop=").append(challenge.qop());
        }
        return sb.append(", uri=\"").append(digestUri).append('"')
                .append(", response=\"").append(resp).append('"')
                .toString();
    }

    private static String unquote(String value) {
        if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }

    private static String md5(String data) {
        try {
            byte[] digest = MessageDigest.getInstance("MD5")
                    .digest(data.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16))
                        .append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 unavailable", e);
        }
    }
}
