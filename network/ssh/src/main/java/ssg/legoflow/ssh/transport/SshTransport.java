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
    // SSH message types
    private static final byte MSG_KEX_ECDH_INIT = 30;
    private static final byte MSG_KEX_ECDH_REPLY = 31;
    private static final byte MSG_KEXDH_INIT = 34;
    private static final byte MSG_KEXDH_REPLY = 33;
    private static final byte MSG_NEWKEYS = 21;

    private final Socket socket;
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

    // Sequence numbers for cipher
    private long cipherSequenceClientToServer = 0;
    private long cipherSequenceServerToClient = 0;
    private boolean kexPhaseComplete = false; // True after NEWKEYS exchange completes

    /**
     * Creates a new SSH transport layer over an existing socket.
     */
    public SshTransport(Socket socket, boolean isServer) throws IOException {
        this.socket = Objects.requireNonNull(socket, "socket");
        socket.setTcpNoDelay(true);
        socket.setSoTimeout(10000);
        this.in = socket.getInputStream();
        this.out = socket.getOutputStream();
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
     * <p>During KEX (no cipher), manually parses the unencrypted packet format.
     * After cipher is established, delegates to {@link SshTransportCodec#decode}
     * which handles decryption, MAC verification, and packet reconstruction.
     */
    public byte[] readPacket() throws IOException {
        LOG.debug("[READ-PACKET ENTER] isServer={} cipher={}", isServer,
                codec.getDecodeCipher() != null ? codec.getDecodeCipher().name() : "none");
        readLock.lock();
        try {
            // If cipher is active, use codec.decode() which handles decryption
            boolean hasCipher = codec.getDecodeCipher() != null;
            if (hasCipher) {
                LOG.debug("[READ-PACKET] Using codec.decode() with cipher");
                byte[] wireData = readWirePacket();
                byte[] decoded = codec.decode(wireData);
                // codec.decode() already extracts and returns the payload
                // No need to parse pktLen prefix again
                LOG.debug("[READ-PACKET] Decoded message type={}, len={}", decoded[0] & 0xFF, decoded.length);
                return decoded;
            }

            // No cipher: manually parse KEX packet format
            // Format: [packet_length:4][padding_length:1][padding][message][padding]
            byte[] prefix = readExact(4);
            int packetLength = ByteBuffer.wrap(prefix).getInt();

            byte[] paddingLenBytes = readExact(1);
            int paddingLength = paddingLenBytes[0] & 0xFF;

            int remainingLength = packetLength - 1;
            byte[] payload = readExact(remainingLength);

            int payloadLength = remainingLength - paddingLength;
            byte[] message = Arrays.copyOfRange(payload, 0, payloadLength);
            LOG.debug("[READ-PACKET] Message type: {} length={}", message[0] & 0xFF, message.length);
            return message;
        } finally {
            readLock.unlock();
        }
    }

    /**
     * Reads raw wire bytes for a packet when cipher is active.
     * Wire format for AEAD: [plaintext_pktLen:4][encrypted_data][tag]
     * Wire format for non-AEAD: [pktLen:4][encrypted_data][mac]
     */
    private byte[] readWirePacket() throws IOException {
        int aeadTagLen = codec.aeadTagLength();
        int macLen = codec.macLength();
        boolean isAead = codec.getDecodeCipher() != null && codec.getDecodeCipher().isAead();

        // Read 4-byte plaintext pktLen prefix
        byte[] prefix = readExact(4);
        int packetLength = ByteBuffer.wrap(prefix).getInt();
        LOG.debug("[READ-WIRE] packetLength={} aead={} tagLen={} macLen={}", packetLength, isAead, aeadTagLen, macLen);

        // Read the rest: encrypted data + tag/mac
        int wirePayloadLen = packetLength + aeadTagLen + macLen;
        byte[] wireData = new byte[4 + wirePayloadLen];
        System.arraycopy(prefix, 0, wireData, 0, 4);
        readExactInto(wireData, 4, wirePayloadLen);
        dumpWire("RCV", wireData); // TEMP: interop debug, remove in Phase D
        return wireData;
    }

    /** TEMP interop debug: append raw wire bytes to /tmp/lego-wire-dump.log. Remove in Phase D. */
    private static final java.util.concurrent.atomic.AtomicBoolean WIRE_DUMP_INIT = new java.util.concurrent.atomic.AtomicBoolean(false);
    private static void dumpWire(String dir, byte[] data) {
        try {
            if (WIRE_DUMP_INIT.compareAndSet(false, true)) {
                java.nio.file.Files.write(java.nio.file.Path.of("/tmp/lego-wire-dump.log"),
                        new byte[0]);
            }
            StringBuilder sb = new StringBuilder(dir).append(" len=").append(data.length).append(":");
            for (byte b : data) sb.append(String.format("%02x", b & 0xFF));
            sb.append('\n');
            java.nio.file.Files.writeString(java.nio.file.Path.of("/tmp/lego-wire-dump.log"),
                    sb.toString(), java.nio.file.StandardOpenOption.APPEND);
        } catch (IOException ignored) { }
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

    private int sendCount = 0;

    public void sendPacket(byte[] payload) throws IOException {
        sendCount++;
        int callNum = sendCount;
        writeLock.lock();
        try {
            // RFC 8701: Strict KEX requires BOTH sides to advertise support
            // - Client advertises kex-strict-c-v00@openssh.com
            // - Server advertises kex-strict-s-v00@openssh.com
            // When both present, KEXDH_INIT/KEXDH_REPLY use padding_length=0
            // KEXINIT uses normal padding (padding_length=5) even in strict KEX mode
            boolean clientAdvertisesStrictKex = localKexInit != null && localKexInit.kexAlgorithms().stream()
                    .anyMatch(a -> a.contains("kex-strict-c-v00@openssh.com"));
            boolean serverAdvertisesStrictKex = remoteKexInit != null && remoteKexInit.kexAlgorithms().stream()
                    .anyMatch(a -> a.contains("kex-strict-s-v00@openssh.com"));
            boolean strictKex = clientAdvertisesStrictKex && serverAdvertisesStrictKex;
            if (remoteKexInit != null) {
            }

            // For AEAD ciphers (AES-GCM), codec.encode() handles packet building
            // For non-AEAD ciphers, build packet here
            if (codec.getEncodeCipher() != null && codec.getEncodeCipher().isAead()) {
                // AEAD: codec builds the full packet with wire prefix, normal RFC 4253 §6 padding
                byte[] packet = codec.encode(payload);
                dumpWire("SND", packet); // TEMP: interop debug, remove in Phase D
                out.write(packet);
                out.flush();
                return;
            }

            // Build SSH packet: [packet_length:4][padding_length:1][payload][padding]
            // RFC 4253: packet_length must be a multiple of the cipher block size
            // For unencrypted packets, block size = 8
            // packet_length = 1 (padding_length byte) + payloadLen + paddingLen
            // wire_length = 4 (length field) + packet_length
            // So: (4 + packet_length) % 8 == 0, which means packet_length % 8 == 4
            int payloadLen = payload.length;
            // Calculate padding to achieve 8-byte wire alignment
            // We need: (5 + payloadLen + paddingLen) % 8 == 0
            int paddingLen = (8 - ((5 + payloadLen) % 8)) % 8;
            if (paddingLen < 4) {
                paddingLen += 8;
            }
            int packetLength = 1 + payloadLen + paddingLen;
            LOG.debug("[SEND-PACKET] payloadLen={} paddingLen={} packetLength={} wireLen={}",
                payloadLen, paddingLen, packetLength, 4 + packetLength);
            LOG.debug("[SEND-PACKET] payload hex={}", bytesToHex2(payload, Math.min(64, payload.length)));

            // NOTE (FROZEN, see doc/plans/claude-fixes/WIP.md FREEZE-F2): strict KEX
            // (kex-strict-*-v00@openssh.com) does NOT change packet sizes. There is no
            // fixed/384-byte packet requirement (prior "RFC 8701" citations were invalid —
            // RFC 8701 is a TLS document). All packets use normal RFC 4253 §6 padding.
            // Strict KEX only affects message ordering and sequence-number reset.

            byte[] packet = new byte[4 + packetLength];
            java.nio.ByteBuffer.wrap(packet).putInt(packetLength);
            packet[4] = (byte) paddingLen;
            System.arraycopy(payload, 0, packet, 5, payloadLen);
            // Fill remaining bytes with random data (required by RFC 8701 strict KEX)
            // Even when paddingLen=0, there may be bytes after the payload up to packetLength
            for (int i = 5 + payloadLen; i < 4 + packetLength; i++) {
                packet[i] = (byte) new java.security.SecureRandom().nextInt(256);
            }


            // Encrypt if needed
            if (codec.getEncodeCipher() != null) {
                packet = codec.encode(packet);
            }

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

    public byte[] readPacketWithDebug() throws IOException {
        return readPacket();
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

            // Build and send KEXDH_INIT
            // RFC 5656 format: SSH_MSG_KEX_ECDH_INIT (30)
            //   string EC_point (local public value)
            // Per RFC 8701 strict KEX, padded to 388 bytes if advertised
            byte[] kexInitMsg = buildKexInitMessage(kexAlgo, e);
            sendPacket(kexInitMsg);
            out.flush();
            // Read KEXDH_REPLY: [MSG][hostKey][serverPublicValue][signature]
            // MUST wait for server response before sending anything else
            // During strict KEX, server may send SSH_MSG_IGNORE before KEXDH_REPLY
            byte[] serverReply = readPacketSkipIgnore();
            int msgType = serverReply[0] & 0xFF;
            if (msgType == 1) {
                // SSH_MSG_DISCONNECT
                java.nio.ByteBuffer discBuf = java.nio.ByteBuffer.wrap(serverReply);
                discBuf.get(); // skip message type
                int reasonCode = discBuf.getInt();
                String description = SshTransportCodec.readString(discBuf);
                String lang = SshTransportCodec.readString(discBuf);
                throw new IOException("Server disconnected: " + description);
            }
            // Check for other error messages
            if (msgType == 4) {
                // SSH_MSG_UNIMPLEMENTED
                throw new IOException("Server sent UNIMPLEMENTED");
            }
            if (msgType == 6) {
                // SSH_MSG_DEBUG
                java.nio.ByteBuffer debugBuf = java.nio.ByteBuffer.wrap(serverReply);
                debugBuf.get(); // skip message type
                boolean alwaysDisplay = debugBuf.get() != 0;
                int msgLen = debugBuf.getInt();
                byte[] msgBytes = new byte[msgLen];
                debugBuf.get(msgBytes);
                String msg = new String(msgBytes, "UTF-8");
                int langLen = debugBuf.getInt();
                byte[] langBytes = new byte[langLen];
                debugBuf.get(langBytes);
                String lang = new String(langBytes, "UTF-8");
                throw new IOException("Server sent DEBUG: " + msg);
            }
            if (msgType != 31) {
                // SSH_MSG_KEX_ECDH_REPLY
                throw new IOException("Expected SSH_MSG_KEX_ECDH_REPLY (31), got " + msgType);
            }

            // Parse server reply
            ByteBuffer replyBuf = ByteBuffer.wrap(serverReply);
            replyBuf.get(); // skip message type
            byte[] hostKeyBlob = SshTransportCodec.readBinary(replyBuf);
            byte[] f = SshTransportCodec.readBinary(replyBuf);
            byte[] signature = SshTransportCodec.readBinary(replyBuf);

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
            // Note: AEAD ciphers handle authentication internally, no separate MAC needed
            // OpenSSH resets sequence numbers to 3 after NEWKEYS (KEXDH_INIT=0, KEXDH_REPLY=1, NEWKEYS=2)
            codec.resetSequenceNumbers();
            // Set codec sequence numbers to 3 (not 0) to match OpenSSH behavior
            codec.setOutputSequenceNumber(0);
            codec.setInputSequenceNumber(0);
            cipherSequenceClientToServer = 0;
            cipherSequenceServerToClient = 0;
            kexPhaseComplete = true;

            LOG.info("Client: key exchange completed");
        } catch (Exception e) {
            LOG.error("[CLIENT-KEX] ERROR: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            e.printStackTrace();
            disconnect(11, "key exchange failed: " + e.getMessage());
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

            // Read KEXDH_INIT: [MSG][clientPublicValue]
            byte[] clientInit = readPacket();
            int msgType = clientInit[0] & 0xFF;
            if (msgType != 30) {
                disconnect(11, "expected KEX_ECDH_INIT, got " + msgType);
                throw new IOException("Expected KEX_ECDH_INIT, got " + msgType);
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

            // Build KEXDH_REPLY: [MSG][hostKey][f][signature]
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

            // Send NEWKEYS
            codec.resetSequenceNumbers();
            cipherSequenceClientToServer = 0;
            cipherSequenceServerToClient = 0;
            sendNewKeys();
            readPacket(); // Wait for client NEWKEYS with no cipher
            // Now switch to new cipher for subsequent messages
            if (encodeCipher != null) {
                codec.setEncodeCipher(encodeCipher);
                codec.setEncodeKeyAndIV(keyServerToClient, ivServerToClient);
            }
            if (decodeCipher != null) {
                codec.setDecodeCipher(decodeCipher);
                codec.setDecodeKeyAndIV(keyClientToServer, ivClientToServer);
            }
            codec.resetSequenceNumbers();
            cipherSequenceClientToServer = 0;
            cipherSequenceServerToClient = 0;
            // Reset cipher sequence numbers too
            if (encodeCipher != null) {
                encodeCipher.setSequenceNumber(0);
            }
            if (decodeCipher != null) {
                decodeCipher.setSequenceNumber(0);
            }
            LOG.info("Server: key exchange completed");
        } catch (Exception e) {
            LOG.error("[SERVER-KEX] ERROR: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            disconnect(11, "key exchange failed: " + e.getMessage());
            throw new IOException("Key exchange failed", e);
        }
    }

    /** Builds KEXDH_INIT or KEXECDH_INIT message with the client's public value.
     * <p>Frozen format (see doc/plans/claude-fixes/WIP.md, FREEZE-F1):
     * <ul>
     *   <li>RFC 5656 §3.1 / RFC 8731: SSH_MSG_KEX_ECDH_INIT (30) = byte type + string Q_C,
     *       where Q_C is the client's ephemeral public key itself (uncompressed EC point
     *       for ECDH curves; 32-byte raw x25519 key for curve25519).
     *       There is NO kex_algo field and NO nested length prefix.</li>
     *   <li>RFC 4253 §8 / §3.4: SSH_MSG_KEXDH_INIT (34) = byte type + mpint e.</li>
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

    /** Builds KEXDH_REPLY or KEXECDH_REPLY message with host key, server public value, and signature. */
    private byte[] buildKexReplyMessage(KexAlgorithm kexAlgo, byte[] hostKeyBlob, byte[] serverPublicKey, byte[] exchangeHash) throws IOException {
        if (serverHostKey == null) {
            throw new IOException("No host key configured for key exchange");
        }

        ByteBuffer buf = ByteBuffer.allocate(256 + hostKeyBlob.length + serverPublicKey.length);
        if (kexAlgo.name().contains("ecdh")) {
            buf.put(MSG_KEX_ECDH_REPLY);
        } else if (kexAlgo.name().contains("curve25519")) {
            buf.put(MSG_KEX_ECDH_REPLY);
        } else {
            buf.put(MSG_KEXDH_REPLY);
        }
        SshTransportCodec.writeBinary(buf, hostKeyBlob);
        SshTransportCodec.writeBinary(buf, serverPublicKey);

        // Sign the exchange hash to prove host key ownership (per RFC 4253 §8)
        byte[] signature = serverHostKey.sign(exchangeHash);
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
                boolean isAead = c2sCipher.name().contains("gcm") || c2sCipher.name().contains("chacha20");
                if (!isAead) {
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

                LOG.debug("[KEY-derive]KEY-derive] C2S key=" + bytesToHex(keyC2S) + " IV=" + bytesToHex(c2sIv));
                LOG.debug("[KEY-derive]KEY-derive] S2C key=" + bytesToHex(keyS2C) + " IV=" + bytesToHex(s2cIv));
                LOG.debug("Key derivation: keyC2S={}B keyS2C={}B ivC2S={}B ivS2C={}B macC2S={}B macS2C={}B",
                    keyC2S.length, keyS2C.length, c2sIv.length, s2cIv.length,
                    macC2S.length, macS2C.length);
                LOG.info("[KEX] C2S key={} IV={} S2C key={} IV={}",
                    bytesToHex(keyC2S), bytesToHex(c2sIv), bytesToHex(keyS2C), bytesToHex(s2cIv));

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
                    System.out.println("[SERVER-KEX] Setting server ciphers: encode=S2C key=" + java.util.Arrays.toString(keyS2C) + " decode=C2S key=" + java.util.Arrays.toString(keyC2S));
                } else {
                    // Client: encode with c2s cipher, decode with s2c cipher
                    codec.setEncodeCipher(c2sCipher);
                    codec.setEncodeKeyAndIV(keyC2S, c2sIv); // FIX: Set encode key for C2S
                    encodeCipher = c2sCipher;
                    // Don't set decode cipher yet - we need to receive server's NEWKEYS with old cipher first
                    codec.setDecodeKeyAndIV(keyS2C, s2cIv);
                    pendingDecodeCipher = s2cCipher; // Store for later
                    decodeCipher = null;
                    System.out.println("[CLIENT-KEX] Setting client ciphers: encode=C2S key=" + java.util.Arrays.toString(keyC2S) + " decode=S2C key=" + java.util.Arrays.toString(keyS2C));
                }

                LOG.info("Cipher/MAC setup: c2s={}, s2c={}, AEAD={}, keyC2S={}B, encodeCipher={} decodeCipher={}",
                        cipherClientToServer, cipherServerToClient, c2sCipher.isAead(), keyC2S.length,
                        codec.getEncodeCipher() != null ? codec.getEncodeCipher().name() + "@" + System.identityHashCode(codec.getEncodeCipher()) : "null",
                        codec.getDecodeCipher() != null ? codec.getDecodeCipher().name() + "@" + System.identityHashCode(codec.getDecodeCipher()) : "null");
            } catch (Exception e) {
                LOG.error("Failed to setup cipher/MAC", e);
                throw new RuntimeException("Failed to setup cipher/MAC", e);
            }
        }

        // Create and configure MACs \u2014 skip for AEAD ciphers
        boolean isAead = false;
        SshCipher s2c = codec.getDecodeCipher();
        if (s2c != null && s2c.isAead()) isAead = true;

        if (macClientToServer != null && !macClientToServer.equals("none") && !isAead) {
            codec.setEncodeMac(MacFactory.create(macClientToServer));
            codec.setDecodeMac(MacFactory.create(macServerToClient));
        } else if (macClientToServer != null && !macClientToServer.equals("none") && isAead) {
            LOG.info("AEAD cipher detected, MAC handled by cipher");
        } else {
            LOG.debug("MAC: none or null");
        }

        // Reset sequence numbers (critical for AEAD ciphers)
        codec.resetSequenceNumbers();
        cipherSequenceClientToServer = 0;
        cipherSequenceServerToClient = 0;
        LOG.debug("Cipher/MAC setup complete, seq nums reset");
    }

    private static int macKeyLength(String macName) {
        if (macName == null) return 0;
        // AEAD ciphers (AES-GCM) don't use separate MAC keys
        if (macName.contains("gcm")) return 0;
        if (macName.contains("sha256")) return 32;
        if (macName.contains("sha512")) return 64;
        return 20; /* default for sha1 and unknown */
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
            try { socket.close(); } catch (IOException e) { LOG.debug("Error closing socket", e); }
        }
    }

    private String negotiate(List<String> clientList, List<String> serverList, String type) {
        // Per RFC 4253 §7.1, the SERVER chooses the algorithm.
        // For client-side: use server's preference order (serverList).
        // For server-side: use server's preference order (local list when isServer=true).
        // Always use the LOCAL side's preference (the side calling this method).
        // In negotiateAlgorithms(), 'local' is the calling side, 'remote' is the peer.
        // We need to use the LOCAL side's preference, which is 'clientList' for client
        // and 'serverList' for server. But since this method is called with
        // negotiate(local, remote), we should iterate over 'clientList' (local).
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
        LOG.debug("[READ-EXACT ENTER] length=" + length + " socket=" + socket + " available=" + in.available());
        byte[] buf = new byte[length];
        int offset = 0;
        while (offset < length) {
            int remaining = length - offset;
            LOG.debug("[READ-EXACT] reading " + remaining + "B at offset=" + offset);
            int n = in.read(buf, offset, remaining);
            LOG.debug("[READ-EXACT] got " + n + "B");
            if (n == -1) {
                throw new IOException("Unexpected end of stream");
            }
            offset += n;
        }
        LOG.debug("[READ-EXACT COMPLETE] read " + length + "B");
        return buf;
    }

    private boolean decodeCipherIsPayloadOnly() {
        SshCipher c = codec.getDecodeCipher();
        return c != null && c.isPayloadOnly();
    }

    private static String bytesToHex(byte[] data) {
        StringBuilder sb = new StringBuilder();
        for (byte b : data) sb.append(String.format("%02x ", b));
        return sb.toString().trim();
    }

    private static String bytesToHex2(byte[] data, int maxBytes) {
        StringBuilder sb = new StringBuilder();
        int len = Math.min(data.length, maxBytes);
        for (int i = 0; i < len; i++) sb.append(String.format("%02x ", data[i]));
        return sb.toString().trim();
    }
}
