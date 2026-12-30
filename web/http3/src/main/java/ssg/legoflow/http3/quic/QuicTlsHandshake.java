package ssg.legoflow.http3.quic;

import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.List;

/**
 * The self-contained TLS 1.3 handshake driver of the QUIC profile
 * (RFC 8446, RFC 9001 §8) — the 1-RTT-only, no-PSK, no-renegotiation
 * exchange that rides the CRYPTO stream.
 *
 * <p>This replaces the JDK-{@code SSLEngine} wrapper for the QUIC
 * path: QUIC TLS has no record layer and the per-packet AEAD keys of
 * RFC 9001 §5.1 must be exported at each phase transition, which the
 * {@code SSLEngine} API does not expose. Every key is derived here
 * from the running transcript via {@link QuicKeySchedule}, so the
 * handshake is fully observable and test-pinnable.</p>
 *
 * <p>Wire discipline (Protocol Fix Discipline): the serializers of
 * {@link QuicTls13Messages} produce the exact CRYPTO-stream bytes;
 * the key-schedule order (which Derive-Secret at which transcript
 * state) follows RFC 8446 §7.1 and is pinned by the in-memory
 * client↔server handshake tests and the RFC 8448 vectors. TLS alerts
 * do not ride the CRYPTO stream in the QUIC profile — failures throw
 * {@link QuicTlsException} carrying the alert code, which the
 * connection layer maps to a CRYPTO_ERROR CONNECTION_CLOSE
 * (RFC 9001 §4.8).</p>
 *
 * <p>Both roles expose the same surface: {@link #accept} feeds the
 * peer's CRYPTO-stream bytes and returns the bytes this endpoint
 * must send back (protected with the keys reported by
 * {@link #sendKeys}/{@link #receiveKeys} for the phase in question).
 * The INITIAL-phase keys are not reported here — they depend on the
 * client's Destination CID and are derived by the transport layer
 * via {@link QuicKeySchedule#clientInitialSecret} (RFC 9001 §5.2);
 * the ServerHello flight rides them.</p>
 *
 * @since 0.1.0
 */
public final class QuicTlsHandshake {

    /** The endpoint role in the handshake. */
    public enum Role { CLIENT, SERVER }

    /** The phase of the handshake. */
    public enum Phase { IN_PROGRESS, ESTABLISHED }

    /** The packet-protection key phase (RFC 9001 §5). */
    public enum SecurityPhase { INITIAL, HANDSHAKE, ONE_RTT }

    /** The per-phase, per-direction packet-protection keys. */
    public record TrafficKeys(QuicAead.Algorithm aead, byte[] key, byte[] iv, byte[] hp) {
    }

    private final Role role;
    private final QuicSettings settings;
    private final QuicTls13CryptoStream crypto = new QuicTls13CryptoStream();
    private final KeyPair ecdhe;
    private final SecureRandom random = new SecureRandom();

    private QuicTls13Cipher suite;
    private QuicTls13Transcript transcript;
    private byte[] transcriptH0;

    private byte[] clientHelloWire;   // built (client) or received (server)
    private byte[] serverHelloWire;   // received (client) or built (server)
    private byte[] serverPostFlight;  // server: EE‖Certificate‖CertificateVerify‖Finished
    private int[] clientSignatureSchemes;
    private byte[][] peerCertificates; // client: the server's chain, DER

    private X509Certificate[] chain;   // server
    private PrivateKey key;            // server
    private QuicTls13Trust trust;      // client
    private String serverName;         // client

    private String alpn;
    private QuicTransportParameters.Decoded peerTransport;
    private byte[] serverTransportRaw; // our server parameters (server), for the ticket
    private Phase phase = Phase.IN_PROGRESS;
    private boolean clientFinishedSent;
    private boolean clientFinishedVerified;

    private TrafficKeys sendHandshake, recvHandshake, sendOneRtt, recvOneRtt;
    private Output pendingOutput;

    /**
     * Bytes this endpoint produced during one {@code accept} call,
     * tagged with the encryption level they ride: the client's Finished
     * rides the HANDSHAKE flow in a Handshake packet (RFC 9001 §8.2),
     * the server's NewSessionTicket the 1-RTT flow. The CRYPTO offset
     * is per flow — the first bytes this endpoint sends at that level
     * start at offset 0 (RFC 9001 §4).
     */
    public record Output(SecurityPhase phase, byte[] data) {
    }
    private int[] offeredSuites;          // client
    private int[] prefer;                  // server: the selection preference order
    private X509Certificate leafCert;      // client: the server's end-entity cert
    private boolean ticketEnabled;         // server
    private boolean ticketSent;

    // ------------------------------------------------------------------
    // Factories
    // ------------------------------------------------------------------

    /**
     * The client endpoint: builds the ClientHello flight eagerly.
     *
     * @param serverName the SNI host name (null → no SNI extension)
     * @param alpn       the ALPN protocol list (e.g. {@code ["h3"]})
     * @param settings   the local QUIC settings for the transport parameters
     * @param initialScid the client's initial source CID
     * @param trust      the server-certificate validation policy
     * @return the client endpoint
     */
    public static QuicTlsHandshake client(String serverName, List<String> alpn,
            QuicSettings settings, byte[] initialScid, QuicTls13Trust trust) {
        return client(serverName, alpn, settings, initialScid, trust,
                QuicTls13Cipher.AES_128_GCM_SHA256.id,
                QuicTls13Cipher.CHACHA20_POLY1305_SHA256.id,
                QuicTls13Cipher.AES_256_GCM_SHA384.id);
    }

    /**
     * The client endpoint with an explicit offered/preferred suite
     * list; an empty list offers the default preference order (the
     * RFC 8448 Section 3 trace order: AES-128-GCM, ChaCha20-Poly1305,
     * AES-256-GCM).
     *
     * @param suites the QUIC-permitted suite IDs in preference order
     */
    public static QuicTlsHandshake client(String serverName, List<String> alpn,
            QuicSettings settings, byte[] initialScid, QuicTls13Trust trust, int... suites) {
        QuicTlsHandshake h = new QuicTlsHandshake(Role.CLIENT, settings);
        h.trust = trust;
        h.serverName = serverName;
        byte[] random = new byte[32];
        h.random.nextBytes(random);
        int[] schemes = { QuicTls13Messages.SCHEME_ECDSA_SECP256R1_SHA256,
                QuicTls13Messages.SCHEME_ECDSA_SECP384R1_SHA384,
                QuicTls13Messages.SCHEME_RSA_PSS_RSAE_SHA256 };
        byte[] tp = QuicTransportParameters.encode(settings, false, null, initialScid, null);
        int[] offered = (suites == null || suites.length == 0) ? defaultPreference() : suites;
        h.offeredSuites = offered;
        h.clientHelloWire = QuicTls13Messages.clientHello(
                random, offered, serverName, alpn,
                java.util.Map.of(QuicTls13Ecdhe.GROUP_X25519, QuicTls13Ecdhe.publicKey(h.ecdhe)),
                schemes, tp);
        return h;
    }

    /**
     * The server endpoint.
     *
     * @param settings the local QUIC settings for the transport parameters
     * @param initialScid the server's initial source CID
     * @param originalDcid the client's initial destination CID (MUST be included, RFC 9000 §4.2.1)
     * @param chain the certificate chain to present, end-entity first
     * @param key the private key of the end-entity certificate
     * @return the server endpoint
     */
    public static QuicTlsHandshake server(QuicSettings settings, byte[] initialScid, byte[] originalDcid,
            X509Certificate[] chain, PrivateKey key) {
        return server(settings, initialScid, originalDcid, chain, key, false, defaultPreference());
    }

    /**
     * The server endpoint with an explicit preference order: the
     * first of these the client offered is selected.
     */
    public static QuicTlsHandshake server(QuicSettings settings, byte[] initialScid, byte[] originalDcid,
            X509Certificate[] chain, PrivateKey key, int[] prefer) {
        return server(settings, initialScid, originalDcid, chain, key, false, prefer);
    }

    private static int[] defaultPreference() {
        return new int[]{ QuicTls13Cipher.AES_128_GCM_SHA256.id,
                QuicTls13Cipher.CHACHA20_POLY1305_SHA256.id,
                QuicTls13Cipher.AES_256_GCM_SHA384.id };
    }

    /**
     * The server endpoint, with post-handshake NewSessionTicket.
     *
     * @param sendTicket whether to send one NewSessionTicket (with the
     *                   server transport parameters, RFC 9001 §8.2)
     *                   after the client's Finished verifies
     */
    public static QuicTlsHandshake server(QuicSettings settings, byte[] initialScid, byte[] originalDcid,
            X509Certificate[] chain, PrivateKey key, boolean sendTicket) {
        return server(settings, initialScid, originalDcid, chain, key, sendTicket, defaultPreference());
    }

    public static QuicTlsHandshake server(QuicSettings settings, byte[] initialScid, byte[] originalDcid,
            X509Certificate[] chain, PrivateKey key, boolean sendTicket, int[] prefer) {
        QuicTlsHandshake h = new QuicTlsHandshake(Role.SERVER, settings);
        h.chain = chain;
        h.key = key;
        h.ticketEnabled = sendTicket;
        h.prefer = (prefer == null || prefer.length == 0) ? defaultPreference() : prefer;
        h.serverTransportRaw = QuicTransportParameters.encode(settings, true, originalDcid, initialScid, null);
        return h;
    }

    private QuicTlsHandshake(Role role, QuicSettings settings) {
        this.role = role;
        this.settings = settings;
        this.ecdhe = QuicTls13Ecdhe.generateKeyPair();
    }

    // ------------------------------------------------------------------
    // Key derivation
    // ------------------------------------------------------------------

    /** Derives the per-direction packet-protection keys from a traffic secret. */
    private TrafficKeys trafficKeys(byte[] secret) {
        QuicKeySchedule.QuicTlsKeys k = QuicKeySchedule.deriveAeadKeys(secret, suite.keyLen, suite.hashAlgorithm);
        return new TrafficKeys(suite.aead(), k.key(), k.iv(), k.hp());
    }

    /**
     * The handshake-phase key schedule (RFC 8446 §7.1, RFC 9001 §5.1):
     * early → derived → handshake secret → c/s hs traffic secrets →
     * AEAD keys. Runs once per endpoint when the handshake secret
     * becomes computable (client: after the ServerHello; server:
     * after the ClientHello).
     */
    private void deriveHandshakeKeys(byte[] sharedSecret) {
        byte[] hAfterHellos = transcript.hash();
        byte[] early = QuicKeySchedule.earlySecret(suite);
        // RFC 8446 7.1: the "derived" expansion after the early secret
        // takes the EMPTY transcript (h(0)) as context — NOT the
        // post-ServerHello transcript (that context is for the
        // "c/s hs traffic" expansions below). Pinned against the spec
        // diagram, the aioquic reference (hash_empty_value), and the
        // live interop capture: with hAfterHellos here, every
        // handshake-level key diverged from the peer's and the
        // peer's Handshake packets failed AEAD.
        byte[] derived = QuicKeySchedule.derivedSecret(early, transcriptH0, suite);
        byte[] handshakeSecret = QuicKeySchedule.handshakeSecret(derived, sharedSecret, suite);
        // Both roles keep BOTH traffic secrets: each is the BaseKey of
        // the corresponding side's Finished (RFC 8446 §4.4.2), so the
        // peer's Finished is verified with the peer's secret.
        clientHsTraffic = QuicKeySchedule.handshakeTrafficSecret(handshakeSecret, true, hAfterHellos, suite);
        serverHsTraffic = QuicKeySchedule.handshakeTrafficSecret(handshakeSecret, false, hAfterHellos, suite);
        if (role == Role.CLIENT) {
            sendHandshake = trafficKeys(clientHsTraffic);
            recvHandshake = trafficKeys(serverHsTraffic);
        } else {
            sendHandshake = trafficKeys(serverHsTraffic);
            recvHandshake = trafficKeys(clientHsTraffic);
        }
        this.handshakeSecret = handshakeSecret;
    }

    private byte[] handshakeSecret;
    private byte[] clientHsTraffic;
    private byte[] serverHsTraffic;

    /**
     * The 1-RTT key schedule (RFC 8446 §7.1): master secret → c/s
     * application traffic secrets 0 → AEAD keys. The transcript
     * context is {@code ClientHello..server Finished} for BOTH
     * secrets: the client runs this right after the server's Finished
     * enters the transcript; the server runs it right after building
     * its own Finished (it cannot wait for the client's, which would
     * be the wrong transcript state).
     */
    private void deriveOneRttKeys() {
        byte[] hAfterServerFinished = transcript.hash();
        byte[] master = QuicKeySchedule.masterSecret(handshakeSecret, transcriptH0, suite);
        byte[] clientApp = QuicKeySchedule.applicationTrafficSecret(master, true, hAfterServerFinished, suite);
        byte[] serverApp = QuicKeySchedule.applicationTrafficSecret(master, false, hAfterServerFinished, suite);
        if (role == Role.CLIENT) {
            sendOneRtt = trafficKeys(clientApp);
            recvOneRtt = trafficKeys(serverApp);
        } else {
            sendOneRtt = trafficKeys(serverApp);
            recvOneRtt = trafficKeys(clientApp);
        }
    }

    // ------------------------------------------------------------------
    // Public surface
    // ------------------------------------------------------------------

    /** The endpoint role. */
    public Role role() {
        return role;
    }

    /** The handshake phase. */
    public Phase phase() {
        return phase;
    }

    /** The negotiated cipher suite, or null before it is set. */
    public QuicTls13Cipher cipherSuite() {
        return suite;
    }

    /** The negotiated ALPN protocol, or null before it is set. */
    public String alpnProtocol() {
        return alpn;
    }

    /** The peer's transport parameters (after the EncryptedExtensions). */
    public QuicTransportParameters.Decoded peerTransportParameters() {
        return peerTransport;
    }

    /** The client's ClientHello flight (the CRYPTO payload of the first Initial). */
    public byte[] clientHelloFlight() {
        requireClient();
        return clientHelloWire;
    }

    /** The server's ServerHello flight (rides the INITIAL keys). */
    public byte[] serverHelloFlight() {
        requireServer();
        return serverHelloWire;
    }

    /** The server's post-ServerHello flight: EE‖Certificate‖CertificateVerify‖Finished (rides the HANDSHAKE keys). */
    public byte[] serverPostFlight() {
        requireServer();
        if (serverPostFlight == null) {
            throw new IllegalStateException("Server flight not built yet (awaiting the ClientHello)");
        }
        return serverPostFlight;
    }

    /** The per-direction send keys for a security phase (null until derived). */
    public TrafficKeys sendKeys(SecurityPhase p) {
        return switch (p) {
            case HANDSHAKE -> sendHandshake;
            case ONE_RTT -> sendOneRtt;
            case INITIAL -> null; // derived by the transport layer from the DCID (RFC 9001 §5.2)
        };
    }

    /** The per-direction receive keys for a security phase (null until derived). */
    public TrafficKeys receiveKeys(SecurityPhase p) {
        return switch (p) {
            case HANDSHAKE -> recvHandshake;
            case ONE_RTT -> recvOneRtt;
            case INITIAL -> null;
        };
    }

    private void requireClient() {
        if (role != Role.CLIENT) {
            throw new IllegalStateException("client-only operation on a server endpoint");
        }
    }

    private void requireServer() {
        if (role != Role.SERVER) {
            throw new IllegalStateException("server-only operation on a client endpoint");
        }
    }

    // ------------------------------------------------------------------
    // accept: peer CRYPTO-stream bytes in, our bytes out
    // ------------------------------------------------------------------

    /**
     * Feeds the peer's CRYPTO-frame bytes into the flow of the given
     * encryption level (RFC 9001 §4: per-level flows, per-level
     * offsets — the server's post-ServerHello flight arrives in the
     * HANDSHAKE flow at offset 0) and returns the bytes this endpoint
     * produced in response (null when it produced none), tagged with
     * the level they ride.
     *
     * @param phase  the encryption level of the CRYPTO frame
     * @param offset the flow offset of the first byte
     * @param data   the CRYPTO frame bytes
     * @return the bytes to send, tagged with their level (or null)
     */
    public Output accept(SecurityPhase phase, long offset, byte[] data) {
        if (data != null && data.length > 0) {
            crypto.feed(phase.ordinal(), offset, data);
            for (byte[] wire : crypto.nextMessages()) {
                handle(wire);
            }
        }
        Output out = pendingOutput;
        pendingOutput = null;
        return out;
    }

    /** Dispatches one complete handshake message. */
    private void handle(byte[] wire) {
        switch (wire[0] & 0xFF) {
            case QuicTls13Messages.TYPE_CLIENT_HELLO -> onClientHello(wire);
            case QuicTls13Messages.TYPE_SERVER_HELLO -> onServerHello(wire);
            case QuicTls13Messages.TYPE_ENCRYPTED_EXTENSIONS -> onEncryptedExtensions(wire);
            case QuicTls13Messages.TYPE_CERTIFICATE -> onCertificate(wire);
            case QuicTls13Messages.TYPE_CERTIFICATE_VERIFY -> onCertificateVerify(wire);
            case QuicTls13Messages.TYPE_FINISHED -> onFinished(wire);
            case QuicTls13Messages.TYPE_NEW_SESSION_TICKET -> onNewSessionTicket(wire);
            default -> throw QuicTlsException.alert(
                    10, "Unexpected handshake message type 0x" + Integer.toHexString(wire[0] & 0xFF));
        }
    }

    // ------------------------------------------------------------------
    // Client-side message handlers
    // ------------------------------------------------------------------

    /**
     * ServerHello: validates the QUIC-profile constraints, computes
     * the ECDHE shared secret, and runs the handshake key schedule
     * (the transcript context is the hash after the ServerHello,
     * RFC 8446 §7.1).
     */
    private void onServerHello(byte[] wire) {
        requireClient();
        if (suite != null) {
            throw QuicTlsException.alert(80, "Duplicate ServerHello");
        }
        QuicTls13Messages.ServerHello sh = QuicTls13Messages.parseServerHello(wire);
        if (sh.sessionIdEcho().length != 0) {
            throw QuicTlsException.alert(40, "QUIC profile forbids a non-empty legacy_session_id_echo");
        }
        boolean offered = false;
        for (int s : offeredSuites) {
            if (s == sh.cipherSuite()) {
                offered = true;
                break;
            }
        }
        if (!offered) {
            throw QuicTlsException.alert(40, "Server selected an unoffered cipher suite: 0x"
                    + Integer.toHexString(sh.cipherSuite()));
        }
        Integer version = sh.selectedVersion();
        if (version == null || version != QuicTls13Messages.TLS13_VERSION) {
            throw QuicTlsException.alert(40, "Server did not select TLS 1.3");
        }
        QuicTls13Messages.KeyShareEntry ks = sh.keyShare();
        if (ks == null || ks.group() != QuicTls13Ecdhe.GROUP_X25519) {
            throw QuicTlsException.alert(40, "Server selected key share group 0x"
                    + (ks == null ? "none" : Integer.toHexString(ks.group())) + "; a new client key share is required");
        }
        this.suite = QuicTls13Cipher.fromId(sh.cipherSuite());
        this.serverHelloWire = wire;
        transcript = QuicTls13Transcript.fresh(suite.hashAlgorithm);
        transcriptH0 = transcript.hash(); // h(0) = H(EMPTY)
        transcript.updateMessage(clientHelloWire);
        transcript.updateMessage(wire);
        deriveHandshakeKeys(QuicTls13Ecdhe.sharedSecret(ecdhe, ks.key()));
    }

    /** EncryptedExtensions: the authoritative ALPN + transport parameters (RFC 9001 §8.2). */
    private void onEncryptedExtensions(byte[] wire) {
        requireClient();
        if (suite == null) {
            throw QuicTlsException.alert(80, "EncryptedExtensions before ServerHello");
        }
        java.util.Map<Integer, byte[]> exts = QuicTls13Messages.parseEncryptedExtensions(wire);
        byte[] tpRaw = exts.get(QuicTls13Messages.EXT_QUIC_TRANSPORT_PARAMETERS);
        if (tpRaw == null) {
            throw QuicTlsException.alert(118, "Missing quic_transport_parameters in EncryptedExtensions (RFC 9001 §8.2)");
        }
        String proto = selectedAlpn(exts);
        if (proto == null) {
            throw QuicTlsException.alert(120, "Server selected no ALPN protocol");
        }
        this.peerTransport = QuicTransportParameters.decode(tpRaw);
        this.alpn = proto;
        transcript.updateMessage(wire);
    }

    /** The server's certificate chain: validated against the trust policy + host name. */
    private void onCertificate(byte[] wire) {
        requireClient();
        if (suite == null) {
            throw QuicTlsException.alert(80, "Certificate before ServerHello");
        }
        byte[][] der = QuicTls13Messages.parseCertificate(wire);
        try {
            java.security.cert.CertificateFactory factory = java.security.cert.CertificateFactory.getInstance("X.509");
            leafCert = (X509Certificate) factory.generateCertificate(
                    new java.io.ByteArrayInputStream(der[0]));
        } catch (Exception e) {
            throw QuicTlsException.alert(42, "Malformed end-entity certificate", e);
        }
        trust.verifyChain(der, serverName);
        transcript.updateMessage(wire);
    }

    /** CertificateVerify: the signature over the padded transcript hash (RFC 8446 §4.4.3). */
    private void onCertificateVerify(byte[] wire) {
        requireClient();
        if (leafCert == null) {
            throw QuicTlsException.alert(80, "CertificateVerify before Certificate");
        }
        QuicTls13Messages.CertificateVerify cv = QuicTls13Messages.parseCertificateVerify(wire);
        QuicTls13Signature.verify(leafCert.getPublicKey(), cv.scheme(), false, transcript.hash(), cv.signature());
        transcript.updateMessage(wire);
    }

    /**
     * The server's Finished: verifies the verify_data against the
     * running transcript (RFC 8446 §4.4.4), then derives the 1-RTT
     * keys at exactly this transcript state and sends the client's
     * Finished.
     */
    private void onPeerFinished(byte[] wire) {
        // The BaseKey of the finished key is the PEER's handshake
        // traffic secret (RFC 8446 §4.4.2 table): the server's
        // Finished MACs with s hs traffic, the client's with c hs.
        byte[] peerBaseKey = (role == Role.CLIENT) ? serverHsTraffic : clientHsTraffic;
        byte[] vd = QuicTls13Messages.parseFinished(wire);
        byte[] expected = QuicKeySchedule.verifyData(
                QuicKeySchedule.finishedKey(peerBaseKey, suite), transcript.hash(), suite);
        if (!java.security.MessageDigest.isEqual(vd, expected)) {
            throw QuicTlsException.alert(51, "Peer Finished verify_data mismatch (decrypt_error)");
        }
        transcript.updateMessage(wire); // the peer's Finished enters the transcript
        if (role == Role.CLIENT) {
            // context now = ClientHello..server Finished: derive the
            // 1-RTT keys, then MAC the client's Finished with its OWN
            // traffic secret over the same state.
            deriveOneRttKeys();
            byte[] myFinished = QuicTls13Messages.finished(QuicKeySchedule.verifyData(
                    QuicKeySchedule.finishedKey(clientHsTraffic, suite), transcript.hash(), suite));
            transcript.updateMessage(myFinished);
            appendOutput(SecurityPhase.HANDSHAKE, myFinished);
        }
        phase = Phase.ESTABLISHED;
    }

    /** NewSessionTicket (1-RTT only): parsed and the embedded transport parameters validated. */
    private void onNewSessionTicket(byte[] wire) {
        requireClient();
        if (phase != Phase.ESTABLISHED) {
            throw QuicTlsException.alert(80, "NewSessionTicket before the handshake completed");
        }
        QuicTls13Messages.NewSessionTicket t = QuicTls13Messages.parseNewSessionTicket(wire);
        byte[] tpRaw = t.extensions().get(QuicTls13Messages.EXT_QUIC_TRANSPORT_PARAMETERS);
        if (tpRaw != null) {
            // RFC 9001 §8.2: validated the same way as the EncryptedExtensions ones.
            QuicTransportParameters.decode(tpRaw);
        }
    }

    // ------------------------------------------------------------------
    // Server-side message handlers
    // ------------------------------------------------------------------

    /**
     * ClientHello: validates the QUIC-profile constraints, selects
     * the cipher suite / ALPN / signature scheme, runs the handshake
     * key schedule (transcript context after the ServerHello), and
     * builds the complete server flight.
     */
    private void onClientHello(byte[] wire) {
        requireServer();
        if (suite != null) {
            throw QuicTlsException.alert(80, "Duplicate ClientHello");
        }
        QuicTls13Messages.ClientHello ch = QuicTls13Messages.parseClientHello(wire);
        if (ch.sessionId().length != 0) {
            throw QuicTlsException.alert(40, "QUIC profile forbids a non-empty legacy_session_id");
        }
        byte[] tpRaw = ch.transportParameters();
        if (tpRaw == null) {
            throw QuicTlsException.alert(118, "Missing quic_transport_parameters in ClientHello (RFC 9001 §8.2)");
        }
        QuicTransportParameters.Decoded tp = QuicTransportParameters.decode(tpRaw);
        QuicTransportParameters.Decoded.checkNotServerOnly(tp);
        if (!ch.supportedVersions().contains(QuicTls13Messages.TLS13_VERSION)) {
            throw QuicTlsException.alert(40, "Client did not offer TLS 1.3");
        }
        // suite selection: the first of our preference order the client offered
        int[] clientSuites = ch.cipherSuites();
        outer:
        for (int id : prefer) {
            for (int cs : clientSuites) {
                if (cs == id) {
                    this.suite = QuicTls13Cipher.fromId(id);
                    break outer;
                }
            }
        }
        if (suite == null) {
            throw QuicTlsException.alert(40, "No common cipher suite");
        }
        byte[] x25519 = ch.keyShares().get(QuicTls13Ecdhe.GROUP_X25519);
        if (x25519 == null) {
            throw QuicTlsException.alert(40, "Client offered no x25519 key share");
        }
        List<String> offered = ch.alpnProtocols();
        this.alpn = offered.contains("h3") ? "h3"
                : offered.stream().filter(p -> p.startsWith("h3")).findFirst().orElse(null);
        if (alpn == null) {
            throw QuicTlsException.alert(120, "Client offered no h3 ALPN protocol");
        }
        this.clientSignatureSchemes = ch.signatureSchemes();
        this.peerTransport = tp;
        this.clientHelloWire = wire;

        transcript = QuicTls13Transcript.fresh(suite.hashAlgorithm);
        transcriptH0 = transcript.hash();
        transcript.updateMessage(wire);

        // ServerHello (rides the INITIAL keys)
        byte[] shRandom = new byte[32];
        random.nextBytes(shRandom);
        // ALPN is NOT here: RFC 8446 allows it in EncryptedExtensions only
        // (emitted below with the transport parameters), never in the
        // ServerHello — strict clients reject the ServerHello if it appears.
        serverHelloWire = QuicTls13Messages.serverHello(
                shRandom, new byte[0], suite.id,
                new QuicTls13Messages.KeyShareEntry(QuicTls13Ecdhe.GROUP_X25519,
                        QuicTls13Ecdhe.publicKey(ecdhe)));
        transcript.updateMessage(serverHelloWire);
        deriveHandshakeKeys(QuicTls13Ecdhe.sharedSecret(ecdhe, x25519));

        // Post-ServerHello flight (rides the HANDSHAKE keys)
        byte[] ee = QuicTls13Messages.encryptedExtensions(alpn, serverTransportRaw);
        transcript.updateMessage(ee);
        byte[][] certDer = new byte[chain.length][];
        try {
            for (int i = 0; i < chain.length; i++) {
                certDer[i] = chain[i].getEncoded();
            }
        } catch (java.security.cert.CertificateEncodingException e) {
            throw QuicTlsException.alert(42, "Certificate encoding failed", e);
        }
        byte[] cert = QuicTls13Messages.certificate(certDer);
        transcript.updateMessage(cert);
        int scheme = QuicTls13Signature.selectScheme(key, clientSignatureSchemes);
        if (scheme == 0) {
            throw QuicTlsException.alert(40, "No common signature scheme");
        }
        byte[] cv = QuicTls13Messages.certificateVerify(
                scheme, QuicTls13Signature.sign(key, scheme, false, transcript.hash()));
        transcript.updateMessage(cv);
        byte[] fin = QuicTls13Messages.finished(QuicKeySchedule.verifyData(
                QuicKeySchedule.finishedKey(serverHsTraffic, suite), transcript.hash(), suite));
        transcript.updateMessage(fin);
        // The 1-RTT keys derive from ClientHello..server Finished —
        // exactly the current transcript state (RFC 8446 §7.1).
        deriveOneRttKeys();
        serverPostFlight = concat(ee, cert, cv, fin);
    }

    /**
     * Finished dispatch by role. The client receives the server's
     * Finished (handshake phase); the server receives the client's
     * (same message type, one per connection).
     */
    private void onFinished(byte[] wire) {
        if (role == Role.CLIENT) {
            if (clientFinishedSent) {
                throw QuicTlsException.alert(80, "Duplicate Finished");
            }
            clientFinishedSent = true;
            onPeerFinished(wire);
        } else {
            if (clientFinishedVerified) {
                throw QuicTlsException.alert(80, "Duplicate Finished");
            }
            clientFinishedVerified = true;
            onPeerFinished(wire);
            if (ticketEnabled && !ticketSent) {
                appendOutput(SecurityPhase.ONE_RTT, buildTicket());
                ticketSent = true;
            }
        }
    }

    /** The post-handshake NewSessionTicket with the server transport parameters. */
    private byte[] buildTicket() {
        byte[] ticket = new byte[32];
        random.nextBytes(ticket);
        int ageAdd = random.nextInt() & 0x7FFFFFFF;
        java.util.Map<Integer, byte[]> exts = serverTransportRaw == null
                ? java.util.Map.of()
                : java.util.Map.of(QuicTls13Messages.EXT_QUIC_TRANSPORT_PARAMETERS, serverTransportRaw);
        return QuicTls13Messages.newSessionTicket(7200, ageAdd, new byte[0], ticket, exts);
    }

    private String selectedAlpn(java.util.Map<Integer, byte[]> exts) {
        byte[] data = exts.get(QuicTls13Messages.EXT_ALPN);
        if (data == null || data.length < 4) {
            return null;
        }
        java.nio.ByteBuffer buf = java.nio.ByteBuffer.wrap(data);
        buf.getShort(); // protocol list length
        if (!buf.hasRemaining()) {
            return null;
        }
        int len = buf.get() & 0xFF;
        byte[] proto = new byte[len];
        buf.get(proto);
        return new String(proto, java.nio.charset.StandardCharsets.US_ASCII);
    }

    private void appendOutput(SecurityPhase phase, byte[] bytes) {
        if (pendingOutput == null) {
            pendingOutput = new Output(phase, bytes);
        } else {
            // One handshake produces output at a single level; a level
            // mismatch here is a state-machine bug, not a wire condition.
            if (pendingOutput.phase() != phase) {
                throw new IllegalStateException("handshake output at two levels: "
                        + pendingOutput.phase() + " and " + phase);
            }
            byte[] out = new byte[pendingOutput.data().length + bytes.length];
            System.arraycopy(pendingOutput.data(), 0, out, 0, pendingOutput.data().length);
            System.arraycopy(bytes, 0, out, pendingOutput.data().length, bytes.length);
            pendingOutput = new Output(phase, out);
        }
    }

    private static byte[] concat(byte[]... parts) {
        int len = 0;
        for (byte[] p : parts) {
            len += p.length;
        }
        byte[] out = new byte[len];
        int o = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, o, p.length);
            o += p.length;
        }
        return out;
    }
}
