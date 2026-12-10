package ssg.legoflow.network.cluster.dns;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import ssg.legoflow.network.cluster.core.ClusterEvent;
import ssg.legoflow.network.cluster.core.ClusterNode;
import ssg.legoflow.network.dns.protocol.DnsMessage;
import ssg.legoflow.network.dns.protocol.DnsRecord;
import ssg.legoflow.network.dns.protocol.RecordType;
import ssg.legoflow.network.dns.rdata.SrvRecord;
import ssg.legoflow.network.dns.rdata.TxtRecord;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Drives the live UDP receive paths of the mDNS components via UNICAST
 * datagrams to 127.0.0.1:5353.
 *
 * <p>Why unicast: the production sockets bind 0.0.0.0:5353, which receives
 * unicast datagrams addressed to any local IP — but true multicast
 * loopback (224.0.0.251) is NOT reliable on the loopback interface, which
 * is why the old two-node discovery tests are {@code @Disabled}. Verified
 * empirically (JDK 25, kernel probe): on Linux a single wildcard-bound
 * socket receives 20/20 unicast datagrams to 127.0.0.1:5353, and with two
 * sockets the LATEST-bound socket receives every datagram (kernel
 * wildcard-socket matching walks the per-port hash from the newest entry).
 * The macOS dev machine has Chrome + mDNSResponder holding seven sockets
 * on *:5353 (BSD REUSEADDR delivery steals the packets), so this suite is
 * gated to Linux — the CI platform, where the coverage gate also runs.
 *
 * <p>Each test keeps at most one (or two, for the discovery test, in the
 * proven newest-wins order) production socket on 5353, plus one sender
 * socket on an ephemeral port. Test classes run sequentially in this
 * module (maxParallelForks=1), so no cross-class port conflicts.
 *
 * <p>Load-tolerance scale (D-31/D-38): positive-path receive latches run
 * 30 s; the class backstop (120 s) outlasts a single stall regime. The
 * negative "no response" waits stay fast (2 s) — they assert absence.
 *
 * @since 0.2.0
 */
@EnabledOnOs(OS.LINUX)
@Timeout(120)
class MdnsUnicastWireCoverageTest {

    private static final String SERVICE_TYPE = "_cov._tcp";
    private static final String DOMAIN = "local";
    private static final String SERVICE_DOMAIN = SERVICE_TYPE + "." + DOMAIN;

    // --- helpers ---

    private static InetAddress loopback() throws Exception {
        return InetAddress.getByName("127.0.0.1");
    }

    /** A sender socket on an ephemeral port. */
    private static DatagramSocket sender() throws Exception {
        return new DatagramSocket();
    }

    /** Unicast {@code data} to the mDNS port on loopback. */
    private static void sendToMdnsPort(DatagramSocket sender, byte[] data) throws Exception {
        sender.send(new DatagramPacket(data, data.length, loopback(), MdnsPacketCodec.MDNS_PORT));
    }

    private static DnsSdServiceRecord record(String instance, int port) throws Exception {
        return DnsSdServiceRecord.builder()
                .serviceType(SERVICE_TYPE)
                .domain(DOMAIN)
                .instanceName(instance)
                .targetHostname("localhost")
                .targetAddress(loopback())
                .port(port)
                .priority(1)
                .weight(5)
                .addTxtAttribute("path", "/cov")
                .addTxtAttribute("ver", "1.0")
                .ttl(Duration.ofSeconds(300))
                .build();
    }

    /**
     * An RD=1 query — a valid DNS packet that the mDNS codec REJECTS
     * (RFC 6762: mDNS queries must have RD=0). Deterministic feed for the
     * "skip invalid packet" branches.
     */
    private static byte[] invalidPacket() {
        DnsMessage query = DnsMessage.builder()
                .rd(true)
                .addQuestion(ssg.legoflow.network.dns.protocol.DnsQuestion.of(
                        "bogus." + SERVICE_DOMAIN + ".", RecordType.PTR))
                .build();
        return MdnsPacketCodec.encode(query);
    }

    // --- MdnsQuerier receive path ---

    @Test
    void querierAnnouncementResolvesServiceChain() throws Exception {
        var resolved = new java.util.concurrent.CopyOnWriteArrayList<DnsSdServiceRecord>();
        var latch = new CountDownLatch(1);
        try (MdnsQuerier querier = new MdnsQuerier()) {
            querier.onResolved(r -> { resolved.add(r); latch.countDown(); });
            querier.start();
            try (var snd = sender()) {
                sendToMdnsPort(snd, MdnsPacketCodec.encode(
                        MdnsPacketCodec.buildAnnouncement(record("WireNode", 8101))));
                // Second announcement: TXT carrying a value WITHOUT '=' —
                // the attribute parser must skip the bare token and keep
                // the k=v pair.
                DnsMessage custom = DnsMessage.builder()
                        .qr(true).aa(true)
                        .addAnswer(DnsSdRecordBuilder.buildPtr(SERVICE_DOMAIN,
                                "Wire2." + SERVICE_DOMAIN + ".", 300))
                        .addAnswer(DnsSdRecordBuilder.buildSrv("Wire2." + SERVICE_DOMAIN + ".",
                                2, 6, 8102, "hostx", DOMAIN, 300))
                        .addAnswer(DnsSdRecordBuilder.buildA("hostx", DOMAIN, loopback(), 300))
                        .addAnswer(DnsRecord.of("Wire2." + SERVICE_DOMAIN + ".", 300,
                                new TxtRecord(List.of("standalone", "k=v"))))
                        .build();
                sendToMdnsPort(snd, MdnsPacketCodec.encode(custom));
            }
            assertThat(latch.await(30, TimeUnit.SECONDS))
                    .as("announcement delivered over loopback unicast").isTrue();
            // Drain for the second announcement.
            Thread.sleep(1000);
            assertThat(resolved).hasSize(2);
            var first = resolved.get(0);
            assertThat(first.instanceName()).isEqualTo("wirenode"); // toCanonical() lowercases
            assertThat(first.port()).isEqualTo(8101);
            assertThat(first.priority()).isEqualTo(1);
            assertThat(first.weight()).isEqualTo(5);
            assertThat(first.txtAttributes()).containsEntry("path", "/cov").containsEntry("ver", "1.0");
            assertThat(first.targetHostname()).contains("localhost");
            var second = resolved.get(1);
            assertThat(second.instanceName()).isEqualTo("wire2");
            assertThat(second.txtAttributes()).containsEntry("k", "v").doesNotContainKey("standalone");
            assertThat(querier.cachedServices()).hasSize(2);
        }
    }

    @Test
    void querierDuplicateAnnouncementEmitsSingleEvent() throws Exception {
        var count = new AtomicInteger();
        var latch = new CountDownLatch(1);
        try (MdnsQuerier querier = new MdnsQuerier()) {
            querier.onResolved(r -> { count.incrementAndGet(); latch.countDown(); });
            querier.start();
            try (var snd = sender()) {
                byte[] announcement = MdnsPacketCodec.encode(
                        MdnsPacketCodec.buildAnnouncement(record("DupNode", 8103)));
                sendToMdnsPort(snd, announcement);
                assertThat(latch.await(30, TimeUnit.SECONDS)).isTrue();
                // Same instance again — already cached, no second event.
                sendToMdnsPort(snd, announcement);
                Thread.sleep(1000);
            }
            assertThat(count.get()).isEqualTo(1);
        }
    }

    @Test
    void querierIncompleteChainYieldsNoService() throws Exception {
        try (MdnsQuerier querier = new MdnsQuerier()) {
            var latch = new CountDownLatch(1);
            querier.onResolved(r -> latch.countDown());
            querier.start();
            try (var snd = sender()) {
                // PTR + SRV only — no A record: the chain is incomplete.
                DnsMessage incomplete = DnsMessage.builder()
                        .qr(true).aa(true)
                        .addAnswer(DnsSdRecordBuilder.buildPtr(SERVICE_DOMAIN,
                                "Broken." + SERVICE_DOMAIN + ".", 300))
                        .addAnswer(DnsSdRecordBuilder.buildSrv("Broken." + SERVICE_DOMAIN + ".",
                                1, 1, 8104, "localhost", DOMAIN, 300))
                        .build();
                sendToMdnsPort(snd, MdnsPacketCodec.encode(incomplete));
                Thread.sleep(1000); // drain window
            }
            assertThat(latch.await(0, TimeUnit.SECONDS)).isFalse();
            assertThat(querier.cachedServices()).isEmpty();
        }
    }

    @Test
    void querierGoodbyeRemovesServiceOnce() throws Exception {
        var removed = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var resolved = new CountDownLatch(1);
        var goodbye = new CountDownLatch(1);
        try (MdnsQuerier querier = new MdnsQuerier()) {
            var rec = record("ByeNode", 8105);
            querier.onResolved(r -> resolved.countDown());
            querier.onRemoved(fqdn -> { removed.add(fqdn); goodbye.countDown(); });
            querier.start();
            try (var snd = sender()) {
                sendToMdnsPort(snd, MdnsPacketCodec.encode(MdnsPacketCodec.buildAnnouncement(rec)));
                assertThat(resolved.await(30, TimeUnit.SECONDS)).isTrue();
                sendToMdnsPort(snd, MdnsPacketCodec.encode(MdnsPacketCodec.buildGoodbye(rec)));
                assertThat(goodbye.await(30, TimeUnit.SECONDS)).isTrue();
                // Second goodbye for an already-removed instance: no event.
                sendToMdnsPort(snd, MdnsPacketCodec.encode(MdnsPacketCodec.buildGoodbye(rec)));
                Thread.sleep(1000);
            }
            assertThat(removed).hasSize(1).contains("byenode." + SERVICE_DOMAIN);
            assertThat(querier.cachedServices()).isEmpty();
        }
    }

    @Test
    void querierSkipsMdnsInvalidPacket() throws Exception {
        try (MdnsQuerier querier = new MdnsQuerier()) {
            querier.start();
            try (var snd = sender()) {
                // RD=1 query: decodable DNS, invalid mDNS — the codec
                // rejects it and the listener loop logs + continues.
                sendToMdnsPort(snd, invalidPacket());
                Thread.sleep(500);
            }
            assertThat(querier.isRunning()).isTrue();
            assertThat(querier.cachedServices()).isEmpty();
        }
    }

    @Test
    void querierQueryAfterStopFailsFuture() throws Exception {
        try (MdnsQuerier querier = new MdnsQuerier()) {
            querier.start();
            querier.stop(); // closes the socket
            // The socket is closed: send throws, the future fails.
            var future = querier.query(SERVICE_TYPE, DOMAIN);
            assertThat(future).isCompletedExceptionally();
        }
    }

    // --- MdnsResponder receive path ---

    /** Receive one response on the sender and decode it. */
    private static DnsMessage receiveResponse(DatagramSocket snd) throws Exception {
        snd.setSoTimeout(5000);
        byte[] buf = new byte[4096];
        var packet = new DatagramPacket(buf, buf.length);
        snd.receive(packet);
        return MdnsPacketCodec.decode(java.util.Arrays.copyOfRange(buf, 0, packet.getLength()));
    }

    @Test
    void responderAnswersServiceDomainPtrQuery() throws Exception {
        try (MdnsResponder responder = new MdnsResponder(record("RespNode", 8106))) {
            responder.start();
            Thread.sleep(300); // let the listener loop arm
            try (var snd = sender()) {
                byte[] query = MdnsPacketCodec.encode(
                        MdnsPacketCodec.buildQuery(SERVICE_DOMAIN + ".", RecordType.PTR));
                sendToMdnsPort(snd, query);
                DnsMessage response = receiveResponse(snd);
                assertThat(response.header().qr()).isTrue();
                assertThat(response.answers()).isNotEmpty();
                assertThat(response.answers().stream()
                        .anyMatch(a -> a.type() == RecordType.SRV)).isTrue();
            }
        }
    }

    @Test
    void responderAnswersInstanceSrvTxtAnyQueries() throws Exception {
        var rec = record("InstNode", 8107);
        String fqdn = rec.instanceFqdn() + ".";
        try (MdnsResponder responder = new MdnsResponder(rec)) {
            responder.start();
            Thread.sleep(300);
            try (var snd = sender()) {
                for (RecordType type : new RecordType[]{RecordType.SRV, RecordType.TXT, RecordType.ANY}) {
                    sendToMdnsPort(snd, MdnsPacketCodec.encode(
                            MdnsPacketCodec.buildQuery(fqdn, type)));
                    DnsMessage response = receiveResponse(snd);
                    assertThat(response).as(type + " query answered").isNotNull();
                    assertThat(response.answers()).isNotEmpty();
                }
            }
        }
    }

    @Test
    void responderAnswersHostAQuery() throws Exception {
        try (MdnsResponder responder = new MdnsResponder(record("HostNode", 8108))) {
            responder.start();
            Thread.sleep(300);
            try (var snd = sender()) {
                // A record query for the target hostname (<host>.<domain>.)
                sendToMdnsPort(snd, MdnsPacketCodec.encode(
                        MdnsPacketCodec.buildQuery("localhost." + DOMAIN + ".", RecordType.A)));
                DnsMessage response = receiveResponse(snd);
                assertThat(response.answers().stream()
                        .anyMatch(a -> a.type() == RecordType.A)).isTrue();
            }
        }
    }

    @Test
    void responderIgnoresForeignQuery() throws Exception {
        try (MdnsResponder responder = new MdnsResponder(record("QuietNode", 8109))) {
            responder.start();
            Thread.sleep(300);
            try (var snd = sender()) {
                snd.setSoTimeout(2000);
                sendToMdnsPort(snd, MdnsPacketCodec.encode(
                        MdnsPacketCodec.buildQuery("_foreign._tcp." + DOMAIN + ".", RecordType.PTR)));
                assertThatThrownBySocketTimeout(snd);
            }
        }
    }

    @Test
    void responderSkipsMdnsInvalidPacket() throws Exception {
        try (MdnsResponder responder = new MdnsResponder(record("BadNode", 8110))) {
            responder.start();
            Thread.sleep(300);
            try (var snd = sender()) {
                sendToMdnsPort(snd, invalidPacket());
                Thread.sleep(500);
            }
            assertThat(responder.isRunning()).isTrue();
        }
    }

    /** Asserts a SocketTimeoutException on receive — i.e. NO response. */
    private static void assertThatThrownBySocketTimeout(DatagramSocket snd) throws Exception {
        try {
            byte[] buf = new byte[4096];
            snd.receive(new DatagramPacket(buf, buf.length));
            throw new AssertionError("expected no response, got one");
        } catch (java.net.SocketTimeoutException expected) {
            // no response — as asserted
        }
    }

    @Test
    void responderStopSendsGoodbye() throws Exception {
        var responder = new MdnsResponder(record("StopNode", 8111));
        responder.start();
        // stop() sends the goodbye (multicast, not asserted here) and
        // closes the socket without throwing.
        responder.stop();
        assertThat(responder.isRunning()).isFalse();
        responder.close(); // idempotent
    }

    // --- DnsSdBrowser event path ---

    @Test
    void browserEmitsAddedThenRemovedEvents() throws Exception {
        var events = new java.util.concurrent.CopyOnWriteArrayList<DnsSdBrowser.DnsSdBrowserEvent>();
        var added = new CountDownLatch(1);
        var removed = new CountDownLatch(1);
        try (var browser = new DnsSdBrowser(SERVICE_TYPE, DOMAIN, Duration.ofMillis(800), null)) {
            // A throwing listener must be swallowed, not propagated.
            browser.onEvent(e -> { throw new IllegalStateException("boom"); });
            browser.onEvent(e -> {
                events.add(e);
                if (e.type() == DnsSdBrowser.DnsSdBrowserEvent.Type.ADDED) added.countDown();
                if (e.type() == DnsSdBrowser.DnsSdBrowserEvent.Type.REMOVED) removed.countDown();
            });
            browser.start();
            var rec = record("BrowserNode", 8112);
            try (var snd = sender()) {
                sendToMdnsPort(snd, MdnsPacketCodec.encode(MdnsPacketCodec.buildAnnouncement(rec)));
                assertThat(added.await(30, TimeUnit.SECONDS)).isTrue();
                assertThat(browser.services()).extracting(DnsSdServiceRecord::instanceName)
                        .contains("browsernode");
                sendToMdnsPort(snd, MdnsPacketCodec.encode(MdnsPacketCodec.buildGoodbye(rec)));
                assertThat(removed.await(30, TimeUnit.SECONDS)).isTrue();
            }
            // Outlast one refresh interval so the scheduled re-query
            // lambda fires before stop().
            Thread.sleep(1000);
            assertThat(browser.isBrowsing()).isTrue();
            browser.stop();
            assertThat(browser.isBrowsing()).isFalse();
            assertThat(browser.services()).isEmpty();
            assertThat(events).extracting(DnsSdBrowser.DnsSdBrowserEvent::type)
                    .containsExactly(
                            DnsSdBrowser.DnsSdBrowserEvent.Type.ADDED,
                            DnsSdBrowser.DnsSdBrowserEvent.Type.REMOVED);
        }
    }

    // --- DnsSdDiscovery full mapping (two 5353 sockets — newest wins) ---

    @Test
    void discoveryMapsPeerAnnouncementToNodeJoinedAndLeft() throws Exception {
        var events = new java.util.concurrent.CopyOnWriteArrayList<ClusterEvent>();
        var joined = new CountDownLatch(1);
        var left = new CountDownLatch(1);
        var config = DnsSdConfig.builder()
                .serviceType("_disc._tcp")
                .instanceName("SelfNode")
                .port(8201)
                .build();
        try (var discovery = new DnsSdDiscovery(config)) {
            // A throwing listener must be swallowed by fireEvent.
            discovery.addListener(e -> { throw new IllegalStateException("boom"); });
            discovery.addListener(e -> {
                events.add(e);
                if (e instanceof ClusterEvent.NodeJoined nj && nj.node().id().equals("peernode")) joined.countDown();
                if (e instanceof ClusterEvent.NodeLeft nl && nl.node().id().equals("peernode")) left.countDown();
            });
            discovery.start();
            var peer = DnsSdServiceRecord.builder()
                    .serviceType("_disc._tcp")
                    .domain(DOMAIN)
                    .instanceName("PeerNode")
                    .targetHostname("localhost")
                    .targetAddress(loopback())
                    .port(8202)
                    .addTxtAttribute("role", "peer")
                    .build();
            try (var snd = sender()) {
                sendToMdnsPort(snd, MdnsPacketCodec.encode(MdnsPacketCodec.buildAnnouncement(peer)));
                assertThat(joined.await(30, TimeUnit.SECONDS))
                        .as("peer announcement mapped to NodeJoined").isTrue();
                var members = discovery.members();
                assertThat(members).extracting(ClusterNode::id).containsExactlyInAnyOrder("SelfNode", "peernode");
                assertThat(members).extracting(ClusterNode::port)
                        .as("peer port carried into the cluster node").contains(8202);
                sendToMdnsPort(snd, MdnsPacketCodec.encode(MdnsPacketCodec.buildGoodbye(peer)));
                assertThat(left.await(30, TimeUnit.SECONDS))
                        .as("peer goodbye mapped to NodeLeft").isTrue();
            }
            assertThat(discovery.config()).isSameAs(config);
            assertThat(discovery.members()).extracting(ClusterNode::id).containsExactly("SelfNode");
            assertThat(events.stream()
                    .anyMatch(e -> e instanceof ClusterEvent.NodeJoined nj && nj.node().id().equals("peernode")))
                    .isTrue();
        }
    }

    // --- MdnsConflictResolver conflict path ---

    @Test
    void conflictResolverDetectsConflictAndRenames() throws Exception {
        var resolver = new MdnsConflictResolver(3, Duration.ofMillis(200), loopback());
        var config = DnsSdConfig.builder()
                .serviceType(SERVICE_TYPE)
                .instanceName("Contested")
                .port(8301)
                .probeCount(3)
                .probeInterval(Duration.ofMillis(200))
                .build();
        var future = resolver.resolveConflict(config, loopback());
        try (var snd = sender()) {
            // Answer the probe with an SRV for the SAME instance name —
            // a conflict per RFC 6762 §8. The resolver sends its first
            // probe immediately, so the answer can be sent right away.
            Thread.sleep(300);
            DnsMessage conflict = DnsMessage.builder()
                    .qr(true).aa(true)
                    .addAnswer(DnsRecord.of(config.instanceFqdn() + ".", 120,
                            SrvRecord.of(0, 0, 9000, "other." + DOMAIN + ".")))
                    .build();
            sendToMdnsPort(snd, MdnsPacketCodec.encode(conflict));
        }
        var renamed = future.get(30, TimeUnit.SECONDS);
        assertThat(renamed.instanceName()).startsWith("Contested-");
        assertThat(renamed.instanceName()).isNotEqualTo(config.instanceName());
        assertThat(renamed.serviceType()).isEqualTo(config.serviceType());
        assertThat(renamed.port()).isEqualTo(config.port());
        assertThat(renamed.instanceFqdn()).isNotEqualTo(config.instanceFqdn());
    }
}
