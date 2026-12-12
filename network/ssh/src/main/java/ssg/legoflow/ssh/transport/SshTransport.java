package ssg.legoflow.ssh.transport;

import ssg.legoflow.ssh.cipher.CipherFactory;
import ssg.legoflow.ssh.cipher.SshCipher;
import ssg.legoflow.ssh.mac.MacFactory;
import ssg.legoflow.ssh.kex.*;
import ssg.legoflow.ssh.hostkey.HostKeyAlgorithm;
import ssg.legoflow.ssh.hostkey.SshKeyPair;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.*;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * SSH transport layer implementation per RFC 4253.
 *
 * <p>Handles version exchange, algorithm negotiation (KEXINIT), key exchange,
 * service requests, and manages rekeying. This is the foundation layer that
 * all higher SSH services (authentication, connection) build upon.
 *
 * @since 0.1.0
 */
public final class SshTransport implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(SshTransport.class);
    // SSH message types (KEX-specific, numbers 30-49 are per-kex-method per RFC 4253 §13)
    // ECDH (RFC 5656 §7.1) and DH (RFC 4253 §8) both use 30=INIT, 31=REPLY.
    // [FREEZE-F9] Verified against OpenSSH 8.9p1 + 10.3 on 2026-12-02: even when
    // strict KEX is negotiated ("kex-strict-c/s-v00@openssh.com", client log
    // "will use strict KEX ordering"), OpenSSH sends/accepts DH KEX as 30/31.
    // 33/34 (strict DH numbers from the OpenSSH PROTOCOL doc) are ACCEPTED on
    // input for forward compatibility, but we never send them.
    private static final byte MSG_KEX_ECDH_INIT = 30;
    private static final byte MSG_KEX_ECDH_REPLY = 31;
    private static final byte MSG_KEXDH_INIT = 30;
    private static final byte MSG_KEXDH_REPLY = 31;
    private static final byte MSG_KEX_INIT_STRICT_VARIANT = 33;
    private static final byte MSG_KEX_REPLY_STRICT_VARIANT = 34;
    private static final byte MSG_NEWKEYS = 21;

    /** Underlying transport handle, closed with this transport (socket, channel, ...). */
    private final AutoCloseable handle;
    private final InputStream in;
    private final OutputStream out;
    private final SshTransportCodec codec;
    private final boolean isServer;
    private final ReentrantLock writeLock = new ReentrantLock();
    private final ReentrantLock readLock = new ReentrantLock();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private SshCipher pendingDecodeCipher; // Client: set after applying new keys, used after receiving server's NEWKEYS
    private byte[] keyClientToServer;
    private byte[] keyServerToClient;
    private byte[] ivClientToServer;
    private byte[] ivServerToClient;
    private byte[] macKeyClientToServer;
    private byte[] macKeyServerToClient;
    private ssg.legoflow.ssh.mac.SshMac pendingEncodeMac; // Re-armed on the codec after the NEWKEYS exchange
    private ssg.legoflow.ssh.mac.SshMac pendingDecodeMac;

    private SshVersion localVersion;
    private SshVersion remoteVersion;
    private byte[] localKexInitBytes;
    private byte[] remoteKexInitBytes;
    private byte[] sessionId;
    private KexInit localKexInit;
    private KexInit remoteKexInit;
    private SshKeyPair serverHostKey;
    private SshCipher encodeCipher; // Current encode cipher
    private SshCipher decodeCipher; // Current decode cipher

    // Negotiated algorithms
    private String kexAlgorithm;
    private String kexHashAlgorithm;
    private String hostKeyAlgorithm;
    private String cipherClientToServer;
    private String cipherServerToClient;
    private String macClientToServer;
    private String macServerToClient;
    private String compressionClientToServer;
    private String compressionServerToClient;

    // The transport's true packet sequence numbers (RFC 4253 §6.1) live in the
    // codec (SshTransportCodec.input/outputSequenceNumber) and are NEVER reset
    // by NEWKEYS or rekey.
    private boolean kexPhaseComplete = false; // True after NEWKEYS exchange completes

    /**
     * Creates a new SSH transport layer over an existing socket.
     */
    public SshTransport(Socket socket, boolean isServer) throws IOException {
        Socket s = Objects.requireNonNull(socket, "socket");
        s.setTcpNoDelay(true);
        s.setSoTimeout(10000);
        this.in = s.getInputStream();
        this.out = s.getOutputStream();
        this.handle = s;
        this.codec = new SshTransportCodec();
        this.isServer = isServer;
        this.localVersion = SshVersion.defaultVersion();
    }

    /**
     * Creates a new SSH transport layer over pre-existing byte streams —
     * e.g. streams backed by a service-managed {@code DataChannel}
     * (DP/DF/service branch). The protocol core is identical to the
     * socket branch; only where the bytes come from differs.
     *
     * @param in        input stream (socket or channel-backed)
     * @param out       output stream (socket or channel-backed)
     * @param closeable closed when this transport closes; {@code null} if
     *                  the streams own their lifecycle
     * @param isServer  {@code true} for the server role
     */
    public SshTransport(InputStream in, OutputStream out, AutoCloseable closeable,
                        boolean isServer) {
        this.in = Objects.requireNonNull(in, "in");
        this.out = Objects.requireNonNull(out, "out");
        this.handle = closeable;
        this.codec = new SshTransportCodec();
        this.isServer = isServer;
        this.localVersion = SshVersion.defaultVersion();
    }

    /**
     * Performs the SSH version exchange.
     */
    public SshVersion exchangeVersions() throws IOException {
        byte[] versionBytes = localVersion.toBytes();
        out.write(versionBytes);
        out.flush();
        LOG.debug("Sent version: {}", localVersion);
        String remoteLine = readLine();
        while (remoteLine != null && !remoteLine.startsWith("SSH-")) {
            remoteLine = readLine();
        }
        if (remoteLine == null) {
            throw new IOException("Connection closed before version exchange");
        }
        remoteVersion = SshVersion.parse(remoteLine);
        LOG.debug("Received version: {}", remoteVersion);
        if (!remoteVersion.isCompatible()) {
            throw new IllegalArgumentException("Incompatible SSH version: " + remoteVersion);
        }
        return remoteVersion;
    }

    public void setServerHostKey(SshKeyPair hostKey) {
        this.serverHostKey = hostKey;
    }

    public void sendKexInit(KexInit kexInit) throws IOException {
        this.localKexInit = kexInit;
        // Send KEXINIT with normal padding (finding #5: KEXINIT uses normal padding even
        // when strict KEX is negotiated. Only KEXDH_INIT (30) and KEXDH_REPLY (31) use
        // strict KEX padding with packet_length=384).
        byte[] payload = kexInit.encode(false);
        this.localKexInitBytes = payload;
        sendPacket(payload);
        LOG.debug("Sent KEXINIT");
    }

    public void setRemoteKexInitBytes(byte[] rawBytes) {
        this.remoteKexInitBytes = rawBytes;
    }

    public void setRemoteKexInit(KexInit kexInit) {
        this.remoteKexInit = kexInit;
    }

    /**
     * Reads and returns the next SSH packet payload, skipping SSH_MSG_IGNORE (type 10) messages.
     * Per RFC 4253 Section 11.4, SSH_MSG_IGNORE should be discarded by the receiver.
     * During strict KEX, the server may send SSH_MSG_IGNORE before KEXINIT.
     */
    public byte[] readPacketSkipIgnore() throws IOException {
        int ignoreCount = 0;
        int debugCount = 0;
        while (true) {
            byte[] packet = readPacket();
            if (packet == null || packet.length == 0) {
                continue;
            }
            int msgType = packet[0] & 0xFF;
            if (msgType == 10) { // SSH_MSG_IGNORE
                ignoreCount++;
                LOG.debug("[CLIENT] Skipping SSH_MSG_IGNORE #{}", ignoreCount);
                continue;
            }
            if (msgType == 9) { // SSH_MSG_DEBUG
                debugCount++;
                LOG.debug("[CLIENT] Skipping SSH_MSG_DEBUG #{}", debugCount);
                continue;
            }
            return packet;
        }
    }

    /**
     * Reads and returns the next SSH packet payload.
     *
     * <p>ALL packets — cleartext KEX and encrypted — flow through the codec:
     * {@link #readWirePacket()} frames the wire bytes per the active mode and
     * {@link SshTransportCodec#decode} handles decryption, MAC verification,
     * and packet parsing. The codec owns the true packet sequence number
     * (RFC 4253 §6.1: every packet is counted, cleartext included) — the AEAD
     * nonces and MACs depend on it.
     */
    public byte[] readPacket() throws IOException {
        readLock.lock();
        try {
            byte[] wireData = readWirePacket();
            return codec.decode(wireData);
        } finally {
            readLock.unlock();
        }
    }

    /**
     * Reads raw wire bytes for a packet when cipher is active.
     *
     * <p>Wire formats (matching OpenSSH 8.9p1):
     * <ul>
     *   <li>chacha20-poly1305: [encPktLen:4 CIPHERTEXT][encBody][tag]
     *       (OpenSSH cipher-chachapoly.c — the length is recovered by
     *       decrypting it with the header key, {@code chachapoly_get_length})</li>
     *   <li>AES-GCM / ETM: [pktLen:4 clear][ciphertext: packetLen][mac]
     *       (OpenSSH packet.c: {@code aadlen = 4} — the length is AAD for GCM
     *       / in clear for ETM; the ciphertext is exactly packetLen bytes)</li>
     *   <li>legacy: [ciphertext: 4+packetLen][mac]
     *       (the length field is inside the ciphertext — recovered by decrypting
     *       the first cipher block, per RFC 4253 §6 and OpenSSH's
     *       first-block header read)</li>
     * </ul>
     */
    private byte[] readWirePacket() throws IOException {
        SshCipher dec = codec.getDecodeCipher();
        int aeadTagLen = codec.aeadTagLength();
        int macLen = codec.macLength();

        if (dec == null) {
            // Cleartext (KEX phase): [pktLen:4][packet_length bytes]
            byte[] prefix = readExact(4);
            int packetLength = ByteBuffer.wrap(prefix).getInt();
            if (packetLength < 1 || packetLength > SshTransportCodec.MAX_PACKET_SIZE) {
                throw new IOException("Invalid cleartext packet length: " + packetLength);
            }
            byte[] wireData = new byte[4 + packetLength];
            System.arraycopy(prefix, 0, wireData, 0, 4);
            readExactInto(wireData, 4, packetLength);
            return wireData;
        }

        boolean isEtm = !dec.isAead()
                && codec.getDecodeMac() != null && codec.getDecodeMac().isEncryptThenMac();

        if (dec.isAead() && dec.isPayloadOnly()) {
            // ChaCha20-Poly1305: the length field is CIPHERTEXT. Decrypt it with
            // the header key (stateless — does not consume cipher state) to size
            // the read: body (packetLength bytes) + 16-byte Poly1305 tag.
            byte[] prefix = readExact(4);
            int packetLength = dec.decryptHeaderLength(prefix, codec.inputSequenceNumber());
            if (packetLength < 1 || packetLength > SshTransportCodec.MAX_PACKET_SIZE) {
                throw new IOException("Invalid chacha20-poly1305 packet length: " + packetLength);
            }
            int wirePayloadLen = packetLength + aeadTagLen;
            byte[] wireData = new byte[4 + wirePayloadLen];
            System.arraycopy(prefix, 0, wireData, 0, 4);
            readExactInto(wireData, 4, wirePayloadLen);
            return wireData;
        }

        if (dec.isAead() || isEtm) {
            // Length field in clear (AES-GCM, ETM)
            byte[] prefix = readExact(4);
            int packetLength = ByteBuffer.wrap(prefix).getInt();
            LOG.debug("[READ-WIRE] packetLength={} aead={} etm={} tagLen={} macLen={}",
                packetLength, dec.isAead(), isEtm, aeadTagLen, macLen);
            int wirePayloadLen = packetLength + aeadTagLen + macLen;
            byte[] wireData = new byte[4 + wirePayloadLen];
            System.arraycopy(prefix, 0, wireData, 0, 4);
            readExactInto(wireData, 4, wirePayloadLen);
            return wireData;
        }

        // Legacy: length field encrypted — decrypt the first block to size the packet
        int bs = Math.max(8, dec.blockSize());
        byte[] firstBlock = readExact(bs);
        int packetLength = codec.headerPacketLength(firstBlock);
        LOG.debug("[READ-WIRE] legacy packetLength={} (from first block) macLen={}", packetLength, macLen);
        int restLen = 4 + packetLength - bs + macLen;
        byte[] wireData = new byte[bs + restLen];
        System.arraycopy(firstBlock, 0, wireData, 0, bs);
        readExactInto(wireData, bs, restLen);
        return wireData;
    }

    /**
     * Reads exactly 'length' bytes into 'buffer' at 'offset'.
     */
    private void readExactInto(byte[] buffer, int offset, int length) throws IOException {
        while (offset < buffer.length) {
            int n = in.read(buffer, offset, buffer.length - offset);
            if (n == -1) {
                throw new IOException("Unexpected end of stream");
            }
            offset += n;
        }
    }

    public void sendPacket(byte[] payload) throws IOException {
        writeLock.lock();
        try {
            // ALL packets — cleartext KEX and encrypted — are built by the codec
            // (framing, padding per FREEZE-F5, encryption, MAC). The codec owns
            // the true packet sequence number (RFC 4253 §6.1: every packet is
            // counted, cleartext included), which the AEAD nonces and MACs use.
            byte[] packet = codec.encode(payload);
            out.write(packet);
            out.flush();
        } finally {
            writeLock.unlock();
        }
    }

    public void disconnect(int reasonCode, String description) throws IOException {
        if (closed.get()) {
            return; // idempotent: already disconnected
        }
        ByteBuffer buf = ByteBuffer.allocate(256);
        buf.put((byte) SshMessageType.SSH_MSG_DISCONNECT.code());
        buf.putInt(reasonCode);
        SshTransportCodec.writeString(buf, description);
        SshTransportCodec.writeString(buf, "");
        buf.flip();
        byte[] payload = new byte[buf.remaining()];
        buf.get(payload);
        try {
            sendPacket(payload);
        } finally {
            close();
        }
    }

    public void sendServiceRequest(String serviceName) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(64 + serviceName.length());
        buf.put((byte) SshMessageType.SSH_MSG_SERVICE_REQUEST.code());
        SshTransportCodec.writeString(buf, serviceName);
        buf.flip();
        byte[] payload = new byte[buf.remaining()];
        buf.get(payload);
        sendPacket(payload);
    }

    public byte[] readServiceAccept() throws IOException {
        byte[] packet = readPacket();
        // OpenSSH may send EXT_INFO (type 7) before SERVICE_ACCEPT
        // Handle EXT_INFO messages by reading and ignoring them
        int extInfoCount = 0;
        while (packet.length > 0 && packet[0] == 7) { // SSH_MSG_EXT_INFO
            LOG.debug("[CLIENT] Received EXT_INFO, ignoring");
            packet = readPacket();
        }
        if (packet.length == 0 || packet[0] != SshMessageType.SSH_MSG_SERVICE_ACCEPT.code()) {
            throw new IOException("Expected SSH_MSG_SERVICE_ACCEPT, got " + (packet.length > 0 ? packet[0] : "empty"));
        }
        return packet;
    }

    public void sendNewKeys() throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(2);
        buf.put(MSG_NEWKEYS);
        buf.flip();
        byte[] payload = new byte[buf.remaining()];
        buf.get(payload);
        sendPacket(payload);
    }

    /**
     * Performs key exchange. Dispatches to client or server flow.
     */
    public void performKeyExchange(String clientVersion, String serverVersion) throws IOException {
        try {
            if (isServer) {
                serverKexInit(clientVersion, serverVersion);
            } else {
                clientKexInit();
            }
        } catch (Throwable t) {
            LOG.debug("[KEX] FATAL: " + t.getClass().getName() + ": " + t.getMessage());
            t.printStackTrace();
            throw new RuntimeException("Key exchange failed", t);
        }
    }

    /** Client-side: send KEXDH_INIT, read KEXDH_REPLY, apply keys, send NEWKEYS. */
    private void clientKexInit() throws IOException {
        LOG.info("Client: performing key exchange");
        try {
            KexAlgorithm kexAlgo = createKexAlgorithm();
            kexAlgo.init();
            this.kexHashAlgorithm = kexAlgo.hashAlgorithm();

            byte[] e = kexAlgo.localPublicValue();

            // Build and send KEXDH_INIT (30) / KEX_ECDH_INIT (30, RFC 5656 §7.1)
            //   string public value (mpint for DH, EC point for ECDH)
            byte[] kexInitMsg = buildKexInitMessage(kexAlgo, e);
            sendPacket(kexInitMsg);
            out.flush();
            // Read KEXDH_REPLY: [MSG][hostKey][serverPublicValue][signature]
            // MUST wait for server response before sending anything else
            // During strict KEX, server may send SSH_MSG_IGNORE before KEXDH_REPLY
            byte[] serverReply = readPacketSkipIgnore();
            int msgType = serverReply[0] & 0xFF;
            if (msgType == SshMessageType.SSH_MSG_DISCONNECT.code()) {
                // Surface the server's disconnect reason
                java.nio.ByteBuffer discBuf = java.nio.ByteBuffer.wrap(serverReply);
                discBuf.get(); // skip message type
                discBuf.getInt(); // reason code
                String description = SshTransportCodec.readString(discBuf);
                throw new IOException("Server disconnected: " + description);
            }
            if (msgType != MSG_KEX_ECDH_REPLY && msgType != MSG_KEX_REPLY_STRICT_VARIANT) {
                // SSH_MSG_KEX_ECDH_REPLY (31) / strict-DH variant (34)
                throw new IOException("Expected KEX reply (31 or 34), got " + msgType);
            }

            // Parse server reply: [MSG][hostKey][Q_S] ( [mpint K] ) [signature]
            // RFC 4253 §7.8 / RFC 5656 include the shared secret K; OpenSSH 8.5+
            // omits it (computing K locally and rejecting trailing data). The
            // discriminator is deterministic: in a K-carrying reply the first 4
            // bytes are K's mpint (K is 32 bytes for every ECDH/curve25519 KEX
            // this client offers, so those 4 bytes are ≥ 0x00800000 or ≥ 0x01000000),
            // which can never equal the remaining length (≤ ~550); in a K-less
            // reply the trailing string's length prefix exactly fills the remainder.
            ByteBuffer replyBuf = ByteBuffer.wrap(serverReply);
            replyBuf.get(); // skip message type
            byte[] hostKeyBlob = SshTransportCodec.readBinary(replyBuf);
            byte[] f = SshTransportCodec.readBinary(replyBuf);
            byte[] rest = new byte[replyBuf.remaining()];
            replyBuf.get(rest);
            if (rest.length < 8) {
                throw new IOException("Malformed KEX reply: too short for signature");
            }
            byte[] signature;
            int sigLen = ((rest[0] & 0xFF) << 24) | ((rest[1] & 0xFF) << 16)
                    | ((rest[2] & 0xFF) << 8) | (rest[3] & 0xFF);
            if (sigLen >= 0 && sigLen + 4 == rest.length) {
                // OpenSSH-style reply without K: the signature string fills the remainder
                signature = Arrays.copyOfRange(rest, 4, rest.length);
            } else {
                // RFC form: mpint K then string signature
                int kLen = (rest[0] & 0xFF) == 0 ? 33 : 32;
                if (rest.length < kLen + 8) {
                    throw new IOException("Malformed KEX reply: too short for K + signature");
                }
                int sigLen2 = ((rest[kLen] & 0xFF) << 24) | ((rest[kLen + 1] & 0xFF) << 16)
                        | ((rest[kLen + 2] & 0xFF) << 8) | (rest[kLen + 3] & 0xFF);
                if (sigLen2 < 0 || sigLen2 + 4 != rest.length - kLen) {
                    throw new IOException("Malformed KEX reply: K/signature fields inconsistent");
                }
                signature = Arrays.copyOfRange(rest, kLen + 4, rest.length);
            }

            // Compute shared secret
            byte[] sharedSecret = kexAlgo.computeSharedSecret(f);

            // Compute exchange hash — [FREEZE-F4] OpenSSH kex_gen_hash:
            // H = HASH(str(V_C) || str(V_S) || str(I_C) || str(I_S) || str(K_S) || str(Q_C) || str(Q_S) || mpint(K))
            // Client: local=client, remote=server
            byte[] exchangeHash = kexAlgo.computeExchangeHash(
                    localVersion().format(), remoteVersion().format(),
                    localKexInitBytes, remoteKexInitBytes,
                    hostKeyBlob, e, f, sharedSecret);

            // Verify the host key signature over H (RFC 4253 §8: the signature
            // proves host key ownership). A failure means the peer is not the
            // holder of the claimed host key — abort the connection.
            if (hostKeyBlob.length > 0 && signature.length > 0) {
                HostKeyAlgorithm hostKeyAlgo = HostKeyAlgorithm.create(hostKeyAlgorithm);
                if (hostKeyAlgo == null) {
                    throw new IOException("Unsupported host key algorithm: " + hostKeyAlgorithm);
                }
                if (!hostKeyAlgo.verify(hostKeyBlob, exchangeHash, signature)) {
                    throw new IOException("Host key signature verification failed");
                }
            }

            // Apply keys
            applyNewKeys(new KexResult(sharedSecret, exchangeHash, exchangeHash));
            LOG.info("Client: appliedNewKeys, cipher={}", cipherClientToServer);

            // Per RFC 4253: send NEWKEYS with OLD cipher (no cipher), then switch to new cipher
            // Revert to no cipher for NEWKEYS message
            codec.setEncodeCipher(null);
            codec.setDecodeCipher(null);
            codec.setEncodeMac(null);
            codec.setDecodeMac(null);
            LOG.info("Client: reverting to no cipher/MAC for NEWKEYS message");

            // Send NEWKEYS - MUST use no cipher (plaintext) for this packet
            // Per RFC 4253: both sides send NEWKEYS, then switch to new keys
            sendNewKeys();

            // Wait for server's NEWKEYS with no cipher first
            byte[] newkeysResponse = readPacket();
            if (newkeysResponse[0] != MSG_NEWKEYS) {
                throw new IOException("Expected SSH_MSG_NEWKEYS (21), got " + newkeysResponse[0]);
            }

            // Now switch to new cipher for subsequent messages
            if (pendingDecodeCipher != null) {
                codec.setDecodeCipher(pendingDecodeCipher);
                codec.setDecodeKeyAndIV(keyServerToClient, ivServerToClient);
                pendingDecodeCipher = null;
            }
            // Also set encode cipher (was cleared for NEWKEYS)
            if (encodeCipher != null) {
                codec.setEncodeCipher(encodeCipher);
                codec.setEncodeKeyAndIV(keyClientToServer, ivClientToServer);
            }
            // Restore MACs (cleared for the plaintext NEWKEYS exchange).
            // AEAD ciphers handle authentication internally, so pending*Mac is
            // null there.
            codec.setEncodeMac(pendingEncodeMac);
            codec.setDecodeMac(pendingDecodeMac);
            // RFC 4253 §6.1: the sequence number counts ALL packets (cleartext
            // included) and is NOT reset by NEWKEYS (or by rekey). The codec
            // counters already hold the true sequence — input/output = 3 after
            // KEXINIT + KEXDH_INIT + NEWKEYS — which is what the AEAD nonce
            // construction needs (chacha20: seqnr is the ChaCha nonce — see
            // ChaCha20Poly1305; GCM: per-key-setup packet counter; HMAC-MAC:
            // true seq in the MAC input).
            kexPhaseComplete = true;

            LOG.info("Client: key exchange completed");
        } catch (Exception e) {
            LOG.error("[CLIENT-KEX] ERROR: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            e.printStackTrace();
            disconnect(3, "key exchange failed: " + e.getMessage());
            throw new IOException("Key exchange failed", e);
        }
    }

    /** Server-side: read KEXDH_INIT, send KEXDH_REPLY, apply keys, send NEWKEYS. */
    private void serverKexInit(String clientVersion, String serverVersion) throws IOException {
        LOG.info("Server: waiting for KEXDH_INIT");
        try {
            KexAlgorithm kexAlgo = createKexAlgorithm();
            kexAlgo.init();
            this.kexHashAlgorithm = kexAlgo.hashAlgorithm();

            // Read KEX init: [MSG][clientPublicValue]. Accept 30 (standard, and what
            // OpenSSH uses even in strict mode) and 33 (strict-DH variant).
            byte[] clientInit = readPacket();
            int msgType = clientInit[0] & 0xFF;
            if (msgType != MSG_KEX_ECDH_INIT && msgType != MSG_KEX_INIT_STRICT_VARIANT) {
                disconnect(3, "expected KEX init (30 or 33), got " + msgType);
                throw new IOException("Expected KEX init, got " + msgType);
            }

            // Parse client public value (wire format: [MSG][Q_C_len][Q_C])
            ByteBuffer initBuf = ByteBuffer.wrap(clientInit);
            initBuf.get(); // skip message type
            byte[] e = SshTransportCodec.readBinary(initBuf);

            // Generate server's public value
            byte[] f = kexAlgo.localPublicValue();

            // Compute shared secret
            byte[] sharedSecret = kexAlgo.computeSharedSecret(e);

            // Get host key
            byte[] hostKeyBlob = serverHostKey != null ? serverHostKey.publicKeyBlob() : new byte[0];

            // Compute exchange hash — [FREEZE-F4] OpenSSH kex_gen_hash:
            // H = HASH(str(V_C) || str(V_S) || str(I_C) || str(I_S) || str(K_S) || str(Q_C) || str(Q_S) || mpint(K))
            // Server: local=server, remote=client (swap order)
            byte[] exchangeHash = kexAlgo.computeExchangeHash(
                    remoteVersion().format(), localVersion().format(),
                    remoteKexInitBytes, localKexInitBytes,
                    hostKeyBlob, e, f, sharedSecret);

            // Build KEXDH_REPLY: [MSG][hostKey][Q_S][signature] — OpenSSH form
            // (no K field; see buildKexReplyMessage javadoc for the why)
            byte[] kexReply = buildKexReplyMessage(kexAlgo, hostKeyBlob, f, exchangeHash);

            // Send KEXDH_REPLY with no cipher (old state)
            sendPacket(kexReply);

            // Apply keys
            applyNewKeys(new KexResult(sharedSecret, exchangeHash, exchangeHash));
            LOG.info("Server: appliedNewKeys, cipher={}", cipherServerToClient);

            // Revert to no cipher for NEWKEYS message (per RFC 4253)
            codec.setEncodeCipher(null);
            codec.setDecodeCipher(null);
            codec.setEncodeMac(null);
            codec.setDecodeMac(null);

            // Send NEWKEYS in cleartext (old keys). RFC 4253 §6.1: the sequence
            // number is NOT reset by NEWKEYS — the codec counters already hold
            // the true sequence (3 after KEXINIT + KEXDH_INIT + NEWKEYS). The
            // first encrypted packet is seq 3; the AEAD ciphers derive their
            // nonce from it (see SshCipher.setSequenceNumber / BaseAesGcm).
            sendNewKeys();
            readPacket(); // Wait for client NEWKEYS with no cipher
            // Now switch to new cipher and MACs for subsequent messages
            if (encodeCipher != null) {
                codec.setEncodeCipher(encodeCipher);
                codec.setEncodeKeyAndIV(keyServerToClient, ivServerToClient);
            }
            if (decodeCipher != null) {
                codec.setDecodeCipher(decodeCipher);
                codec.setDecodeKeyAndIV(keyClientToServer, ivClientToServer);
            }
            codec.setEncodeMac(pendingEncodeMac);
            codec.setDecodeMac(pendingDecodeMac);
            LOG.info("Server: key exchange completed");
        } catch (Exception e) {
            LOG.error("[SERVER-KEX] ERROR: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            disconnect(3, "key exchange failed: " + e.getMessage());
            throw new IOException("Key exchange failed", e);
        }
    }

    /** Builds KEX init message with the client's public value.
     * <p>Frozen format (see doc/plans/claude-fixes/WIP.md, FREEZE-F1):
     * <ul>
     *   <li>RFC 5656 §3.1 / RFC 8731: SSH_MSG_KEX_ECDH_INIT (30) = byte type + string Q_C,
     *       where Q_C is the client's ephemeral public key itself (uncompressed EC point
     *       for ECDH curves; 32-byte raw x25519 key for curve25519).
     *       There is NO kex_algo field and NO nested length prefix.</li>
     *   <li>RFC 4253 §8: SSH_MSG_KEXDH_INIT (30) = byte type + mpint e.</li>
     * </ul>
     */
    private byte[] buildKexInitMessage(KexAlgorithm kexAlgo, byte[] localPublicKey) {
        boolean dh = kexAlgo.name().startsWith("diffie-hellman");
        byte msgType = dh ? MSG_KEXDH_INIT : MSG_KEX_ECDH_INIT;
        // DH: public value is an mpint (may gain a 0x00 pad byte); ECDH: raw point/key string.
        byte[] value = dh ? SshTransportCodec.toMpint(localPublicKey) : localPublicKey;
        // Wire: [type:1][value_len:4][value]
        byte[] buf = new byte[1 + 4 + value.length];
        buf[0] = msgType;
        buf[1] = (byte)((value.length >> 24) & 0xFF);
        buf[2] = (byte)((value.length >> 16) & 0xFF);
        buf[3] = (byte)((value.length >> 8) & 0xFF);
        buf[4] = (byte)(value.length & 0xFF);
        System.arraycopy(value, 0, buf, 5, value.length);
        LOG.debug("[CLIENT-KEX] KEX init message built: type={} len={} (value {}B)", msgType, buf.length, value.length);
        return buf;
    }

    /**
     * Builds a KEXDH_REPLY (31) / KEX_ECDH_REPLY (31) message:
     * {@code [MSG][hostKey][Q_S][signature]}.
     *
     * <p>RFC 4253 §7.8 / RFC 5656 §3.2 list a shared-secret K field in the reply,
     * but OpenSSH 8.5+ (verified in the V_8_9_P1 kexgen.c source and on the wire)
     * omits it in BOTH directions: the server never sends K, and the client
     * rejects trailing data ({@code sshpkt_get_end} → "unexpected bytes remain
     * after decoding" — verified live: an OpenSSH 8.9p1 client aborts when a
     * K-carrying reply is sent). K is locally computable from the ECDH/Curve25519
     * pair, so nothing is lost. This server therefore emits the OpenSSH form;
     * the client parser in {@link #clientKexInit()} accepts both forms, so
     * RFC-strict peers that do send K still interoperate.
     */
    private byte[] buildKexReplyMessage(KexAlgorithm kexAlgo, byte[] hostKeyBlob, byte[] serverPublicKey, byte[] exchangeHash) throws IOException {
        if (serverHostKey == null) {
            throw new IOException("No host key configured for key exchange");
        }

        // Sign the exchange hash to prove host key ownership (per RFC 4253 §8).
        // Size the buffer from the actual signature length — RSA signatures are
        // modulus-sized (e.g. 512 bytes for an RSA-4096 host key), so a fixed
        // allowance would overflow for RSA host keys.
        byte[] signature = serverHostKey.sign(exchangeHash);
        int size = 1 + 4 + hostKeyBlob.length + 4 + serverPublicKey.length + 4 + signature.length;
        ByteBuffer buf = ByteBuffer.allocate(size);
        if (kexAlgo.name().contains("ecdh")) {
            buf.put(MSG_KEX_ECDH_REPLY);
        } else if (kexAlgo.name().contains("curve25519")) {
            buf.put(MSG_KEX_ECDH_REPLY);
        } else {
            buf.put(MSG_KEXDH_REPLY);
        }
        SshTransportCodec.writeBinary(buf, hostKeyBlob);
        SshTransportCodec.writeBinary(buf, serverPublicKey);
        SshTransportCodec.writeBinary(buf, signature);

        buf.flip();
        byte[] result = new byte[buf.remaining()];
        buf.get(result);
        return result;
    }

    private KexAlgorithm createKexAlgorithm() {
        return switch (kexAlgorithm) {
            case "ecdh-sha2-nistp256", "ecdh-sha2-nistp256@openssh.com" -> new EcdhSha2Nistp256();
            case "ecdh-sha2-nistp384", "ecdh-sha2-nistp384@openssh.com" -> new EcdhSha2Nistp384();
            case "ecdh-sha2-nistp521", "ecdh-sha2-nistp521@openssh.com" -> new EcdhSha2Nistp521();
            case "curve25519-sha256", "curve25519-sha256@libssh.org", "curve25519-sha256@openssh.com" -> new Curve25519Sha256();
            case "diffie-hellman-group14-sha256" -> new DiffieHellmanGroup14();
            case "diffie-hellman-group14-sha1" -> new DiffieHellmanGroup14();
            case "diffie-hellman-group16-sha512" -> new DiffieHellmanGroup16();
            default -> throw new IllegalStateException("Unsupported KEX algorithm: " + kexAlgorithm);
        };
    }

    public byte[] sessionId() { return sessionId != null ? sessionId.clone() : null; }
    public SshVersion localVersion() { return localVersion; }
    public SshVersion remoteVersion() { return remoteVersion; }

    public boolean isServer() { return isServer; }
    public SshTransportCodec codec() { return codec; }
    public boolean isClosed() { return closed.get(); }
    public String kexAlgorithm() { return kexAlgorithm; }

    /**
     * Applies new keys derived from key exchange.
     * Per RFC 4253 §7.2 key derivation.
     */
    public void applyNewKeys(KexResult kexResult) {
        if (sessionId == null) {
            sessionId = kexResult.exchangeHash().clone();
        }
        byte[] k = kexResult.sharedSecret();
        byte[] h = kexResult.exchangeHash();
        codec.setSessionKeyMaterial(k, h);

        LOG.info("Applied new keys: cipher_c2s={}, cipher_s2c={}, mac_c2s={}, mac_s2c={}",
                cipherClientToServer, cipherServerToClient, macClientToServer, macServerToClient);
        LOG.info("[KEX] Negotiated: kex={}, hostkey={}, cipher_c2s={}, cipher_s2c={}, mac_c2s={}, mac_s2c={}",
                kexAlgorithm, hostKeyAlgorithm, cipherClientToServer, cipherServerToClient, macClientToServer, macServerToClient);

        // Create cipher instances first so we know their key/iv sizes per RFC 4253 \u00a77.2
        if (cipherClientToServer != null && !cipherClientToServer.equals("none")) {
            try {
                SshCipher c2sCipher = CipherFactory.create(cipherClientToServer);
                SshCipher s2cCipher = CipherFactory.create(cipherServerToClient);

                // Cipher-specific key derivation per RFC 4253 §7.2:
                // OpenSSH mapping (per kex.c):
                // OpenSSH we_need calculation per kex.c:
                // we_need = max(key_len, iv_len, mac.key_len, dh_need)
                // where dh_need is the shared secret size (32 bytes for NIST P-256)
                // For AES-128-GCM with NIST P-256:
                // - key_len = 16
                // - iv_len = 12
                // - mac.key_len = 0 (AEAD)
                // - dh_need = 32 (shared secret size)
                // So we_need = max(16, 12, 0, 32) = 32
                int dhNeed = k.length; // shared secret size
                int weNeed = Math.max(Math.max(c2sCipher.keySize(), c2sCipher.ivSize()),
                    Math.max(s2cCipher.keySize(), s2cCipher.ivSize()));
                // For AEAD ciphers, don't include MAC key length
                if (!isAeadCipherName(c2sCipher.name()) && !isAeadCipherName(s2cCipher.name())) {
                    weNeed = Math.max(weNeed, macKeyLength(macClientToServer));
                    weNeed = Math.max(weNeed, macKeyLength(macServerToClient));
                }
                // OpenSSH also includes dh_need in the calculation
                weNeed = Math.max(weNeed, dhNeed);
                // OpenSSH kex.c mapping (per kex_derive_keys):
                // 'A' = IV for C2S (client-to-server)
                // 'B' = IV for S2C (server-to-client)
                // 'C' = key for C2S
                // 'D' = key for S2C
                byte[] c2sIvMaterial = SshTransportCodec.deriveKey(k, h, 'A', weNeed, sessionId, kexHashAlgorithm);
                byte[] s2cIvMaterial = SshTransportCodec.deriveKey(k, h, 'B', weNeed, sessionId, kexHashAlgorithm);
                byte[] c2sKeyMaterial = SshTransportCodec.deriveKey(k, h, 'C', weNeed, sessionId, kexHashAlgorithm);
                byte[] s2cKeyMaterial = SshTransportCodec.deriveKey(k, h, 'D', weNeed, sessionId, kexHashAlgorithm);
                byte[] c2sMacMaterial = SshTransportCodec.deriveKey(k, h, 'E', weNeed, sessionId, kexHashAlgorithm);
                byte[] s2cMacMaterial = SshTransportCodec.deriveKey(k, h, 'F', weNeed, sessionId, kexHashAlgorithm);

                // Extract key and IV from derived material
                byte[] keyC2S = Arrays.copyOfRange(c2sKeyMaterial, 0, c2sCipher.keySize());
                byte[] c2sIv = Arrays.copyOfRange(c2sIvMaterial, 0, c2sCipher.ivSize());
                byte[] keyS2C = Arrays.copyOfRange(s2cKeyMaterial, 0, s2cCipher.keySize());
                byte[] s2cIv = Arrays.copyOfRange(s2cIvMaterial, 0, s2cCipher.ivSize());
                byte[] macC2S = Arrays.copyOfRange(c2sMacMaterial, 0, macKeyLength(macClientToServer));
                byte[] macS2C = Arrays.copyOfRange(s2cMacMaterial, 0, macKeyLength(macServerToClient));

                // Store the derived MAC keys — the MAC instances are initialized
                // with them below (they must be init()-ed before compute()).
                this.macKeyClientToServer = macC2S;
                this.macKeyServerToClient = macS2C;

                LOG.debug("Key derivation: keyC2S={}B keyS2C={}B ivC2S={}B ivS2C={}B macC2S={}B macS2C={}B",
                    keyC2S.length, keyS2C.length, c2sIv.length, s2cIv.length,
                    macC2S.length, macS2C.length);

                c2sCipher.init(keyC2S, c2sIv, true);
                s2cCipher.init(keyS2C, s2cIv, false);

                // Store keys for later use
                this.keyClientToServer = keyC2S;
                this.keyServerToClient = keyS2C;
                this.ivClientToServer = c2sIv;
                this.ivServerToClient = s2cIv;

                if (isServer) {
                    codec.setEncodeCipher(s2cCipher);
                    codec.setDecodeCipher(c2sCipher);
                    codec.setDecodeKeyAndIV(keyC2S, c2sIv);
                    codec.setEncodeKeyAndIV(keyS2C, s2cIv); // FIX: Set encode key for S2C
                    encodeCipher = s2cCipher;
                    decodeCipher = c2sCipher;
                } else {
                    // Client: encode with c2s cipher, decode with s2c cipher
                    codec.setEncodeCipher(c2sCipher);
                    codec.setEncodeKeyAndIV(keyC2S, c2sIv); // FIX: Set encode key for C2S
                    encodeCipher = c2sCipher;
                    // Don't set decode cipher yet - we need to receive server's NEWKEYS with old cipher first
                    codec.setDecodeKeyAndIV(keyS2C, s2cIv);
                    pendingDecodeCipher = s2cCipher; // Store for later
                    decodeCipher = null;
                }

                LOG.debug("Cipher/MAC setup: c2s={}, s2c={}, AEAD={}",
                        cipherClientToServer, cipherServerToClient, c2sCipher.isAead());
            } catch (Exception e) {
                LOG.error("Failed to setup cipher/MAC", e);
                throw new RuntimeException("Failed to setup cipher/MAC", e);
            }
        }

        // Create and configure MACs \u2014 one per direction, initialized with the
        // derived MAC keys (compute() throws without init()). A direction's MAC
        // is armed only when that direction's cipher is not AEAD \u2014 AEAD ciphers
        // authenticate internally and OpenSSH nulls the MAC there.
        //
        // Direction mapping: the encoder uses the outgoing direction's
        // algorithm/key, the decoder the incoming direction's:
        //   server: encode = S2C (macServerToClient / macKeyServerToClient),
        //           decode = C2S (macClientToServer / macKeyClientToServer)
        //   client: encode = C2S, decode = S2C (swapped)
        ssg.legoflow.ssh.mac.SshMac encMac = null;
        ssg.legoflow.ssh.mac.SshMac decMac = null;
        if (isServer) {
            if (macServerToClient != null && !macServerToClient.equals("none")
                    && !isAeadCipherName(cipherServerToClient) && macKeyServerToClient != null) {
                encMac = MacFactory.create(macServerToClient);
                encMac.init(macKeyServerToClient);
            }
            if (macClientToServer != null && !macClientToServer.equals("none")
                    && !isAeadCipherName(cipherClientToServer) && macKeyClientToServer != null) {
                decMac = MacFactory.create(macClientToServer);
                decMac.init(macKeyClientToServer);
            }
        } else {
            if (macClientToServer != null && !macClientToServer.equals("none")
                    && !isAeadCipherName(cipherClientToServer) && macKeyClientToServer != null) {
                encMac = MacFactory.create(macClientToServer);
                encMac.init(macKeyClientToServer);
            }
            if (macServerToClient != null && !macServerToClient.equals("none")
                    && !isAeadCipherName(cipherServerToClient) && macKeyServerToClient != null) {
                decMac = MacFactory.create(macServerToClient);
                decMac.init(macKeyServerToClient);
            }
        }
        this.pendingEncodeMac = encMac;
        this.pendingDecodeMac = decMac;
        codec.setEncodeMac(encMac);
        codec.setDecodeMac(decMac);
        if (encMac == null && decMac == null) {
            LOG.debug("MAC: none (AEAD cipher or no MAC negotiated)");
        }

        // Do NOT reset the codec sequence numbers: RFC 4253 §6.1 counts ALL
        // packets (cleartext included) and neither NEWKEYS nor rekey resets them.
        // The codec owns the true sequence; AEAD ciphers interpret it per their
        // wire convention (chacha20: seqnr is the ChaCha nonce — see
        // ChaCha20Poly1305; GCM: per-key-setup packet counter — see BaseAesGcm).
        LOG.debug("Cipher/MAC setup complete");
    }

    /** True for AEAD cipher names (they authenticate internally, no MAC key). */
    private static boolean isAeadCipherName(String cipher) {
        return cipher != null && (cipher.contains("gcm") || cipher.contains("chacha20"));
    }

    /**
     * Derived MAC key length per algorithm (RFC 4253 §6.4, RFC 5649,
     * RFC 8593). Order matters: check 512 before 256, -etm variants are
     * matched by their underlying hash substring.
     */
    private static int macKeyLength(String macName) {
        if (macName == null || macName.equals("none")) return 0;
        // AEAD ciphers (AES-GCM) don't use separate MAC keys
        if (isAeadCipherName(macName)) return 0;
        if (macName.contains("sha2-512") || macName.contains("sha512")) return 64;
        if (macName.contains("sha2-256") || macName.contains("sha256")) return 32;
        if (macName.contains("umac-256")) return 32;
        if (macName.contains("umac-128")) return 16;
        if (macName.contains("umac-64")) return 16;
        if (macName.contains("sha1-96") || macName.contains("md5-96")) return 12;
        return 20; /* sha1 / md5 default */
    }

    public Map<String, String> negotiateAlgorithms(KexInit local, KexInit remote) {
        Map<String, String> result = new LinkedHashMap<>();
        result.put("kex", negotiate(local.kexAlgorithms(), remote.kexAlgorithms(), "kex"));
        result.put("hostkey", negotiate(local.serverHostKeyAlgorithms(), remote.serverHostKeyAlgorithms(), "host key"));
        result.put("cipher_c2s", negotiate(local.encryptionAlgorithmsClientToServer(), remote.encryptionAlgorithmsClientToServer(), "cipher c2s"));
        result.put("cipher_s2c", negotiate(local.encryptionAlgorithmsServerToClient(), remote.encryptionAlgorithmsServerToClient(), "cipher s2c"));
        result.put("mac_c2s", negotiate(local.macAlgorithmsClientToServer(), remote.macAlgorithmsClientToServer(), "mac c2s"));
        result.put("mac_s2c", negotiate(local.macAlgorithmsServerToClient(), remote.macAlgorithmsServerToClient(), "mac s2c"));
        result.put("comp_c2s", negotiate(local.compressionAlgorithmsClientToServer(), remote.compressionAlgorithmsClientToServer(), "compression c2s"));
        result.put("comp_s2c", negotiate(local.compressionAlgorithmsServerToClient(), remote.compressionAlgorithmsServerToClient(), "compression s2c"));

        this.kexAlgorithm = result.get("kex");
        this.hostKeyAlgorithm = result.get("hostkey");
        this.cipherClientToServer = result.get("cipher_c2s");
        this.cipherServerToClient = result.get("cipher_s2c");
        this.macClientToServer = result.get("mac_c2s");
        this.macServerToClient = result.get("mac_s2c");
        this.compressionClientToServer = result.get("comp_c2s");
        this.compressionServerToClient = result.get("comp_s2c");

        LOG.debug("Negotiated algorithms: {}", result);
        return result;
    }

    public void sendServiceAccept(String serviceName) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(64 + serviceName.length());
        buf.put((byte) SshMessageType.SSH_MSG_SERVICE_ACCEPT.code());
        SshTransportCodec.writeString(buf, serviceName);
        buf.flip();
        byte[] payload = new byte[buf.remaining()];
        buf.get(payload);
        sendPacket(payload);
    }

    @Override
    public void close() throws IOException {
        if (closed.compareAndSet(false, true)) {
            if (handle != null) {
                try { handle.close(); }
                catch (Exception e) { LOG.debug("Error closing transport handle", e); }
            }
        }
    }

    private String negotiate(List<String> localList, List<String> remoteList, String type) {
        // [FREEZE-F7] RFC 4253 §7.1: for EVERY category (kex, host key, ciphers,
        // MACs, ...) "The first algorithm on the CLIENT's name-list that is also
        // on the server's name-list MUST be chosen." The client's preference
        // order decides — both sides compute the same result.
        // negotiateAlgorithms(local, remote) is called with local = the calling
        // side, so the client's list is `localList` when acting as client and
        // `remoteList` when acting as server. Iterating the local list (the old
        // behavior) made server and client pick DIFFERENT algorithms whenever
        // their preference orders disagreed (e.g. MINA prefers curve25519 first,
        // this server's default list has ecdh-sha2-nistp256 first) → KEX mismatch.
        List<String> clientList = isServer ? remoteList : localList;
        List<String> serverList = isServer ? localList : remoteList;
        for (String alg : clientList) {
            if (serverList.contains(alg)) {
                return alg;
            }
        }
        throw new IllegalStateException("No common " + type + " algorithm found. Client: " + clientList + ", Server: " + serverList);
    }

    private String readLine() throws IOException {
        StringBuilder sb = new StringBuilder();
        int ch;
        while ((ch = in.read()) != -1) {
            if (ch == '\n') {
                if (!sb.isEmpty() && sb.charAt(sb.length() - 1) == '\r') {
                    sb.setLength(sb.length() - 1);
                }
                return sb.toString();
            }
            sb.append((char) ch);
            if (sb.length() > SshVersion.MAX_VERSION_LENGTH) {
                throw new IOException("Version string too long");
            }
        }
        return sb.isEmpty() ? null : sb.toString();
    }

    private byte[] readExact(int length) throws IOException {
        byte[] buf = new byte[length];
        int offset = 0;
        while (offset < length) {
            int remaining = length - offset;
            int n = in.read(buf, offset, remaining);
            if (n == -1) {
                throw new IOException("Unexpected end of stream");
            }
            offset += n;
        }
        return buf;
    }
}
