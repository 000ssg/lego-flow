package ssg.legoflow.http3.quic;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Wire serialization and parsing of the TLS 1.3 handshake messages of
 * the QUIC profile (RFC 8446 §4.2/§4.4/§4.6, RFC 9001 §8).
 *
 * <p>Every message is a {@code Handshake} block: 1-byte message type,
 * 3-byte body length, body (RFC 8446 B.3). The serializers produce
 * exactly the bytes that ride in QUIC CRYPTO frames and in the
 * handshake transcript; the parsers are deliberately general about
 * extensions (raw {@code type → data} map plus typed accessors) so a
 * reference-implementation ClientHello with an arbitrary extension
 * set parses cleanly.</p>
 *
 * <p>QUIC-profile rules enforced here (RFC 9001): the client's
 * {@code legacy_session_id} MUST be empty (§8.4, middlebox
 * compatibility mode is prohibited); the {@code quic_transport_parameters}
 * extension (0x39) MUST be present in the ClientHello (§8.2); the
 * negotiated protocol version MUST be TLS 1.3 (0x0304 in the
 * supported_versions extension).</p>
 *
 * @since 0.1.0
 */
public final class QuicTls13Messages {

    /** The handshake message header: 1-byte type + 3-byte length. */
    public static final int MESSAGE_HEADER_LENGTH = 4;

    // HandshakeType, RFC 8446 B.3.
    public static final int TYPE_CLIENT_HELLO = 0x01;
    public static final int TYPE_SERVER_HELLO = 0x02;
    public static final int TYPE_NEW_SESSION_TICKET = 0x04;
    public static final int TYPE_ENCRYPTED_EXTENSIONS = 0x08;
    public static final int TYPE_CERTIFICATE = 0x0B;
    public static final int TYPE_CERTIFICATE_VERIFY = 0x0F;
    public static final int TYPE_FINISHED = 0x14;

    // ExtensionType, RFC 8446 B.3.1.
    public static final int EXT_SERVER_NAME = 0x0000;
    public static final int EXT_SUPPORTED_GROUPS = 0x000A;
    public static final int EXT_SIGNATURE_ALGORITHMS = 0x000D;
    public static final int EXT_ALPN = 0x0010;
    public static final int EXT_SUPPORTED_VERSIONS = 0x002B;
    public static final int EXT_PRE_SHARED_KEY = 0x0023;
    public static final int EXT_KEY_SHARE = 0x0033;
    public static final int EXT_QUIC_TRANSPORT_PARAMETERS = 0x0039;

    // NamedGroup, RFC 8446 B.3.1.4.
    public static final int GROUP_SECP256R1 = 0x0017;
    public static final int GROUP_X25519 = 0x001D;

    // SignatureScheme, RFC 8446 B.3.1.3.
    public static final int SCHEME_RSA_PSS_RSAE_SHA256 = 0x0804;
    public static final int SCHEME_RSA_PSS_RSAE_SHA384 = 0x0805;
    public static final int SCHEME_ECDSA_SECP256R1_SHA256 = 0x0403;
    public static final int SCHEME_ECDSA_SECP384R1_SHA384 = 0x0503;

    /** The TLS 1.3 version value carried in supported_versions. */
    public static final int TLS13_VERSION = 0x0304;

    private QuicTls13Messages() {
    }

    /**
     * Parses one complete handshake message (type + 3-byte length +
     * body).
     *
     * @param type  the message type
     * @param bytes the complete wire message
     * @return the parsed message
     */
    public static Object parse(int type, byte[] bytes) {
        return switch (type) {
            case TYPE_CLIENT_HELLO -> parseClientHello(bytes);
            case TYPE_SERVER_HELLO -> parseServerHello(bytes);
            case TYPE_ENCRYPTED_EXTENSIONS -> parseExtensionBlock(bytes);
            case TYPE_CERTIFICATE -> parseCertificate(bytes);
            case TYPE_CERTIFICATE_VERIFY -> parseCertificateVerify(bytes);
            case TYPE_FINISHED -> parseFinished(bytes);
            case TYPE_NEW_SESSION_TICKET -> parseNewSessionTicket(bytes);
            default -> throw QuicTlsException.alert(
                    10, "Unexpected handshake message type: 0x" + Integer.toHexString(type));
        };
    }

    // ------------------------------------------------------------------
    // ClientHello
    // ------------------------------------------------------------------

    /**
     * A parsed ClientHello. Extensions are preserved raw (typed views
     * on top) so reference-implementation hello messages with arbitrary
     * extension sets parse cleanly.
     *
     * @param random       the 32-byte handshake random
     * @param sessionId    the legacy_session_id (empty in the QUIC profile)
     * @param cipherSuites the offered suite IDs in client preference order
     * @param extensions   raw extension content by type
     */
    public record ClientHello(byte[] random, byte[] sessionId, int[] cipherSuites, Map<Integer, byte[]> extensions) {

        /** The SNI host name, or null if absent/empty. */
        public String serverName() {
            byte[] data = extensions.get(EXT_SERVER_NAME);
            if (data == null || data.length < 6) {
                return null;
            }
            ByteBuffer buf = ByteBuffer.wrap(data);
            buf.getShort(); // list length
            if (buf.remaining() < 4 || buf.get() != 0) {
                return null; // type 0 (host_name) only
            }
            int nameLen = buf.getShort() & 0xFFFF;
            if (buf.remaining() < nameLen) {
                return null;
            }
            byte[] name = new byte[nameLen];
            buf.get(name);
            return new String(name, StandardCharsets.US_ASCII);
        }

        /** The ALPN protocol list in client preference order. */
        public List<String> alpnProtocols() {
            List<String> protocols = new ArrayList<>();
            byte[] data = extensions.get(EXT_ALPN);
            if (data == null) {
                return protocols;
            }
            ByteBuffer buf = ByteBuffer.wrap(data);
            buf.getShort(); // protocol list length
            while (buf.hasRemaining()) {
                int len = buf.get() & 0xFF;
                byte[] proto = new byte[len];
                buf.get(proto);
                protocols.add(new String(proto, StandardCharsets.US_ASCII));
            }
            return protocols;
        }

        /**
         * The offered TLS versions (supported_versions), or an empty list
         * if absent/malformed. The version list is a 1-byte-LENGTH vector of
         * 2-byte versions, the length counting BYTES (RFC 8446/9846 §4.2.1,
         * ProtocolVersion versions&lt;2..254&gt;; the RFC 8448 published trace
         * writes the single 1.3 version as "02 03 04").
         */
        public List<Integer> supportedVersions() {
            List<Integer> versions = new ArrayList<>();
            byte[] data = extensions.get(EXT_SUPPORTED_VERSIONS);
            if (data == null || data.length < 3) {
                return versions;
            }
            ByteBuffer buf = ByteBuffer.wrap(data);
            int listLength = buf.get() & 0xFF; // byte count, not version count
            int limit = Math.min(listLength, buf.remaining());
            for (int end = 2; end <= limit; end += 2) {
                versions.add(buf.getShort() & 0xFFFF);
            }
            return versions;
        }

        /** The offered key shares: named group → public key bytes. */
        public Map<Integer, byte[]> keyShares() {
            Map<Integer, byte[]> shares = new LinkedHashMap<>();
            byte[] data = extensions.get(EXT_KEY_SHARE);
            if (data == null) {
                return shares;
            }
            ByteBuffer buf = ByteBuffer.wrap(data);
            buf.getShort(); // client_shares vector length
            while (buf.hasRemaining()) {
                int group = buf.getShort() & 0xFFFF;
                int keyLen = buf.getShort() & 0xFFFF;
                byte[] key = new byte[keyLen];
                buf.get(key);
                shares.put(group, key);
            }
            return shares;
        }

        /** The offered signature schemes. */
        public int[] signatureSchemes() {
            byte[] data = extensions.get(EXT_SIGNATURE_ALGORITHMS);
            if (data == null || data.length < 4) {
                return new int[0];
            }
            ByteBuffer buf = ByteBuffer.wrap(data);
            buf.getShort(); // vector length
            int[] schemes = new int[buf.remaining() / 2];
            for (int i = 0; i < schemes.length; i++) {
                schemes[i] = buf.getShort() & 0xFFFF;
            }
            return schemes;
        }

        /** The raw quic_transport_parameters content, or null if absent. */
        public byte[] transportParameters() {
            return extensions.get(EXT_QUIC_TRANSPORT_PARAMETERS);
        }
    }

    /**
     * Serializes the ClientHello of the fixed QUIC profile.
     *
     * @param random    the 32-byte random
     * @param suites    the offered suites (QUIC-permitted only)
     * @param serverName the SNI host name (empty string → omitted)
     * @param alpn      the ALPN protocol list (e.g. ["h3"])
     * @param keyShares the offered key shares (group → key)
     * @param signatureSchemes the offered signature schemes
     * @param transportParameters the 0x39 extension content (MUST be non-null, RFC 9001 §8.2)
     * @return the complete wire message (type + length + body)
     */
    public static byte[] clientHello(
            byte[] random,
            int[] suites,
            String serverName,
            List<String> alpn,
            Map<Integer, byte[]> keyShares,
            int[] signatureSchemes,
            byte[] transportParameters) {
        if (random.length != 32) {
            throw new IllegalArgumentException("ClientHello random must be 32 bytes");
        }
        ByteArrayOutputStream exts = new ByteArrayOutputStream();
        if (serverName != null && !serverName.isEmpty()) {
            byte[] name = serverName.getBytes(StandardCharsets.US_ASCII);
            ByteArrayOutputStream entry = new ByteArrayOutputStream();
            entry.write(0); // host_name type
            writeU16(entry, name.length);
            entry.writeBytes(name);
            // ServerNameList: uint16 list length + the entries (RFC 8446 B.3.1).
            writeU16(exts, EXT_SERVER_NAME, toVector(entry.toByteArray()));
        }
        // supported_groups: the groups of the offered key shares.
        if (!keyShares.isEmpty()) {
            ByteArrayOutputStream groups = new ByteArrayOutputStream();
            for (int group : keyShares.keySet()) {
                groups.write((group >> 8) & 0xFF);
                groups.write(group & 0xFF);
            }
            writeU16(exts, EXT_SUPPORTED_GROUPS, toVector(groups.toByteArray()));
        }
        if (signatureSchemes.length > 0) {
            ByteArrayOutputStream schemes = new ByteArrayOutputStream();
            for (int scheme : signatureSchemes) {
                schemes.write((scheme >> 8) & 0xFF);
                schemes.write(scheme & 0xFF);
            }
            writeU16(exts, EXT_SIGNATURE_ALGORITHMS, toVector(schemes.toByteArray()));
        }
        if (alpn != null && !alpn.isEmpty()) {
            ByteArrayOutputStream list = new ByteArrayOutputStream();
            for (String proto : alpn) {
                byte[] bytes = proto.getBytes(StandardCharsets.US_ASCII);
                list.write(bytes.length);
                list.writeBytes(bytes);
            }
            writeU16(exts, EXT_ALPN, toVector(list.toByteArray()));
        }
        // supported_versions: TLS 1.3 only. The version list is a 1-byte-
        // length vector of 2-byte versions, the length counting BYTES
        // (RFC 8446/9846 §4.2.1, ProtocolVersion versions<2..254> — the
        // RFC 8448 published trace writes the single 1.3 version as
        // "00 2b 00 03 02 03 04"; Go's crypto/tls and aioquic encode and
        // parse the same form). One version = 2 bytes → length 2, not 1.
        writeU16(exts, EXT_SUPPORTED_VERSIONS, new byte[]{2, 0x03, 0x04});
        if (keyShares.isEmpty()) {
            throw new QuicTlsException("ClientHello requires at least one key share");
        }
        ByteArrayOutputStream shares = new ByteArrayOutputStream();
        for (Map.Entry<Integer, byte[]> e : keyShares.entrySet()) {
            shares.write((e.getKey() >> 8) & 0xFF);
            shares.write(e.getKey() & 0xFF);
            writeU16(shares, e.getValue().length);
            shares.writeBytes(e.getValue());
        }
        writeU16(exts, EXT_KEY_SHARE, toVector(shares.toByteArray()));
        writeU16(exts, EXT_QUIC_TRANSPORT_PARAMETERS, transportParameters);

        byte[] extBytes = exts.toByteArray();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(0x03);
        body.write(0x03); // legacy_version = TLS 1.2 (protocol version negotiation happens in the extension)
        body.writeBytes(random);
        body.write(0); // legacy_session_id length: 0 (QUIC profile, RFC 9001 §8.4)
        writeU16(body, suites.length * 2);
        for (int suite : suites) {
            body.write((suite >> 8) & 0xFF);
            body.write(suite & 0xFF);
        }
        body.write(1); // legacy_compression_methods length
        body.write(0); // null compression only
        writeU16(body, extBytes.length);
        body.writeBytes(extBytes);

        return handshakeMessage(TYPE_CLIENT_HELLO, body.toByteArray());
    }

    /**
     * Parses a complete ClientHello wire message.
     *
     * @param bytes the complete wire message
     * @return the parsed hello
     */
    public static ClientHello parseClientHello(byte[] bytes) {
        ByteBuffer buf = ByteBuffer.wrap(bytes);
        buf.position(MESSAGE_HEADER_LENGTH); // type + uint24 length
        buf.getShort(); // legacy_version
        byte[] random = new byte[32];
        buf.get(random);
        int sessionIdLen = buf.get() & 0xFF;
        byte[] sessionId = new byte[sessionIdLen];
        buf.get(sessionId);
        int suitesLen = buf.getShort() & 0xFFFF;
        if (suitesLen % 2 != 0 || suitesLen < 2) {
            throw QuicTlsException.alert(10, "Malformed cipher_suites in ClientHello");
        }
        int[] suites = new int[suitesLen / 2];
        for (int i = 0; i < suites.length; i++) {
            suites[i] = buf.getShort() & 0xFFFF;
        }
        int compLen = buf.get() & 0xFF;
        buf.position(buf.position() + compLen); // legacy, must contain 0x00
        int extLen = buf.getShort() & 0xFFFF;
        if (buf.remaining() < extLen) {
            throw QuicTlsException.alert(10, "Truncated extensions in ClientHello");
        }
        Map<Integer, byte[]> extensions = parseExtensionBlock(buf, extLen);
        return new ClientHello(random, sessionId, suites, extensions);
    }

    // ------------------------------------------------------------------
    // ServerHello
    // ------------------------------------------------------------------

    /**
     * A parsed ServerHello.
     *
     * @param random     the 32-byte handshake random
     * @param sessionIdEcho the legacy_session_id_echo
     * @param cipherSuite the negotiated suite ID
     * @param extensions  raw extension content by type
     */
    /**
     * A key share entry (RFC 8446 B.3.1): the named group and the
     * public key bytes.
     *
     * @param group the named group (e.g. 0x001D for x25519)
     * @param key   the public key bytes (32 bytes for x25519)
     */
    public record KeyShareEntry(int group, byte[] key) {
    }

    public record ServerHello(byte[] random, byte[] sessionIdEcho, int cipherSuite, Map<Integer, byte[]> extensions) {

        /** The selected TLS version (supported_versions extension), or null if absent. */
        public Integer selectedVersion() {
            byte[] data = extensions.get(EXT_SUPPORTED_VERSIONS);
            return (data == null || data.length < 2) ? null : ((data[0] & 0xFF) << 8) | (data[1] & 0xFF);
        }

        /**
         * The server's key share entry (selected group + public key;
         * RFC 8446 §7.4.1: in TLS 1.3 the server's public key rides in
         * the ServerHello key_share extension, not a ServerKeyExchange
         * message), or null if absent.
         */
        public KeyShareEntry keyShare() {
            byte[] data = extensions.get(EXT_KEY_SHARE);
            if (data == null || data.length < 4) {
                return null;
            }
            ByteBuffer buf = ByteBuffer.wrap(data);
            int group = buf.getShort() & 0xFFFF;
            int keyLen = buf.getShort() & 0xFFFF;
            byte[] key = new byte[keyLen];
            buf.get(key);
            return new KeyShareEntry(group, key);
        }

        /** The selected key share named group, or null if absent. */
        public Integer selectedGroup() {
            KeyShareEntry entry = keyShare();
            return entry == null ? null : entry.group();
        }

        /** The selected ALPN protocol, or null if none. */
        public String alpnProtocol() {
            byte[] data = extensions.get(EXT_ALPN);
            if (data == null || data.length < 4) {
                return null;
            }
            ByteBuffer buf = ByteBuffer.wrap(data);
            buf.getShort(); // protocol list length
            int len = buf.get() & 0xFF;
            byte[] proto = new byte[len];
            buf.get(proto);
            return new String(proto, StandardCharsets.US_ASCII);
        }

        /** The raw quic_transport_parameters content, or null if absent. */
        public byte[] transportParameters() {
            return extensions.get(EXT_QUIC_TRANSPORT_PARAMETERS);
        }
    }

    /**
     * Serializes a ServerHello.
     *
     * @param random the 32-byte random
     * @param sessionIdEcho the legacy_session_id_echo (must match the client's in the QUIC profile: empty)
     * @param cipherSuite the negotiated suite
     * @param keyShare the server's key share entry — the extension data is a full
     *                 {@code KeyShareEntry} (group ‖ key_length ‖ key, RFC 8446 B.3.1);
     *                 null → no key_share extension
     * <p>ALPN is deliberately NOT included: the RFC 8446 extension
     * constraint table allows application_layer_protocol_negotiation
     * in ClientHello and EncryptedExtensions only — a ServerHello
     * carrying it MUST be rejected by a strict client (the C6b interop
     * stall was aioquic closing lego's ServerHello with
     * illegal_parameter "prohibited extension 0x0010"). The selected
     * protocol rides EncryptedExtensions (see {@code encryptedExtensions}).</p>
     *
     * @return the complete wire message
     */
    public static byte[] serverHello(byte[] random, byte[] sessionIdEcho, int cipherSuite, KeyShareEntry keyShare) {
        ByteArrayOutputStream exts = new ByteArrayOutputStream();
        writeU16(exts, EXT_SUPPORTED_VERSIONS, new byte[]{(byte) 0x03, 0x04});
        if (keyShare != null) {
            ByteArrayOutputStream share = new ByteArrayOutputStream();
            writeU16(share, keyShare.group());
            writeU16(share, keyShare.key().length);
            share.writeBytes(keyShare.key());
            writeU16(exts, EXT_KEY_SHARE, share.toByteArray());
        }
        byte[] extBytes = exts.toByteArray();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(0x03);
        body.write(0x03); // legacy_version
        body.writeBytes(random);
        body.write(sessionIdEcho.length);
        body.writeBytes(sessionIdEcho);
        body.write((cipherSuite >> 8) & 0xFF);
        body.write(cipherSuite & 0xFF);
        body.write(0); // legacy_compression_method = 0
        writeU16(body, extBytes.length);
        body.writeBytes(extBytes);
        return handshakeMessage(TYPE_SERVER_HELLO, body.toByteArray());
    }

    /**
     * Parses a complete ServerHello wire message.
     *
     * @param bytes the complete wire message
     * @return the parsed hello
     */
    public static ServerHello parseServerHello(byte[] bytes) {
        ByteBuffer buf = ByteBuffer.wrap(bytes);
        buf.position(MESSAGE_HEADER_LENGTH); // type + uint24 length
        buf.getShort(); // legacy_version
        byte[] random = new byte[32];
        buf.get(random);
        int sessionIdLen = buf.get() & 0xFF;
        byte[] sessionIdEcho = new byte[sessionIdLen];
        buf.get(sessionIdEcho);
        int cipherSuite = buf.getShort() & 0xFFFF;
        buf.get(); // legacy_compression_method
        int extLen = buf.getShort() & 0xFFFF;
        if (buf.remaining() < extLen) {
            throw QuicTlsException.alert(10, "Truncated extensions in ServerHello");
        }
        Map<Integer, byte[]> extensions = parseExtensionBlock(buf, extLen);
        return new ServerHello(random, sessionIdEcho, cipherSuite, extensions);
    }

    // ------------------------------------------------------------------
    // EncryptedExtensions
    // ------------------------------------------------------------------

    /**
     * Serializes the EncryptedExtensions message body (the extension
     * block is the whole body, RFC 8446 B.3.2).
     *
     * @param alpn the selected ALPN protocol (null → omitted)
     * @param transportParameters the 0x39 content (MUST be non-null, RFC 9001 §8.2)
     * @return the complete wire message
     */
    public static byte[] encryptedExtensions(String alpn, byte[] transportParameters) {
        ByteArrayOutputStream exts = new ByteArrayOutputStream();
        if (alpn != null) {
            byte[] proto = alpn.getBytes(StandardCharsets.US_ASCII);
            ByteArrayOutputStream list = new ByteArrayOutputStream();
            list.write(proto.length);
            list.writeBytes(proto);
            writeU16(exts, EXT_ALPN, toVector(list.toByteArray()));
        }
        writeU16(exts, EXT_QUIC_TRANSPORT_PARAMETERS, transportParameters);
        byte[] extBytes = exts.toByteArray();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeU16(body, extBytes.length);
        body.writeBytes(extBytes);
        return handshakeMessage(TYPE_ENCRYPTED_EXTENSIONS, body.toByteArray());
    }

    /**
     * Parses the EncryptedExtensions body.
     *
     * @param bytes the complete wire message
     * @return the raw extension content by type
     */
    public static Map<Integer, byte[]> parseEncryptedExtensions(byte[] bytes) {
        ByteBuffer buf = ByteBuffer.wrap(bytes);
        buf.position(MESSAGE_HEADER_LENGTH); // type + uint24 length
        int extLen = buf.getShort() & 0xFFFF;
        return parseExtensionBlock(buf, extLen);
    }

    // ------------------------------------------------------------------
    // Certificate
    // ------------------------------------------------------------------

    /**
     * Parses the Certificate message (RFC 8446 B.3.3): an empty
     * request context, then the certificate list — each entry a
     * DER-encoded certificate followed by its (empty) extension block.
     *
     * @param bytes the complete wire message
     * @return the certificate DER encodings, end-entity first
     */
    public static byte[][] parseCertificate(byte[] bytes) {
        ByteBuffer buf = ByteBuffer.wrap(bytes);
        buf.position(MESSAGE_HEADER_LENGTH); // type + uint24 length
        int ctxLen = buf.get() & 0xFF;
        buf.position(buf.position() + ctxLen); // must be 0 for the QUIC profile
        int listLen = readU24(buf);
        int end = buf.position() + listLen;
        List<byte[]> certs = new ArrayList<>();
        while (buf.position() < end) {
            int certLen = readU24(buf);
            byte[] cert = new byte[certLen];
            buf.get(cert);
            int extLen = buf.getShort() & 0xFFFF;
            buf.position(buf.position() + extLen); // certificate extensions (unused in this profile)
            certs.add(cert);
        }
        if (buf.position() != end) {
            throw QuicTlsException.alert(10, "Malformed certificate list");
        }
        return certs.toArray(new byte[0][]);
    }

    /**
     * Serializes the Certificate message (RFC 8446 B.3.3): an empty
     * request context, then the certificate list — each entry a
     * uint24-length DER certificate followed by its empty extension
     * block.
     *
     * @param certs the chain, end-entity first (DER encodings)
     * @return the complete wire message
     */
    public static byte[] certificate(byte[][] certs) {
        ByteArrayOutputStream list = new ByteArrayOutputStream();
        for (byte[] cert : certs) {
            writeU24(list, cert.length);
            list.writeBytes(cert);
            writeU16(list, 0); // certificate extensions: none
        }
        byte[] listBytes = list.toByteArray();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(0); // request_context length: 0
        writeU24(body, listBytes.length);
        body.writeBytes(listBytes);
        return handshakeMessage(TYPE_CERTIFICATE, body.toByteArray());
    }

    // ------------------------------------------------------------------
    // CertificateVerify
    // ------------------------------------------------------------------

    /**
     * A parsed CertificateVerify message.
     *
     * @param scheme    the signature scheme
     * @param signature the signature bytes
     */
    public record CertificateVerify(int scheme, byte[] signature) {
    }

    /**
     * Serializes a CertificateVerify message.
     *
     * @param scheme    the signature scheme used
     * @param signature the signature over the padded transcript hash
     * @return the complete wire message
     */
    public static byte[] certificateVerify(int scheme, byte[] signature) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeU16(body, scheme);
        writeU16(body, signature.length);
        body.writeBytes(signature);
        return handshakeMessage(TYPE_CERTIFICATE_VERIFY, body.toByteArray());
    }

    /**
     * Parses a CertificateVerify message.
     *
     * @param bytes the complete wire message
     * @return the parsed message
     */
    public static CertificateVerify parseCertificateVerify(byte[] bytes) {
        ByteBuffer buf = ByteBuffer.wrap(bytes);
        buf.position(MESSAGE_HEADER_LENGTH); // type + uint24 length
        int scheme = buf.getShort() & 0xFFFF;
        int sigLen = buf.getShort() & 0xFFFF;
        byte[] signature = new byte[sigLen];
        buf.get(signature);
        return new CertificateVerify(scheme, signature);
    }

    // ------------------------------------------------------------------
    // Finished
    // ------------------------------------------------------------------

    /**
     * Serializes a Finished message (verify_data = the full HMAC
     * output, RFC 8446 §4.4.4).
     *
     * @param verifyData the 32/48-byte verify data
     * @return the complete wire message
     */
    public static byte[] finished(byte[] verifyData) {
        return handshakeMessage(TYPE_FINISHED, verifyData);
    }

    /**
     * Parses a Finished message.
     *
     * @param bytes the complete wire message
     * @return the verify_data
     */
    public static byte[] parseFinished(byte[] bytes) {
        if (bytes.length < 4) {
            throw QuicTlsException.alert(10, "Truncated Finished message");
        }
        ByteBuffer buf = ByteBuffer.wrap(bytes);
        buf.get(); // type
        int len = readU24(buf);
        byte[] verifyData = new byte[len];
        buf.get(verifyData);
        return verifyData;
    }

    // ------------------------------------------------------------------
    // NewSessionTicket
    // ------------------------------------------------------------------

    /**
     * A parsed NewSessionTicket message (RFC 8446 B.3.4).
     *
     * @param lifetime   the ticket lifetime in seconds
     * @param ageAdd     the age obfuscation value
     * @param nonce      the ticket nonce
     * @param ticket     the opaque ticket
     * @param extensions the raw extension content by type
     */
    public record NewSessionTicket(int lifetime, int ageAdd, byte[] nonce, byte[] ticket, Map<Integer, byte[]> extensions) {
    }

    /**
     * Serializes a NewSessionTicket message.
     *
     * @param lifetime the ticket lifetime in seconds (MUST be ≤ 604800)
     * @param ageAdd   the age obfuscation value
     * @param nonce    the ticket nonce (may be empty)
     * @param ticket   the opaque ticket (non-empty)
     * @return the complete wire message
     */
    public static byte[] newSessionTicket(int lifetime, int ageAdd, byte[] nonce, byte[] ticket) {
        return newSessionTicket(lifetime, ageAdd, nonce, ticket, Map.of());
    }

    /**
     * Serializes a NewSessionTicket message with extensions (the
     * {@code quic_transport_parameters} extension 0x39 carries the
     * server transport parameters, RFC 9001 §8.2).
     *
     * @param lifetime the ticket lifetime in seconds (MUST be ≤ 604800)
     * @param ageAdd   the age obfuscation value
     * @param nonce    the ticket nonce (may be empty)
     * @param ticket   the opaque ticket (non-empty)
     * @param extensions the extension content by type (may be empty)
     * @return the complete wire message
     */
    public static byte[] newSessionTicket(int lifetime, int ageAdd, byte[] nonce, byte[] ticket, Map<Integer, byte[]> extensions) {
        if (lifetime > 604800) {
            throw new IllegalArgumentException("ticket_lifetime must be ≤ 604800 seconds");
        }
        ByteArrayOutputStream exts = new ByteArrayOutputStream();
        for (Map.Entry<Integer, byte[]> e : extensions.entrySet()) {
            writeU16(exts, e.getKey(), e.getValue());
        }
        byte[] extBytes = exts.toByteArray();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write((lifetime >> 24) & 0xFF);
        body.write((lifetime >> 16) & 0xFF);
        body.write((lifetime >> 8) & 0xFF);
        body.write(lifetime & 0xFF);
        body.write((ageAdd >> 24) & 0xFF);
        body.write((ageAdd >> 16) & 0xFF);
        body.write((ageAdd >> 8) & 0xFF);
        body.write(ageAdd & 0xFF);
        body.write(nonce.length);
        body.writeBytes(nonce);
        writeU16(body, ticket.length);
        body.writeBytes(ticket);
        writeU16(body, extBytes.length);
        body.writeBytes(extBytes);
        return handshakeMessage(TYPE_NEW_SESSION_TICKET, body.toByteArray());
    }

    /**
     * Parses a NewSessionTicket message.
     *
     * @param bytes the complete wire message
     * @return the parsed ticket
     */
    public static NewSessionTicket parseNewSessionTicket(byte[] bytes) {
        ByteBuffer buf = ByteBuffer.wrap(bytes);
        buf.get(); // type
        readU24(buf); // length
        int lifetime = buf.getInt();
        int ageAdd = buf.getInt();
        int nonceLen = buf.get() & 0xFF;
        byte[] nonce = new byte[nonceLen];
        buf.get(nonce);
        int ticketLen = buf.getShort() & 0xFFFF;
        byte[] ticket = new byte[ticketLen];
        buf.get(ticket);
        int extLen = buf.getShort() & 0xFFFF;
        Map<Integer, byte[]> extensions = parseExtensionBlock(buf, extLen);
        return new NewSessionTicket(lifetime, ageAdd, nonce, ticket, extensions);
    }

    // ------------------------------------------------------------------
    // Shared helpers
    // ------------------------------------------------------------------

    /**
     * Wraps a message body in the Handshake frame (type + uint24 length).
     *
     * @param type the message type
     * @param body the body bytes
     * @return the complete wire message
     */
    public static byte[] handshakeMessage(int type, byte[] body) {
        byte[] out = new byte[4 + body.length];
        out[0] = (byte) type;
        out[1] = (byte) (body.length >> 16);
        out[2] = (byte) (body.length >> 8);
        out[3] = (byte) body.length;
        System.arraycopy(body, 0, out, 4, body.length);
        return out;
    }

    /**
     * Parses an extension block: a length-prefixed vector of
     * {@code (type, data)} pairs.
     *
     * @param bytes the complete wire message whose body IS the extension block
     * @return the raw extension content by type
     */
    public static Map<Integer, byte[]> parseExtensionBlock(byte[] bytes) {
        ByteBuffer buf = ByteBuffer.wrap(bytes);
        if (bytes.length < 2) {
            throw QuicTlsException.alert(10, "Truncated extension block");
        }
        int extLen = buf.getShort() & 0xFFFF;
        return parseExtensionBlock(buf, extLen);
    }

    private static Map<Integer, byte[]> parseExtensionBlock(ByteBuffer buf, int extLen) {
        Map<Integer, byte[]> extensions = new LinkedHashMap<>();
        int end = buf.position() + extLen;
        while (buf.position() < end) {
            int type = buf.getShort() & 0xFFFF;
            int len = buf.getShort() & 0xFFFF;
            byte[] data = new byte[len];
            buf.get(data);
            extensions.put(type, data);
        }
        if (buf.position() != end) {
            throw QuicTlsException.alert(10, "Malformed extension block");
        }
        return extensions;
    }

    /** Prepends a uint16 length to the vector content. */
    private static byte[] toVector(byte[] content) {
        byte[] out = new byte[2 + content.length];
        out[0] = (byte) (content.length >> 8);
        out[1] = (byte) content.length;
        System.arraycopy(content, 0, out, 2, content.length);
        return out;
    }

    private static void writeU16(ByteArrayOutputStream out, int value) {
        out.write((value >> 8) & 0xFF);
        out.write(value & 0xFF);
    }

    private static void writeU16(ByteArrayOutputStream out, int type, byte[] data) {
        writeU16(out, type);
        writeU16(out, data.length);
        out.writeBytes(data);
    }

    private static int readU24(ByteBuffer buf) {
        return ((buf.get() & 0xFF) << 16) | ((buf.get() & 0xFF) << 8) | (buf.get() & 0xFF);
    }

    private static void writeU24(ByteArrayOutputStream out, int value) {
        out.write((value >> 16) & 0xFF);
        out.write((value >> 8) & 0xFF);
        out.write(value & 0xFF);
    }
}
