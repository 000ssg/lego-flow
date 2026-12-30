package ssg.legoflow.http3.quic;

import org.junit.jupiter.api.Test;
import ssg.legoflow.http3.transport.QuicDatagramSink;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The C4 live datagram path: the golden-pinned primitives (C1 codec,
 * C2 protection, C3 TLS 1.3) composed by {@link QuicUdpEndpoint}
 * running over REAL loopback UDP — full handshake, 1-RTT stream data,
 * and the RFC 9002 loss-recovery branches (retransmission, PTO,
 * congestion gate) pinned with deterministic clocks and injected
 * datagram loss (no sleep stimuli — the timing branches ride explicit
 * clock values, the E2E budgets ride the D-38 30 s scale).
 */
class QuicUdpEndpointTest {

    /** The D-38 service-branch scale for the positive-path latches. */
    private static final long BUDGET_MS = 30_000;

    // ------------------------------------------------------------------
    // Fixtures (shared with the C3 suites)
    // ------------------------------------------------------------------

    private static X509Certificate cert() {
        try (InputStream in = QuicUdpEndpointTest.class
                .getResourceAsStream("/ssg/legoflow/http3/quic/cert.der")) {
            return (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(in);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static PrivateKey key() {
        try (InputStream in = QuicUdpEndpointTest.class
                .getResourceAsStream("/ssg/legoflow/http3/quic/key.pk8")) {
            return KeyFactory.getInstance("EC")
                    .generatePrivate(new java.security.spec.PKCS8EncodedKeySpec(in.readAllBytes()));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static QuicSettings settings() {
        return new QuicSettings(30_000, 65_527, 1_000_000, 1_000_000, 1_000_000,
                1_000_000, 100, 100, 3, 25, false, 2);
    }

    /** Bounded condition poll (diagnostic drains — the protocol assertions are latched). */
    private static void awaitCondition(Supplier<Boolean> condition, long timeoutMs)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (!condition.get()) {
            if (System.nanoTime() > deadline) {
                return;
            }
            LockSupport.parkNanos(1_000_000L);
        }
    }

    // ------------------------------------------------------------------
    // Loopback rig
    // ------------------------------------------------------------------

    /**
     * One leg of the loopback rig: a non-blocking bound
     * {@link DatagramChannel} + a pump virtual thread feeding the
     * handler with every received datagram (the branch's receive loop
     * shape — the endpoint core never touches the channel itself).
     */
    private static final class Loop {
        final DatagramChannel channel;
        final AtomicBoolean open = new AtomicBoolean(true);
        final Thread pump;
        volatile java.util.function.BiConsumer<ByteBuffer, SocketAddress> handler;

        Loop() throws IOException {
            channel = DatagramChannel.open();
            channel.configureBlocking(false);
            channel.bind(new InetSocketAddress("127.0.0.1", 0));
            pump = Thread.ofVirtual().name("quic-test-pump").start(() -> {
                var buf = ByteBuffer.allocate(65_536);
                while (open.get()) {
                    SocketAddress sender = null;
                    try {
                        sender = channel.receive(buf);
                    } catch (IOException e) {
                        if (!open.get()) {
                            break;
                        }
                    }
                    if (sender == null) {
                        LockSupport.parkNanos(100_000L); // parkNanos never throws
                        if (Thread.interrupted() || !open.get()) {
                            break;
                        }
                        continue;
                    }
                    buf.flip();
                    try {
                        handler.accept(buf, sender);
                    } catch (RuntimeException e) {
                        // A bad datagram must not kill the pump (the
                        // endpoint discards internally; this is the
                        // demux layer's catch-all).
                    }
                    buf.clear();
                }
            });
        }

        InetSocketAddress local() {
            try {
                return (InetSocketAddress) channel.getLocalAddress();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        QuicDatagramSink sink() {
            return (data, to) -> {
                try {
                    channel.send(data, to);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            };
        }

        void close() {
            open.set(false);
            try {
                channel.close();
            } catch (IOException ignored) {
            }
        }
    }

    /** The client's original DCID as carried by its first Initial packet. */
    private static byte[] initialDcid(ByteBuffer datagram) {
        var b = datagram.duplicate();
        int b0 = b.get() & 0xFF;
        if ((b0 & 0x80) == 0 || ((b0 >> 4) & 0x03) != 0x00) {
            throw new IllegalStateException("Not an Initial packet: 0x" + Integer.toHexString(b0));
        }
        b.position(5);
        int len = b.get() & 0xFF;
        byte[] dcid = new byte[len];
        b.get(dcid);
        return dcid;
    }

    // ------------------------------------------------------------------
    // E2E: full handshake + 1-RTT stream data over real loopback UDP
    // ------------------------------------------------------------------

    @Test
    void fullHandshakeAndStreamDataOverLoopbackUdp() throws Exception {
        var cert = cert();
        var settings = settings();

        var serverLoop = new Loop();
        var clientLoop = new Loop();
        try {
            var serverAddr = serverLoop.local();
            var serverEndpoint = new AtomicReference<QuicUdpEndpoint>();
            var serverHandshake = new CountDownLatch(1);
            var clientHandshake = new CountDownLatch(1);
            var requestReceived = new CountDownLatch(1);
            var responseReceived = new CountDownLatch(1);
            var serverRequest = new StringBuilder();
            var clientResponse = new StringBuilder();
            var serverCloseCode = new AtomicReference<Long>();
            var clientCloseCode = new AtomicReference<Long>();

            serverLoop.handler = (buf, sender) -> {
                var endpoint = serverEndpoint.get();
                if (endpoint == null) {
                    synchronized (serverEndpoint) {
                        endpoint = serverEndpoint.get();
                        if (endpoint == null) {
                            var odcid = initialDcid(buf);
                            endpoint = QuicUdpEndpoint.server(odcid, settings, serverLoop.sink(),
                                    new X509Certificate[]{cert}, key(), false);
                            endpoint.setOnHandshakeComplete(e -> serverHandshake.countDown());
                            endpoint.setStreamListener(d -> {
                                serverRequest.append(new String(d.data(), StandardCharsets.UTF_8));
                                if (d.fin()) {
                                    requestReceived.countDown();
                                    serverEndpoint.get().sendStreamData(0,
                                            ("pong: " + serverRequest).getBytes(StandardCharsets.UTF_8), true);
                                }
                            });
                            endpoint.setOnClose(serverCloseCode::set);
                            serverEndpoint.set(endpoint);
                            endpoint.start();
                        }
                    }
                }
                endpoint.onDatagram(buf, sender);
            };

            var client = QuicUdpEndpoint.client(
                    new InetSocketAddress("localhost", serverAddr.getPort()), settings, clientLoop.sink(),
                    QuicTls13Trust.pinned(cert), List.of("h3"));
            client.setOnHandshakeComplete(e -> clientHandshake.countDown());
            client.setStreamListener(d -> {
                clientResponse.append(new String(d.data(), StandardCharsets.UTF_8));
                if (d.fin()) {
                    responseReceived.countDown();
                }
            });
            client.setOnClose(clientCloseCode::set);
            clientLoop.handler = (buf, sender) -> client.onDatagram(buf, sender);

            client.start();

            // The handshake completes in a few loopback RTTs; the 30 s
            // scale outlasts any CI-load stall regime.
            assertThat(clientHandshake.await(BUDGET_MS, TimeUnit.MILLISECONDS))
                    .as("client handshake completed").isTrue();
            client.sendStreamData(0, "hello quic".getBytes(StandardCharsets.UTF_8), true);
            assertThat(responseReceived.await(BUDGET_MS, TimeUnit.MILLISECONDS))
                    .as("response delivered").isTrue();
            assertThat(serverHandshake.await(BUDGET_MS, TimeUnit.MILLISECONDS))
                    .as("server handshake completed").isTrue();
            assertThat(requestReceived.await(1, TimeUnit.SECONDS))
                    .as("request delivered").isTrue();

            var server = serverEndpoint.get();
            assertThat(server).isNotNull();
            // Negotiation symmetry.
            assertThat(client.negotiatedAlpn()).isEqualTo("h3");
            assertThat(server.negotiatedAlpn()).isEqualTo("h3");
            assertThat(client.negotiatedCipherSuite()).isNotNull();
            assertThat(client.negotiatedCipherSuite()).isEqualTo(server.negotiatedCipherSuite());
            // Payload round trip.
            assertThat(serverRequest.toString()).isEqualTo("hello quic");
            assertThat(clientResponse.toString()).isEqualTo("pong: hello quic");
            // Neither side closed.
            assertThat(clientCloseCode.get()).isNull();
            assertThat(serverCloseCode.get()).isNull();
            // The ACK round trip drained the in-flight application packets.
            awaitCondition(() -> client.lossDetection()
                            .trackedPacketCount(QuicLossDetection.PacketNumberSpace.APPLICATION_DATA) == 0,
                    5_000);
            awaitCondition(() -> server.lossDetection()
                            .trackedPacketCount(QuicLossDetection.PacketNumberSpace.APPLICATION_DATA) == 0,
                    5_000);
            assertThat(client.lossDetection().trackedPacketCount(
                            QuicLossDetection.PacketNumberSpace.APPLICATION_DATA))
                    .as("client in-flight application packets drained by the server's ACK")
                    .isZero();
            client.close();
            server.close();
        } finally {
            clientLoop.close();
            serverLoop.close();
        }
    }

    // ------------------------------------------------------------------
    // E2E: a dropped handshake flight recovers through the loss path
    // ------------------------------------------------------------------

    @Test
    void droppedServerPostFlightRecoversThroughRetransmission() throws Exception {
        var cert = cert();
        var settings = settings();

        var serverLoop = new Loop();
        var clientLoop = new Loop();
        try {
            var serverAddr = serverLoop.local();
            var serverEndpoint = new AtomicReference<QuicUdpEndpoint>();
            var clientHandshake = new CountDownLatch(1);
            var responseReceived = new CountDownLatch(1);
            var clientResponse = new StringBuilder();
            // Drop exactly the FIRST server Handshake packet (the post-
            // ServerHello flight) — the client must PTO-probe and the
            // server must retransmit for the handshake to complete.
            var dropsLeft = new AtomicInteger(1);

            serverLoop.handler = (buf, sender) -> {
                var endpoint = serverEndpoint.get();
                if (endpoint == null) {
                    synchronized (serverEndpoint) {
                        endpoint = serverEndpoint.get();
                        if (endpoint == null) {
                            var odcid = initialDcid(buf);
                            QuicDatagramSink sink = serverLoop.sink();
                            QuicDatagramSink droppingSink = (data, to) -> {
                                int b0 = data.get(data.position()) & 0xFF;
                                // Handshake long header: 0x80|0x40|0x20 | pnl
                                if ((b0 & 0xF0) == 0xE0 && dropsLeft.getAndDecrement() >= 0) {
                                    return; // drop it
                                }
                                sink.send(data, to);
                            };
                            endpoint = QuicUdpEndpoint.server(odcid, settings, droppingSink,
                                    new X509Certificate[]{cert}, key(), false);
                            endpoint.setStreamListener(d -> {
                                if (d.fin()) {
                                    serverEndpoint.get().sendStreamData(0,
                                            "recovered".getBytes(StandardCharsets.UTF_8), true);
                                }
                            });
                            serverEndpoint.set(endpoint);
                            endpoint.start();
                        }
                    }
                }
                endpoint.onDatagram(buf, sender);
            };

            var client = QuicUdpEndpoint.client(
                    new InetSocketAddress("localhost", serverAddr.getPort()), settings, clientLoop.sink(),
                    QuicTls13Trust.pinned(cert), List.of("h3"));
            client.setOnHandshakeComplete(e -> clientHandshake.countDown());
            client.setStreamListener(d -> {
                clientResponse.append(new String(d.data(), StandardCharsets.UTF_8));
                if (d.fin()) {
                    responseReceived.countDown();
                }
            });
            clientLoop.handler = (buf, sender) -> client.onDatagram(buf, sender);

            client.start();
            assertThat(clientHandshake.await(BUDGET_MS, TimeUnit.MILLISECONDS))
                    .as("handshake completed despite the dropped post-ServerHello flight")
                    .isTrue();
            client.sendStreamData(0, "after-loss".getBytes(StandardCharsets.UTF_8), true);
            assertThat(responseReceived.await(BUDGET_MS, TimeUnit.MILLISECONDS)).isTrue();
            assertThat(clientResponse.toString()).isEqualTo("recovered");
            // The drop was actually consumed (the sink dropped one datagram).
            assertThat(dropsLeft.get()).isLessThan(0);
            client.close();
            var server = serverEndpoint.get();
            if (server != null) {
                server.close();
            }
        } finally {
            clientLoop.close();
            serverLoop.close();
        }
    }

    // ------------------------------------------------------------------
    // In-process pair: the same live path with a cross-wired sink —
    // the handshake and the 1-RTT exchange run end to end, no sockets
    // (the unit-scale counterpart of the loopback rig)
    // ------------------------------------------------------------------

    private static final class InProcessPair {
        static final InetSocketAddress CLIENT_ADDR = new InetSocketAddress("127.0.0.1", 1);
        /** The dial name — "localhost" matches the fixture cert's SAN (an IP
     * literal would have to be an iPAddress SAN, RFC 6125 §7). */
    static final InetSocketAddress SERVER_ADDR = new InetSocketAddress("localhost", 2);

        final QuicUdpEndpoint client;
        /** Created by {@link #wire()} — the server needs the client's ODCID. */
        QuicUdpEndpoint server;
        final java.util.concurrent.LinkedBlockingDeque<ByteBuffer> clientOut = new java.util.concurrent.LinkedBlockingDeque<>();
        final java.util.concurrent.LinkedBlockingDeque<ByteBuffer> serverOut = new java.util.concurrent.LinkedBlockingDeque<>();

        InProcessPair(QuicTls13Trust trust) {
            this(trust, QuicUdpEndpoint.INITIAL_CID_LENGTH);
        }

        /** The client's local CID length (default 8; 4 = the quic-go shape). */
        InProcessPair(QuicTls13Trust trust, int clientCidLength) {
            this.client = QuicUdpEndpoint.client(SERVER_ADDR, settings(),
                    (data, to) -> clientOut.add(data.duplicate()), trust, List.of("h3"),
                    System::nanoTime, clientCidLength);
        }

        /**
         * Creates the server endpoint from the client's ODCID (the
         * Initial-key derivation input) and sends the client's first
         * flight.
         */
        void wire() {
            this.server = QuicUdpEndpoint.server(client.originalDcid(), settings(),
                    (data, to) -> serverOut.add(data.duplicate()),
                    new X509Certificate[]{cert()}, key(), false);
            client.sendInitialFlight();
        }

        /** Drains both directions until the condition holds (bounded by the D-38 scale). */
        void pumpUntil(Supplier<Boolean> done) throws InterruptedException {
            long deadline = System.nanoTime() + BUDGET_MS * 1_000_000L;
            while (!done.get()) {
                boolean progressed = false;
                ByteBuffer d;
                while ((d = clientOut.pollFirst()) != null) {
                    server.onDatagram(d, CLIENT_ADDR);
                    progressed = true;
                }
                while ((d = serverOut.pollFirst()) != null) {
                    client.onDatagram(d, SERVER_ADDR);
                    progressed = true;
                }
                if (!progressed) {
                    if (System.nanoTime() > deadline) {
                        var msg = "In-process pump timed out after " + BUDGET_MS + " ms\n"
                                + "  client: handshake=" + client.handshakeComplete()
                                + " open=" + client.isOpen()
                                + " initial=" + client.sentPacketCount(QuicLossDetection.PacketNumberSpace.INITIAL)
                                + " handshakeSpace=" + client.sentPacketCount(QuicLossDetection.PacketNumberSpace.HANDSHAKE)
                                + " app=" + client.sentPacketCount(QuicLossDetection.PacketNumberSpace.APPLICATION_DATA)
                                + " pending=" + client.pendingDataSize()
                                + "  server: handshake=" + server.handshakeComplete()
                                + " open=" + server.isOpen()
                                + " initial=" + server.sentPacketCount(QuicLossDetection.PacketNumberSpace.INITIAL)
                                + " handshakeSpace=" + server.sentPacketCount(QuicLossDetection.PacketNumberSpace.HANDSHAKE)
                                + " app=" + server.sentPacketCount(QuicLossDetection.PacketNumberSpace.APPLICATION_DATA)
                                + "  clientOut=" + clientOut.size() + " serverOut=" + serverOut.size();
                        throw new AssertionError(msg);
                    }
                    LockSupport.parkNanos(10_000L);
                }
            }
        }

        void pumpHandshake() throws InterruptedException {
            pumpUntil(() -> client.handshakeComplete() && server.handshakeComplete());
        }
    }

    @Test
    void fullHandshakeInProcessCrossWired() throws Exception {
        var pair = new InProcessPair(QuicTls13Trust.pinned(cert()));
        try {
            pair.wire();
            pair.pumpHandshake();
            assertThat(pair.client.negotiatedAlpn()).isEqualTo("h3");
            assertThat(pair.server.negotiatedAlpn()).isEqualTo("h3");
            assertThat(pair.client.negotiatedCipherSuite())
                    .isEqualTo(pair.server.negotiatedCipherSuite());

            var response = new StringBuilder();
            var done = new CountDownLatch(1);
            pair.client.setStreamListener(d -> {
                response.append(new String(d.data(), StandardCharsets.UTF_8));
                if (d.fin()) {
                    done.countDown();
                }
            });
            pair.server.setStreamListener(d -> {
                if (d.fin()) {
                    pair.server.sendStreamData(0, "ok".getBytes(StandardCharsets.UTF_8), true);
                }
            });
            pair.client.sendStreamData(0, "req".getBytes(StandardCharsets.UTF_8), true);
            pair.pumpUntil(() -> done.getCount() == 0);
            assertThat(response.toString()).isEqualTo("ok");
        } finally {
            pair.client.close();
            pair.server.close();
        }
    }

    @Test
    void congestionWindowGatesStreamDataAndDrainsOnAck() throws Exception {
        var pair = new InProcessPair(QuicTls13Trust.pinned(cert()));
        try {
            pair.wire();
            pair.pumpHandshake();

            var received = new StringBuilder();
            pair.server.setStreamListener(d -> received.append(new String(d.data(), StandardCharsets.UTF_8)));

            byte[] chunk = new byte[1_000];
            java.util.Arrays.fill(chunk, (byte) 1);
            // ~11 packets fit the 10×1200 B initial window; the rest must queue.
            for (int i = 0; i < 20; i++) {
                pair.client.sendStreamData(0, chunk, i == 19);
            }
            assertThat(pair.client.pendingDataSize())
                    .as("excess stream data queues behind the congestion window")
                    .isGreaterThan(0);

            // The server's ACKs credit the window (slow start) and drain the
            // queue. Wait on the DELIVERY, not the client's queue: the queue
            // empties one pump step before the drained packets land.
            pair.pumpUntil(() -> received.length() >= 20 * 1_000);
            assertThat(pair.client.pendingDataSize()).isZero();
            assertThat(received.length())
                    .as("all 20 KB of stream data arrived")
                    .isEqualTo(20 * 1_000);
            assertThat(received.toString().chars().allMatch(c -> c == 1)).isTrue();
        } finally {
            pair.client.close();
            pair.server.close();
        }
    }

    // ------------------------------------------------------------------
    // pnLen recovery: the bounded candidate search (pnLen is PROTECTED
    // in both header forms — rfc9000.txt §17.2)
    // ------------------------------------------------------------------

    @Test
    void pnLengthSearchRecoversTwoAndFourBytePacketNumbers() {
        var collected = new CopyOnWriteArrayList<ByteBuffer>();
        var client = QuicUdpEndpoint.client(InProcessPair.SERVER_ADDR, settings(),
                (data, to) -> collected.add(data.duplicate()),
                QuicTls13Trust.pinned(cert()), List.of("h3"));
        try {
            byte[] scid = new byte[]{9, 8, 7, 6, 5, 4, 3, 2};
            var keys = QuicKeySchedule.initialKeys(client.originalDcid(), false); // the server's send Initial
            var codec = new QuicPacketCodec(QuicPacketCodec.Mode.ENCODE);

            // (a) pn = 5 in a hand-built 4-byte field (the codec sizes
            // the field from the value; the bounded search must find
            // pnLen = 4). The PING is ack-eliciting: the client answers
            // with an ACK for the new largest.
            byte[] header = initialHeader(client.originalDcid(), scid, 4, 5, pingPayload(4).length);
            byte[] pingFrame = pingPayload(4); // pnLen 4 needs no padding
            var d1 = QuicPacketProtection.protect(QuicAead.Algorithm.AEAD_AES_128_GCM, keys,
                    header, header.length - 4, 4, true, 5, pingFrame);
            client.onDatagram(ByteBuffer.wrap(d1), InProcessPair.SERVER_ADDR);
            assertThat(client.isOpen()).as("4-byte pn field packet accepted").isTrue();
            assertThat(client.sentPacketCount(QuicLossDetection.PacketNumberSpace.INITIAL)).isEqualTo(1);

            // (b) pn = 300 → a 2-byte field straight from the codec (the
            // 1-byte PING rides a PADDING byte up to the §5.5 minimum
            // for pnLen = 2).
            var p2 = new QuicPacket(QuicPacketType.INITIAL, client.originalDcid(), scid,
                    QuicPacket.EMPTY, QuicPacket.EMPTY, List.of(), 300,
                    List.of(new QuicFrame.Ping(), new QuicFrame.Padding()));
            var m2 = codec.encodePacketMeta(p2);
            assertThat(m2.pnLength()).isEqualTo(2);
            var d2 = QuicPacketProtection.protect(QuicAead.Algorithm.AEAD_AES_128_GCM, keys,
                    m2.header(), m2.pnOffset(), m2.pnLength(), true, 300, m2.payload());
            client.onDatagram(ByteBuffer.wrap(d2), InProcessPair.SERVER_ADDR);
            assertThat(client.isOpen()).isTrue();
            assertThat(client.sentPacketCount(QuicLossDetection.PacketNumberSpace.INITIAL)).isEqualTo(2);

            // (c) the pn = 400 header (in-window, a new largest) protected
            // with the WRONG full pn (401): the reconstructed pn 400 gives
            // the wrong nonce — the AEAD tag fails every candidate and the
            // datagram is discarded: no ACK, no crash, no state change.
            byte[] h400 = initialHeader(client.originalDcid(), scid, 4, 400, pingFrame.length);
            var d3 = QuicPacketProtection.protect(QuicAead.Algorithm.AEAD_AES_128_GCM, keys,
                    h400, h400.length - 4, 4, true, 401, pingFrame);
            client.onDatagram(ByteBuffer.wrap(d3), InProcessPair.SERVER_ADDR);
            assertThat(client.isOpen()).isTrue();
            assertThat(client.sentPacketCount(QuicLossDetection.PacketNumberSpace.INITIAL)).isEqualTo(2);
        } finally {
            client.close();
        }
    }

    /** A minimal unprotected Initial header with a fixed pnLen (the pn field last). */
    private static byte[] initialHeader(byte[] dcid, byte[] scid, int pnLen, long pn, int payloadLen) {
        byte[] h = new byte[1 + 4 + 1 + dcid.length + 1 + scid.length + 1 + 1 + pnLen];
        int o = 0;
        h[o++] = (byte) (0x80 | 0x40 | (0 << 4) | (pnLen - 1)); // Initial, reserved 0
        h[o++] = 0;
        h[o++] = 0;
        h[o++] = 0;
        h[o++] = 1; // QUIC v1
        h[o++] = (byte) dcid.length;
        System.arraycopy(dcid, 0, h, o, dcid.length);
        o += dcid.length;
        h[o++] = (byte) scid.length;
        System.arraycopy(scid, 0, h, o, scid.length);
        o += scid.length;
        h[o++] = 0; // Token Length = 0
        // Length = pn + the (padded) payload + the 16-byte AEAD tag
        // (RFC 9000 §12.2: the protected payload includes the tag); a
        // 1-byte varint — any encoding is valid on the wire.
        h[o++] = (byte) (pnLen + payloadLen + QuicAead.TAG_LENGTH);
        for (int i = pnLen - 1; i >= 0; i--) {
            h[o++] = (byte) (pn >> (8 * i));
        }
        return h;
    }

    /**
     * The PING frame (1 wire byte) padded with PADDING bytes up to the
     * RFC 9001 §5.5 minimum — the protected packet must carry the
     * 16-byte sample at pn_offset + 4 (payload + 16 ≥ 20 − pnLen).
     */
    private static byte[] pingPayload(int pnLen) {
        byte[] payload = new byte[Math.max(1, 4 - pnLen)];
        payload[0] = 0x01; // PING; the rest are PADDING bytes
        return payload;
    }

    @Test
    void outOfWindowPacketNumberIsDiscarded() {
        var client = QuicUdpEndpoint.client(InProcessPair.SERVER_ADDR, settings(),
                (data, to) -> {
                }, QuicTls13Trust.pinned(cert()), List.of("h3"));
        try {
            byte[] scid = new byte[]{9, 8, 7, 6, 5, 4, 3, 2};
            var keys = QuicKeySchedule.initialKeys(client.originalDcid(), false);
            // Establish the window with a legitimate pn = 0 packet (the
            // 1-byte PING padded up to the §5.5 minimum for pnLen = 1).
            byte[] h0 = initialHeader(client.originalDcid(), scid, 1, 0, pingPayload(1).length);
            byte[] ping = pingPayload(1);
            var d0 = QuicPacketProtection.protect(QuicAead.Algorithm.AEAD_AES_128_GCM, keys,
                    h0, h0.length - 1, 1, true, 0, ping);
            client.onDatagram(ByteBuffer.wrap(d0), InProcessPair.SERVER_ADDR);
            assertThat(client.sentPacketCount(QuicLossDetection.PacketNumberSpace.INITIAL)).isEqualTo(1);

            // A 4-byte-field pn 2^31 + 7 above the largest received:
            // outside the ±2^31 window → discarded.
            long farPn = (1L << 31) + 7;
            byte[] hFar = initialHeader(client.originalDcid(), scid, 4, farPn, 1);
            var dFar = QuicPacketProtection.protect(QuicAead.Algorithm.AEAD_AES_128_GCM, keys,
                    hFar, hFar.length - 4, 4, true, farPn, pingPayload(4));
            client.onDatagram(ByteBuffer.wrap(dFar), InProcessPair.SERVER_ADDR);
            assertThat(client.isOpen()).isTrue();
            assertThat(client.sentPacketCount(QuicLossDetection.PacketNumberSpace.INITIAL)).isEqualTo(1);
        } finally {
            client.close();
        }
    }

    // ------------------------------------------------------------------
    // PTO: the deterministic probe-timeout driver (explicit clock, no
    // sleep — RFC 9002 §6.2 exponential backoff pinned at the values)
    // ------------------------------------------------------------------

    @Test
    void probeTimeoutRetransmitsWithExponentialBackoff() {
        var clock = new AtomicLong(1_000_000_000L);
        var collected = new CopyOnWriteArrayList<ByteBuffer>();
        var client = QuicUdpEndpoint.client(InProcessPair.SERVER_ADDR, settings(),
                (data, to) -> collected.add(data.duplicate()),
                QuicTls13Trust.pinned(cert()), List.of("h3"), clock::get);
        try {
            client.sendInitialFlight();
            assertThat(collected).hasSize(1); // the ClientHello flight

            // PTO = srtt(333) + max(4·var(166), 1) + maxAckDelay(25) = 1022 ms.
            clock.addAndGet(1_100_000_000L); // 1.1 s, past the PTO
            client.tick(clock.get());
            assertThat(collected).as("the probe retransmits the unacked flight").hasSize(2);
            assertThat(client.lossDetection().ptoCount()).isEqualTo(1);

            // Backoff: the next PTO doubles (2·1022 ms from the new send).
            clock.addAndGet(2_200_000_000L);
            client.tick(clock.get());
            assertThat(collected).hasSize(3);
            assertThat(client.lossDetection().ptoCount()).isEqualTo(2);
        } finally {
            client.close();
        }
    }

    // ------------------------------------------------------------------
    // Stream reassembly: ordered delivery, gap parking, duplicates, fin
    // ------------------------------------------------------------------

    @Test
    void streamReassemblyHandlesOutOfOrderDuplicateAndFin() {
        var delivered = new CopyOnWriteArrayList<QuicUdpEndpoint.StreamData>();
        var client = QuicUdpEndpoint.client(InProcessPair.SERVER_ADDR, settings(),
                (data, to) -> {
                }, QuicTls13Trust.pinned(cert()), List.of("h3"));
        try {
            client.setStreamListener(delivered::add);
            byte[] a = "hello ".getBytes(StandardCharsets.UTF_8);
            byte[] b = "quic".getBytes(StandardCharsets.UTF_8);

            // Out of order: the second segment parks until the gap fills.
            client.injectStreamFrameForTest(new QuicFrame.Stream(0, 6, b, false));
            assertThat(delivered).isEmpty();
            client.injectStreamFrameForTest(new QuicFrame.Stream(0, 0, a, false));
            assertThat(delivered).hasSize(2);
            assertThat(delivered.get(0).offset()).isZero();
            assertThat(delivered.get(1).offset()).isEqualTo(6L);

            // A fully duplicate segment (retransmission) delivers nothing.
            int before = delivered.size();
            client.injectStreamFrameForTest(new QuicFrame.Stream(0, 0, a, false));
            assertThat(delivered).hasSize(before);

            // The FIN rides the last segment.
            client.injectStreamFrameForTest(new QuicFrame.Stream(0, 6, b, true));
            assertThat(delivered).hasSize(before + 1);
            assertThat(delivered.get(delivered.size() - 1).fin()).isTrue();
        } finally {
            client.close();
        }
    }

    // ------------------------------------------------------------------
    // ACK ranges: the RFC 9000 §19.3.1 (gap, length) convention, pinned
    // against the formula, not a round trip (a round trip passes even when
    // the encoder and decoder share the same off-by-one — the defect that
    // made aioquic close the connection with FRAME_ENCODING_ERROR: "ACK
    // range contains a negative packet number").
    // ------------------------------------------------------------------

    @Test
    void ackRangeGapFollowsRfcFormula() {
        // Received {9, 5, 0}: three single-packet ranges. Between 9 and 5
        // sit 3 unacknowledged packets (8,7,6) → encoded gap = 3-1 = 2;
        // between 5 and 0 sit 4 unacknowledged (4,3,2,1) → gap = 4-1 = 3.
        // "gap = previous_smallest - largest - 2": 9-5-2=2, 5-0-2=3.
        var ranges = QuicUdpEndpoint.buildAckRanges(new java.util.TreeSet<>(List.of(9L, 5L, 0L)));
        assertThat(ranges).containsExactly(
                new QuicFrame.AckRange(0, 0), // [9,9]
                new QuicFrame.AckRange(2, 0), // [5,5]
                new QuicFrame.AckRange(3, 0)); // [0,0]
    }

    @Test
    void ackRangeMultiPacketRangeLength() {
        // Received {5,4,2,0}: runs [5,4], [2,2], [0,0]. First range length
        // = 5-4 = 1 (size-1). Gaps: 4-2-2 = 0, 2-0-2 = 0.
        var ranges = QuicUdpEndpoint.buildAckRanges(new java.util.TreeSet<>(List.of(5L, 4L, 2L, 0L)));
        assertThat(ranges).containsExactly(
                new QuicFrame.AckRange(0, 1), // [5,4]
                new QuicFrame.AckRange(0, 0), // [2,2]
                new QuicFrame.AckRange(0, 0)); // [0,0]
    }

    @Test
    void expandAckRangesRoundTripsTheRfcConvention() {
        // The same {9,5,0} frame decoded per "largest = previous_smallest
        // - gap - 2" must yield exactly the received runs.
        var ack = new QuicFrame.Ack(9, 0, List.of(
                new QuicFrame.AckRange(0, 0),
                new QuicFrame.AckRange(2, 0),
                new QuicFrame.AckRange(3, 0)), null);
        var expanded = QuicUdpEndpoint.expandAckRanges(ack);
        assertThat(expanded).hasSize(3);
        assertThat(expanded.get(0)).containsExactly(9L, 9L);
        assertThat(expanded.get(1)).containsExactly(5L, 5L);
        assertThat(expanded.get(2)).containsExactly(0L, 0L);
    }

    // ------------------------------------------------------------------
    // C6b: the asymmetric-CID short-header measurement — the caddy/
    // go-quic interop stall (4-byte client SCID vs the 8-byte server)
    // ------------------------------------------------------------------

    @Test
    void shortHeaderLengthIsTheRecipientOwnCidLength() {
        // RFC 9000 §17.3.1: the inbound short-header DCID is "a
        // connection ID that is chosen by the intended recipient" —
        // always THIS endpoint's own SCID, in both roles. The pre-C6b
        // code measured the PEER's CID length (the OUTBOUND rule): with
        // a quic-go client's 4-byte SCID against the 8-byte server,
        // pnOffset was 5 instead of 9, every caddy 1-RTT packet failed
        // the pnLen self-consistency and was silently discarded, while
        // the 8/8 pairs every earlier test used were correct by
        // construction and could not expose it.
        assertThat(QuicUdpEndpoint.shortHeaderLength(8)).isEqualTo(9);
        assertThat(QuicUdpEndpoint.shortHeaderLength(4)).isEqualTo(5);
    }

    @Test
    void asymmetricCidLengthsCompleteHandshakeAnd1RttBothWays() throws Exception {
        // The C6b regression pin, in-process: a quic-go-shaped client
        // (4-byte source CID — RFC 9000 §18.2 permits 0-20) against the
        // 8-byte server. The inbound short-header DCID is the
        // RECIPIENT's own CID in both roles, so the 4/8 asymmetry
        // shifts the header-protection sample on BOTH endpoints'
        // receive paths — the server-side break was live (caddy over
        // the Colima relay), the client-side twin is pinned here.
        var pair = new InProcessPair(QuicTls13Trust.pinned(cert()), 4);
        try {
            pair.wire();
            pair.pumpHandshake();
            assertThat(pair.client.negotiatedAlpn()).isEqualTo("h3");
            assertThat(pair.server.negotiatedAlpn()).isEqualTo("h3");

            var response = new StringBuilder();
            var done = new CountDownLatch(1);
            pair.client.setStreamListener(d -> {
                response.append(new String(d.data(), StandardCharsets.UTF_8));
                if (d.fin()) {
                    done.countDown();
                }
            });
            pair.server.setStreamListener(d -> {
                if (d.fin()) {
                    pair.server.sendStreamData(0, "ok".getBytes(StandardCharsets.UTF_8), true);
                }
            });
            pair.client.sendStreamData(0, "req".getBytes(StandardCharsets.UTF_8), true);
            pair.pumpUntil(() -> done.getCount() == 0);
            assertThat(response.toString()).isEqualTo("ok");
        } finally {
            pair.client.close();
            pair.server.close();
        }
    }
}
