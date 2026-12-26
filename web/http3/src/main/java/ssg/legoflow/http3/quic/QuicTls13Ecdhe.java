package ssg.legoflow.http3.quic;

import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.security.PublicKey;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;

/**
 * The TLS 1.3 (EC)DHE key exchange of the QUIC profile, restricted to
 * the named group x25519 (RFC 8446 B.3.1.4, group 0x001D).
 *
 * <p>RFC 9001 mandates that the server pick a group from the client's
 * {@code key_share} extension, and the QUIC interop deployments
 * (Caddy, aioquic) advertise x25519 by default; supporting only
 * x25519 keeps the handshake a single deterministic path. The
 * client offers exactly one key share, so the server's selection is
 * the client's own group and no {@code key_share} retry flight
 * (RFC 8446 §6.2, server Hello with missing key_share) can occur.</p>
 *
 * <p>X25519 itself is the self-contained scalar multiplication of
 * RFC 7748 §5, ported verbatim (the a24 constant 121665, the
 * clamping of the scalar, and the cswap ladder). The public key is
 * the u-coordinate of {@code X25519(k, u=9)} (RFC 7748 §6) — the
 * base point enters as its u-coordinate 9 only, so no base-point
 * encoding is needed. The shared secret is the raw 32-byte output
 * and feeds the key schedule as {@code handshake_secret =
 * HKDF-Extract(derived_secret, (EC)DHE)} (RFC 8446 §7.1, via
 * {@link QuicKeySchedule#handshakeSecret}).</p>
 *
 * @since 0.1.0
 */
public final class QuicTls13Ecdhe {

    /** The named group this module supports (x25519, RFC 8446 B.3.1.4). */
    public static final int GROUP_X25519 = QuicTls13Messages.GROUP_X25519;

    /** The raw public key length for x25519. */
    public static final int PUBLIC_KEY_LENGTH = 32;

    /**
     * The base field of the Montgomery curve: {@code p = 2^255 - 19}
     * (RFC 7748 §5).
     */
    private static final BigInteger P = BigInteger.TWO.pow(255)
            .subtract(BigInteger.valueOf(19));

    /**
     * The a24 constant of the a = 486662 Montgomery curve:
     * {@code a24 = (a + 2) / 12 = 121665} (RFC 7748 §5).
     */
    private static final BigInteger A24 = BigInteger.valueOf(121665);

    /**
     * The u-coordinate of the base point in the little-endian form
     * the ladder consumes. RFC 7748 §6 defines the public key as
     * {@code X25519(a, 9)} — the full base-point encoding is never
     * needed, only this u-coordinate.
     */
    private static final byte[] BASE_POINT_U =
            new byte[]{9, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                    0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0};

    /**
     * The fixed 12-byte X.509 SubjectPublicKeyInfo prefix of a raw
     * x25519 public key: {@code SEQUENCE(42) { SEQUENCE(5) { OID },
     * BIT STRING(33, 0 unused bits) { <32-byte key> } }}. The JDK's
     * {@code X509EncodedKeySpec} requires the full SPKI, and
     * {@code PublicKey.getEncoded()} returns it — so the 32-byte wire
     * form is wrapped/unwrapped with this prefix.
     */
    private static final byte[] SPKI_PREFIX =
            fromHex("302a300506032b656e032100");

    /**
     * The fixed 16-byte PKCS#8 prefix of a raw x25519 private key
     * (RFC 8410): {@code SEQUENCE(46) { INTEGER(0), SEQUENCE(5) {
     * OID }, OCTET STRING(34) { OCTET STRING(32) { <32-byte key> } } }}
     * — the raw key is the 32-byte tail of the 48-byte encoding.
     */
    private static final byte[] PKCS8_PREFIX =
            fromHex("302e020100300506032b656e04220420");

    private QuicTls13Ecdhe() {
    }

    /**
     * Generates a fresh x25519 key pair.
     *
     * @return the key pair
     */
    public static KeyPair generateKeyPair() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("X25519");
            return generator.generateKeyPair();
        } catch (NoSuchAlgorithmException e) {
            throw new QuicTlsException("X25519 key generation unsupported", e);
        }
    }

    /**
     * Rebuilds an x25519 key pair from the 32-byte raw private key
     * (the public half is derived). Used to pin the RFC 8448 trace
     * key pair in the golden tests.
     *
     * @param privateKey the 32-byte raw private key
     * @return the key pair
     */
    public static KeyPair fromPrivate(byte[] privateKey) {
        if (privateKey.length != PUBLIC_KEY_LENGTH) {
            throw new QuicTlsException("Unexpected X25519 private key length: " + privateKey.length);
        }
        try {
            java.security.spec.PKCS8EncodedKeySpec spec =
                    new java.security.spec.PKCS8EncodedKeySpec(pkcs8Wrap(privateKey));
            java.security.KeyFactory factory = java.security.KeyFactory.getInstance("X25519");
            java.security.PrivateKey priv = factory.generatePrivate(spec);
            return new KeyPair(peerKey(x25519Public(priv)), priv);
        } catch (GeneralSecurityException e) {
            throw new QuicTlsException("X25519 key reconstruction failed", e);
        }
    }

    /** The PKCS#8 wrap of a raw x25519 private key (RFC 8410). */
    private static byte[] pkcs8Wrap(byte[] raw) {
        byte[] out = new byte[PKCS8_PREFIX.length + raw.length];
        System.arraycopy(PKCS8_PREFIX, 0, out, 0, PKCS8_PREFIX.length);
        System.arraycopy(raw, 0, out, PKCS8_PREFIX.length, raw.length);
        return out;
    }

    /**
     * Derives the raw 32-byte x25519 public key from the private key:
     * {@code X25519(k, u=9)} — the u-coordinate of the base point
     * multiplication (RFC 7748 §6).
     */
    static byte[] x25519Public(java.security.PrivateKey privateKey) {
        return x25519(rawPrivate(privateKey), BASE_POINT_U);
    }

    /**
     * The X25519 scalar multiplication of RFC 7748 §5: the clamped
     * 255-bit scalar {@code k} applied to the u-coordinate {@code u},
     * returning the u-coordinate of the result. Both operands and the
     * result are 32-byte little-endian values.
     *
     * @param k the 32-byte private scalar (clamped per RFC 7748 §5)
     * @param u the 32-byte u-coordinate (public key or base point)
     * @return the 32-byte u-coordinate of {@code X25519(k, u)}
     */
    public static byte[] x25519(byte[] k, byte[] u) {
        if (k.length != PUBLIC_KEY_LENGTH || u.length != PUBLIC_KEY_LENGTH) {
            throw new QuicTlsException("X25519 operands must be 32 bytes, got "
                    + k.length + "/" + u.length);
        }
        // Clamping (RFC 7748 §5 decodeScalar25519): clear the low three
        // bits of the first byte, clear the top bit and set the next
        // bit of the last byte — little-endian, k[0] is low.
        k = k.clone();
        k[0] &= 0xF8;
        k[31] &= 0x7F;
        k[31] |= 0x40;

        BigInteger ki = fromLittleEndian(k);
        BigInteger x1 = fromLittleEndian(u);
        BigInteger x2 = BigInteger.ONE;
        BigInteger z2 = BigInteger.ZERO;
        BigInteger x3 = x1;
        BigInteger z3 = BigInteger.ONE;
        int swap = 0;
        for (int t = 254; t >= 0; t--) {
            int kt = ki.testBit(t) ? 1 : 0;
            swap ^= kt;
            if (swap == 1) {
                BigInteger tmp = x2; x2 = x3; x3 = tmp;
                tmp = z2; z2 = z3; z3 = tmp;
            }
            swap = kt;

            BigInteger a = x2.add(z2).mod(P);
            BigInteger aa = a.multiply(a).mod(P);
            BigInteger b = x2.subtract(z2).mod(P);
            BigInteger bb = b.multiply(b).mod(P);
            BigInteger e = aa.subtract(bb).mod(P);
            BigInteger c = x3.add(z3).mod(P);
            BigInteger d = x3.subtract(z3).mod(P);
            BigInteger da = d.multiply(a).mod(P);
            BigInteger cb = c.multiply(b).mod(P);
            BigInteger newX3 = da.add(cb);
            newX3 = newX3.multiply(newX3).mod(P);
            BigInteger tmp = da.subtract(cb);
            tmp = tmp.multiply(tmp).mod(P);
            BigInteger newZ3 = x1.multiply(tmp).mod(P);
            BigInteger newX2 = aa.multiply(bb).mod(P);
            BigInteger newZ2 = e.multiply(aa.add(A24.multiply(e).mod(P)).mod(P)).mod(P);
            x3 = newX3;
            z3 = newZ3;
            x2 = newX2;
            z2 = newZ2;
        }
        if (swap == 1) {
            BigInteger tmp = x2; x2 = x3; x3 = tmp;
            tmp = z2; z2 = z3; z3 = tmp;
        }
        // The output is the u-coordinate x2 / z2 mod p.
        return toLittleEndian(x2.multiply(z2.modPow(P.subtract(BigInteger.TWO), P)).mod(P));
    }

    /** The 32-byte raw private key: the tail of the PKCS#8 encoding. */
    private static byte[] rawPrivate(java.security.PrivateKey privateKey) {
        byte[] encoded = privateKey.getEncoded();
        if (encoded.length != PKCS8_PREFIX.length + PUBLIC_KEY_LENGTH) {
            throw new QuicTlsException("Unexpected X25519 private key encoding: "
                    + encoded.length + " bytes");
        }
        return Arrays.copyOfRange(encoded, PKCS8_PREFIX.length, encoded.length);
    }

    private static byte[] fromHex(String hex) {
        int n = hex.length() / 2;
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) {
            b[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
        }
        return b;
    }

    /** Little-endian bytes to a non-negative BigInteger. */
    private static BigInteger fromLittleEndian(byte[] le) {
        byte[] be = new byte[le.length];
        for (int i = 0; i < le.length; i++) {
            be[i] = le[le.length - 1 - i];
        }
        return new BigInteger(1, be);
    }

    /** A field element as 32 little-endian bytes (zero-padded). */
    private static byte[] toLittleEndian(BigInteger v) {
        byte[] be = v.toByteArray(); // minimal big-endian
        byte[] out = new byte[PUBLIC_KEY_LENGTH];
        for (int i = 0; i < PUBLIC_KEY_LENGTH; i++) {
            int beIdx = be.length - 1 - i;
            out[i] = beIdx >= 0 ? be[beIdx] : 0;
        }
        return out;
    }

    /**
     * Extracts the 32-byte raw public key from an x25519 key pair.
     * The JDK encodes the key as the full 44-byte X.509
     * SubjectPublicKeyInfo ({@code PublicKey.getEncoded()}) — the raw
     * key is the tail after the fixed 12-byte prefix.
     *
     * @param pair the key pair
     * @return the 32-byte public key
     */
    public static byte[] publicKey(KeyPair pair) {
        byte[] encoded = pair.getPublic().getEncoded();
        if (encoded.length == PUBLIC_KEY_LENGTH) {
            return encoded;
        }
        if (encoded.length == SPKI_PREFIX.length + PUBLIC_KEY_LENGTH) {
            return Arrays.copyOfRange(encoded, SPKI_PREFIX.length, encoded.length);
        }
        throw new QuicTlsException("Unexpected X25519 public key length: " + encoded.length);
    }

    /**
     * Rebuilds a peer x25519 public key from its 32-byte encoding.
     *
     * @param key the 32-byte public key
     * @return the public key
     */
    public static PublicKey peerKey(byte[] key) {
        if (key.length != PUBLIC_KEY_LENGTH) {
            throw QuicTlsException.alert(
                    46, "Malformed key share: expected " + PUBLIC_KEY_LENGTH + " bytes, got " + key.length);
        }
        try {
            java.security.KeyFactory factory = java.security.KeyFactory.getInstance("X25519");
            return factory.generatePublic(new X509EncodedKeySpec(spkiWrap(key)));
        } catch (NoSuchAlgorithmException | InvalidKeySpecException e) {
            throw QuicTlsException.alert(46, "Malformed x25519 public key in key share", e);
        }
    }

    /** Wraps the 32-byte wire key in the fixed x25519 SPKI encoding. */
    private static byte[] spkiWrap(byte[] raw) {
        byte[] out = new byte[SPKI_PREFIX.length + raw.length];
        System.arraycopy(SPKI_PREFIX, 0, out, 0, SPKI_PREFIX.length);
        System.arraycopy(raw, 0, out, SPKI_PREFIX.length, raw.length);
        return out;
    }

    /**
     * Computes the (EC)DHE shared secret: the X25519 of the local
     * scalar with the peer's public u-coordinate (RFC 8446 §7.4: the
     * raw key exchange output, no encoding).
     *
     * @param mine        the local key pair
     * @param peerPublic  the peer's 32-byte public key
     * @return the 32-byte shared secret
     */
    public static byte[] sharedSecret(KeyPair mine, byte[] peerPublic) {
        if (peerPublic.length != PUBLIC_KEY_LENGTH) {
            throw QuicTlsException.alert(
                    46, "Malformed key share: expected " + PUBLIC_KEY_LENGTH + " bytes, got " + peerPublic.length);
        }
        return x25519(rawPrivate(mine.getPrivate()), peerPublic);
    }
}
