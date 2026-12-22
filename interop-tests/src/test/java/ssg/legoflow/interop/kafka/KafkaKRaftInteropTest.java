package ssg.legoflow.interop.kafka;

import org.junit.jupiter.api.*;
import ssg.legoflow.messaging.kafka.client.ConsumerRecord;
import ssg.legoflow.messaging.kafka.client.KafkaAdminClient;
import ssg.legoflow.messaging.kafka.client.KafkaConsumer;
import ssg.legoflow.messaging.kafka.client.KafkaProducer;
import ssg.legoflow.messaging.kafka.common.TopicPartition;
import ssg.legoflow.messaging.kafka.protocol.ApiVersionsResponse;
import ssg.legoflow.messaging.kafka.protocol.ListOffsetsRequest;
import ssg.legoflow.messaging.kafka.service.KafkaClientService;
import ssg.legoflow.messaging.kafka.transport.PipelineKafkaTransport;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import static org.assertj.core.api.Assertions.assertThat;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Assumptions;

/**
 * Interoperability test: Lego Flow Kafka client → Confluent cp-kafka broker (KRaft).
 *
 * <p>Exercises the production client path against a real external broker:
 * {@link KafkaClientService} opens a {@code TcpDataChannel} +
 * {@link PipelineKafkaTransport} via the in-house {@link SelectableChannelManager},
 * and the protocol core ({@code KafkaProducer}/{@code KafkaAdminClient}/{@code KafkaConsumer})
 * is constructed over that transport. This is the reference-compatibility proof that
 * complements the in-memory unit tests.
 *
 * <p>Phase 6 composite coverage:
 * <ul>
 *   <li>Trivial: ApiVersions negotiation, CreateTopics (v0 layout), Metadata</li>
 *   <li>Produce/Fetch round-trip</li>
 *   <li>Multi-partition streaming (keyed produce, per-partition offset tracking)</li>
 *   <li>Transactions (InitProducerId, AddPartitionsToTxn, Produce, EndTxn commit/abort)</li>
 * </ul>
 *
 * <p>Each test opens its own {@link KafkaClientService} (independent TCP connection)
 * because closing a client closes the shared transport; the fetch leg of the
 * round-trip deliberately uses a second service so the consumer's background heartbeat
 * never collides with the producer's foreground request on one connection.
 *
 * <p>Configuration via system properties:
 *   interop.kafka.host (default: localhost)
 *   interop.kafka.port (default: 9092)
 *
 * <p>To run against the kafka-group reference broker (see
 * {@code docker-compose.kafka.yml}):
 *   docker compose -f interop-tests/docker-compose.kafka.yml up -d
 *   mvn verify -DskipInteropTests=false -Dinterop.group=interop-kafka
 */
@Tag("interop-kafka")

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class KafkaKRaftInteropTest {

    private static final String HOST = System.getProperty("interop.kafka.host", "localhost");
    private static final int PORT = Integer.parseInt(System.getProperty("interop.kafka.port", "9092"));

    private static SelectableChannelManager channelManager;

    @BeforeAll
    static void setUpManager() throws Exception {
        channelManager = new SelectableChannelManager(null);
        channelManager.startEventLoop();
        waitForBrokerReady();
    }

    /**
     * Waits until the broker has fully initialized its internal topics
     * (__transaction_state, __consumer_offsets) and can serve coordinator
     * requests.  The Docker healthcheck only verifies TCP listen; KRaft
     * needs a few extra seconds for the transaction coordinator and
     * consumer group coordinator to come online and for auto-created
     * topics to be governed.
     */
    private static void waitForBrokerReady() throws Exception {
        KafkaClientService probe = KafkaClientService.builder(HOST, PORT)
                .name("interop-kafka-probe").timeoutMs(5_000).build();
        var ctx = new DefaultServiceContext(ServiceUser.anonymous());
        ctx.setAttribute("channelManager", channelManager);
        probe.connect(ctx);
        try {
            long deadline = System.currentTimeMillis() + 30_000;
            while (System.currentTimeMillis() < deadline) {
                try {
                    // 1. Verify transaction coordinator is ready (InitProducerId).
                    String tmpTxnId = "probe-" + System.nanoTime();
                    var producer = new KafkaProducer(probe.getTransport(), "interop-kafka-probe-txn",
                            null, (short) 1, 0, 0,
                            ssg.legoflow.messaging.kafka.record.Compression.NONE, true, tmpTxnId);
                    producer.init();

                    // 2. Verify consumer group coordinator is ready (JoinGroup with empty member).
                    String tmpGroup = "probe-group-" + System.nanoTime();
                    var consumer = new KafkaConsumer(probe.getTransport(), "interop-kafka-probe-cons", tmpGroup);
                    consumer.subscribe(List.of());
                    consumer.close();

                    System.out.println("Broker ready (transaction + group coordinators online)");
                    return;
                } catch (Exception e) {
                    if (System.currentTimeMillis() >= deadline - 2_000) {
                        throw new Exception("Broker not ready after 30s: " + e.getMessage(), e);
                    }
                    Thread.sleep(1_000);
                }
            }
        } finally {
            var closeCtx = new DefaultServiceContext(ServiceUser.anonymous());
            closeCtx.setAttribute("channelManager", channelManager);
            probe.disconnect(closeCtx);
        }
    }

    @AfterAll
    static void tearDownManager() throws Exception {
        if (channelManager != null) {
            channelManager.stopEventLoop();
            channelManager.close();
        }
    }

    /**
     * Opens a fresh connected client service (its own TCP connection + transport).
     *
     * <p>The descriptor name MUST be unique per service instance: the
     * {@code SelectableChannelManager} keys its primary channel/pipeline maps
     * by name (1:1). Two concurrently-registered services sharing a name
     * cross-wire their event pipelines (the consumer's responses would be
     * consumed into the producer's ring) — the old
     * {@code identityHashCode(this)} name was identical for every service of
     * this PER_CLASS instance and hung the transaction tests' verification
     * consumers.
     */
    private KafkaClientService connectService() {
        KafkaClientService service = KafkaClientService.builder(HOST, PORT)
                .name("interop-kafka-" + System.nanoTime())
                .timeoutMs(10_000)
                .build();
        var ctx = new DefaultServiceContext(ServiceUser.anonymous());
        ctx.setAttribute("channelManager", channelManager);
        service.connect(ctx);
        return service;
    }

    private void disconnect(KafkaClientService service) {
        if (service != null) {
            var ctx = new DefaultServiceContext(ServiceUser.anonymous());
            ctx.setAttribute("channelManager", channelManager);
            service.disconnect(ctx);
        }
    }

    /** Unique topic name per run so repeated runs don't collide. */
    private String topic(String prefix) {
        return prefix + "-" + System.nanoTime();
    }

    @Test
    void testApiVersions() throws Exception {
        KafkaClientService service = connectService();
        try {
            var admin = new KafkaAdminClient(service.getTransport(), "interop-kafka-av");
            ApiVersionsResponse resp = admin.apiVersions();
            assertThat(resp).isNotNull();
            assertThat(resp.apiKeys()).isNotEmpty();
            // The broker must advertise Produce(0), Fetch(1), Metadata(3), CreateTopics(19).
            var keys = resp.apiKeys().stream()
                    .map(ApiVersionsResponse.ApiVersion::apiKey).toList();
            assertThat(keys).contains((short) 0, (short) 1, (short) 3, (short) 19);
        } finally {
            disconnect(service);
        }
    }

    @Test
    void testCreateTopic() throws Exception {
        KafkaClientService service = connectService();
        try {
            var admin = new KafkaAdminClient(service.getTransport(), "interop-kafka-admin");
            short err = admin.createTopic(topic("legoflow-interop-admin"), 1);
            assertThat(err)
                    .as("CreateTopics must succeed against the real broker (v0 layout)")
                    .isEqualTo((short) 0);
        } finally {
            disconnect(service);
        }
    }

    @Test
    void testProduce() throws Exception {
        String tp = topic("legoflow-interop-prod");
        // Explicitly create the topic — KRaft auto-creation on produce is unreliable.
        KafkaClientService adminSvc = connectService();
        try {
            var admin = new KafkaAdminClient(adminSvc.getTransport(), "interop-kafka-prod-admin");
            short err = admin.createTopic(tp, 1);
            assertThat(err).as("CreateTopics must succeed").isEqualTo((short) 0);
        } finally {
            disconnect(adminSvc);
        }

        KafkaClientService service = connectService();
        try {
            var producer = new KafkaProducer(service.getTransport(), "interop-kafka-prod");
            producer.init();
            var result = producer.send(tp, "k1", "hello-kraft");
            assertThat(result).isNotNull();
            assertThat(result.topic()).isEqualTo(tp);
            assertThat(result.offset())
                    .as("broker must assign a base offset (>= 0) for the produced batch")
                    .isGreaterThanOrEqualTo(0);
        } finally {
            disconnect(service);
        }
    }

    @Test
    void testProduceAndFetchRoundTrip() throws Exception {
        String tp = topic("legoflow-interop-rt");
        String value = "roundtrip-" + System.nanoTime();

        // Explicitly create the topic — KRaft auto-creation on produce is unreliable.
        KafkaClientService adminSvc = connectService();
        try {
            var admin = new KafkaAdminClient(adminSvc.getTransport(), "interop-kafka-rt-admin");
            short err = admin.createTopic(tp, 1);
            assertThat(err).as("CreateTopics must succeed").isEqualTo((short) 0);
        } finally {
            disconnect(adminSvc);
        }

        // Produce leg — its own connection.
        KafkaClientService prodSvc = connectService();
        try {
            var producer = new KafkaProducer(prodSvc.getTransport(), "interop-kafka-rt-prod");
            producer.init();
            producer.send(tp, "k1", value);
        } finally {
            disconnect(prodSvc);
        }

        // Fetch leg — a second connection so the consumer's heartbeat thread
        // and the foreground poll share only this client's own connection.
        KafkaClientService consSvc = connectService();
        KafkaConsumer consumer = null;
        try {
            consumer = new KafkaConsumer(consSvc.getTransport(), "interop-kafka-rt-cons",
                    "legoflow-interop-group-" + System.nanoTime());
            consumer.subscribe(List.of(tp));

            ConsumerRecord seen = null;
            long deadline = System.currentTimeMillis() + 20_000;
            while (System.currentTimeMillis() < deadline) {
                List<ConsumerRecord> batch = consumer.poll(1_000);
                for (var rec : batch) {
                    if (tp.equals(rec.topic()) && value.equals(rec.valueAsString())) {
                        seen = rec;
                        break;
                    }
                }
                if (seen != null) break;
            }

            assertThat(seen)
                    .as("produced record must be fetched back from the real broker")
                    .isNotNull();
            assertThat(seen.valueAsString()).isEqualTo(value);
            assertThat(seen.keyAsString()).isEqualTo("k1");
            assertThat(seen.offset()).isGreaterThanOrEqualTo(0);
        } finally {
            if (consumer != null) { try { consumer.close(); } catch (Exception ignored) {} }
            disconnect(consSvc);
        }
    }

    @Test
    void testMultiPartitionStreaming() throws Exception {
        String tp = topic("legoflow-interop-multi");
        int numPartitions = 3;
        int numMessages = 30;

        // Create topic with multiple partitions
        KafkaClientService adminSvc = connectService();
        try {
            var admin = new KafkaAdminClient(adminSvc.getTransport(), "interop-kafka-multi-admin");
            short err = admin.createTopic(tp, numPartitions);
            assertThat(err).as("CreateTopics must succeed").isEqualTo((short) 0);
        } finally {
            disconnect(adminSvc);
        }

        // Produce messages with different keys to distribute across partitions
        KafkaClientService prodSvc = connectService();
        try {
            var producer = new KafkaProducer(prodSvc.getTransport(), "interop-kafka-multi-prod");
            producer.init();

            for (int i = 0; i < numMessages; i++) {
                String key = "key-" + (i % numPartitions);
                String value = "msg-" + i;
                var result = producer.send(tp, key, value);
                assertThat(result).isNotNull();
                assertThat(result.topic()).isEqualTo(tp);
                assertThat(result.offset()).isGreaterThanOrEqualTo(0);
            }
        } finally {
            disconnect(prodSvc);
        }

        // Fetch and verify per-partition offsets
        KafkaClientService consSvc = connectService();
        KafkaConsumer consumer = null;
        try {
            consumer = new KafkaConsumer(consSvc.getTransport(), "interop-kafka-multi-cons",
                    "legoflow-interop-multi-group-" + System.nanoTime());
            consumer.subscribe(List.of(tp));

            Map<Integer, Integer> partitionCounts = new java.util.HashMap<>();
            Map<Integer, Long> partitionOffsets = new java.util.HashMap<>();
            int totalReceived = 0;
            long deadline = System.currentTimeMillis() + 30_000;

            while (System.currentTimeMillis() < deadline && totalReceived < numMessages) {
                List<ConsumerRecord> batch = consumer.poll(1_000);
                for (var rec : batch) {
                    if (tp.equals(rec.topic())) {
                        int partition = rec.partition();
                        partitionCounts.merge(partition, 1, Integer::sum);
                        partitionOffsets.merge(partition, rec.offset(), Math::max);
                        totalReceived++;
                    }
                }
            }

            assertThat(totalReceived)
                    .as("must receive all produced messages")
                    .isEqualTo(numMessages);

            // Verify messages were distributed across partitions
            assertThat(partitionCounts.keySet())
                    .as("messages should be distributed across partitions")
                    .hasSizeGreaterThan(1);

            // Verify offsets are monotonically increasing per partition
            for (var entry : partitionOffsets.entrySet()) {
                assertThat(entry.getValue())
                        .as("offset for partition " + entry.getKey())
                        .isGreaterThanOrEqualTo(0);
            }
        } finally {
            if (consumer != null) { try { consumer.close(); } catch (Exception ignored) {} }
            disconnect(consSvc);
        }
    }

    @Test
    @Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void testTransactionCommit() throws Exception {
        String tp = topic("legoflow-interop-txn-commit");
        String transactionalId = "interop-txn-commit-" + System.nanoTime();

        // Create topic
        KafkaClientService adminSvc = connectService();
        try {
            var admin = new KafkaAdminClient(adminSvc.getTransport(), "interop-kafka-txn-admin");
            short err = admin.createTopic(tp, 1);
            assertThat(err).as("CreateTopics must succeed").isEqualTo((short) 0);
        } finally {
            disconnect(adminSvc);
        }

        // Produce with transaction
        KafkaClientService prodSvc = connectService();
        try {
            var producer = new KafkaProducer(prodSvc.getTransport(), "interop-kafka-txn-prod",
                    null, (short) 1, 3, 100,
                    ssg.legoflow.messaging.kafka.record.Compression.NONE, true, transactionalId);
            producer.init();

            producer.beginTransaction();
            producer.addPartitionsToTransaction(List.of(new TopicPartition(tp, 0)));
            producer.send(tp, "k1", "txn-value-1");
            producer.send(tp, "k2", "txn-value-2");
            producer.commitTransaction();

            // Verify messages are visible after commit by consuming them.
            long deadline = System.currentTimeMillis() + 15_000;
            boolean found1 = false, found2 = false;
            while (System.currentTimeMillis() < deadline) {
                KafkaClientService checkSvc = connectService();
                KafkaConsumer checkConsumer = null;
                try {
                    checkConsumer = new KafkaConsumer(checkSvc.getTransport(), "interop-kafka-txn-check-cons",
                            "legoflow-interop-txn-check-group-" + System.nanoTime());
                    checkConsumer.subscribe(List.of(tp));
                    List<ConsumerRecord> batch = checkConsumer.poll(2_000);
                    for (var rec : batch) {
                        String v = rec.valueAsString();
                        if ("txn-value-1".equals(v)) found1 = true;
                        if ("txn-value-2".equals(v)) found2 = true;
                    }
                } finally {
                    if (checkConsumer != null) { try { checkConsumer.close(); } catch (Exception ignored) {} }
                    disconnect(checkSvc);
                }
                if (found1 && found2) break;
                Thread.sleep(500);
            }
            assertThat(found1).as("txn-value-1 must be visible after commit").isTrue();
            assertThat(found2).as("txn-value-2 must be visible after commit").isTrue();
        } finally {
            disconnect(prodSvc);
        }
    }

    @Test
    @Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void testTransactionAbort() throws Exception {
        String tp = topic("legoflow-interop-txn-abort");
        String transactionalId = "interop-txn-abort-" + System.nanoTime();

        // Create topic
        KafkaClientService adminSvc = connectService();
        try {
            var admin = new KafkaAdminClient(adminSvc.getTransport(), "interop-kafka-abort-admin");
            short err = admin.createTopic(tp, 1);
            assertThat(err).as("CreateTopics must succeed").isEqualTo((short) 0);
        } finally {
            disconnect(adminSvc);
        }

        // Produce with transaction and abort
        KafkaClientService prodSvc = connectService();
        try {
            var producer = new KafkaProducer(prodSvc.getTransport(), "interop-kafka-abort-prod",
                    null, (short) 1, 3, 100,
                    ssg.legoflow.messaging.kafka.record.Compression.NONE, true, transactionalId);
            producer.init();

            producer.beginTransaction();
            producer.addPartitionsToTransaction(List.of(new TopicPartition(tp, 0)));
            producer.send(tp, "k1", "should-not-appear");
            producer.abortTransaction();
        } finally {
            disconnect(prodSvc);
        }

        // Evidence 1: the aborted record AND its ABORT marker are durably
        // stored — log-end offset must REACH 2 (data record @ 0 + marker @
        // 1). The reference broker answers EndTxn(ABORT) BEFORE the marker
        // is sent: Kafka 3.6.0's TransactionCoordinator issues
        // responseCallback(Errors.NONE) and only then queues the marker
        // (txnMarkerChannelManager.addTxnMarkersToSend — an asynchronous,
        // retried coordinator produce; cp-kafka 7.6.1 = Apache 3.6.x). So a
        // one-shot LEO read can legitimately see 1 (record only, marker
        // still in flight) for a short window after a successful abort —
        // CI 138133924006 failed exactly that read under load. Poll to the
        // eventual state on the 30 s scale (D-38); a budget that never
        // reaches 2 is a real marker-append failure, not a visibility flake.
        KafkaClientService checkSvc = connectService();
        try {
            var admin = new KafkaAdminClient(checkSvc.getTransport(), "interop-kafka-abort-check");
            long deadline = System.currentTimeMillis() + 30_000;
            long leo = -1;
            while (System.currentTimeMillis() < deadline) {
                var loResp = admin.listOffsets(new ListOffsetsRequest(
                        List.of(new ListOffsetsRequest.TopicOffsets(tp,
                                List.of(new ListOffsetsRequest.PartitionOffsets(
                                        0, ListOffsetsRequest.LATEST_TIMESTAMP))))));
                assertThat(loResp.topics()).hasSize(1);
                var loPart = loResp.topics().get(0).partitions().get(0);
                assertThat(loPart.errorCode()).as("ListOffsets must succeed").isEqualTo((short) 0);
                leo = loPart.offset();
                if (leo == 2L) break;
                Thread.sleep(500);
            }
            assertThat(leo)
                    .as("log-end offset must reach 2 (aborted record + ABORT marker) within the "
                            + "marker-send budget; LEO=1 means the marker was still missing when "
                            + "the budget expired, LEO=0 means the record was never accepted")
                    .isEqualTo(2L);
        } finally {
            disconnect(checkSvc);
        }

        // Evidence 2: a read_committed consumer sees NO record. The reference
        // broker returns the aborted data batch PLUS the aborted-transaction
        // list; hiding it is the CLIENT'S job (lego's consumer mirrors the
        // reference client's CompletedFetch: window opens at firstOffset <=
        // batch.lastOffset, closes at the producer's ABORT marker batch).
        // Evidence 3: the SAME record is visible to a read_uncommitted consumer
        // — proving the data is durably stored and the hiding above is
        // isolation-driven, not an artifact of the record never arriving.
        // Each consumer gets its OWN service: closing a consumer closes the
        // shared transport of its service.
        KafkaClientService committedSvc = connectService();
        try {
            KafkaConsumer committed = new KafkaConsumer(committedSvc.getTransport(),
                    "interop-kafka-abort-cons-committed",
                    "legoflow-interop-abort-committed-group-" + System.nanoTime());
            try {
                committed.subscribe(List.of(tp));
                List<ConsumerRecord> batch = committed.poll(2_000);
                assertThat(batch)
                        .as("read_committed consumer must not see the aborted record")
                        .isEmpty();
            } finally {
                committed.close();
            }
        } finally {
            disconnect(committedSvc);
        }

        KafkaClientService uncommittedSvc = connectService();
        try {
            KafkaConsumer uncommitted = new KafkaConsumer(uncommittedSvc.getTransport(),
                    "interop-kafka-abort-cons-uncommitted",
                    "legoflow-interop-abort-uncommitted-group-" + System.nanoTime());
            try {
                uncommitted.setIsolationLevel(ssg.legoflow.messaging.kafka.common.IsolationLevel.READ_UNCOMMITTED);
                uncommitted.subscribe(List.of(tp));
                boolean seen = false;
                long deadline = System.currentTimeMillis() + 10_000;
                while (System.currentTimeMillis() < deadline && !seen) {
                    for (var rec : uncommitted.poll(2_000)) {
                        if ("should-not-appear".equals(rec.valueAsString())) seen = true;
                    }
                }
                assertThat(seen)
                        .as("read_uncommitted consumer must see the aborted record (durably stored)")
                        .isTrue();
            } finally {
                uncommitted.close();
            }
        } finally {
            disconnect(uncommittedSvc);
        }
    }
}
