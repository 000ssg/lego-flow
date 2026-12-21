package ssg.legoflow.messaging.kafka.client;

import ssg.legoflow.messaging.kafka.codec.KafkaCodec;
import ssg.legoflow.messaging.kafka.codec.MetadataCodec;
import ssg.legoflow.messaging.kafka.common.*;
import ssg.legoflow.messaging.kafka.protocol.*;
import ssg.legoflow.messaging.kafka.record.Compression;
import ssg.legoflow.messaging.kafka.record.Record;
import ssg.legoflow.messaging.kafka.record.RecordBatch;
import ssg.legoflow.service.channel.ByteTransport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
/**
 * Kafka producer client.
 *
 * <p>Features:
 * <ul>
 *   <li>Configurable partitioner (key hash, round-robin)</li>
 *   <li>Record batching</li>
 *   <li>Compression (gzip)</li>
 *   <li>Configurable acks (0/1/all)</li>
 *   <li>Retries with backoff</li>
 *   <li>Idempotent mode</li>
 *   <li>Transactional mode</li>
 * </ul>
 *
 * @since 0.1.0
 */
public final class KafkaProducer implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(KafkaProducer.class);

    private final KafkaConnection connection;
    private final Partitioner partitioner;
    private final short acks;
    private final int retries;
    private final long retryBackoffMs;
    private final Compression compression;
    private final int timeoutMs;
    private final boolean idempotent;
    private final String transactionalId;

    // Metadata cache
    private final Map<String, Integer> topicPartitionCounts = new ConcurrentHashMap<>();

    // Idempotent producer state
    private volatile long producerId = -1;
    private volatile short producerEpoch = -1;
    private final Map<TopicPartition, AtomicInteger> sequenceNumbers = new ConcurrentHashMap<>();

    // Transaction state
    private volatile boolean inTransaction = false;

    /**
     * Creates a new Kafka producer over an injected transport.
     *
     * @param transport       the connection transport (service layer or in-memory pair)
     * @param clientId        the client ID
     * @param partitioner     the partitioner strategy
     * @param acks            the acknowledgment mode (-1, 0, 1)
     * @param retries         the number of retries
     * @param retryBackoffMs  the retry backoff in milliseconds
     * @param compression     the compression type
     * @param idempotent      whether to enable idempotent mode
     * @param transactionalId the transactional ID (null for non-transactional)
     */
    public KafkaProducer(ByteTransport transport, String clientId, Partitioner partitioner,
                         short acks, int retries, long retryBackoffMs, Compression compression,
                         boolean idempotent, String transactionalId) {
        this.connection = new KafkaConnection(transport, clientId);
        this.partitioner = partitioner != null ? partitioner : Partitioner.keyHash();
        this.acks = acks;
        this.retries = retries;
        this.retryBackoffMs = retryBackoffMs;
        this.compression = compression;
        this.timeoutMs = 30000;
        this.idempotent = idempotent || transactionalId != null;
        this.transactionalId = transactionalId;
    }

    /**
     * Creates a simple non-idempotent producer.
     *
     * @param transport  the connection transport
     * @param clientId   the client ID
     */
    public KafkaProducer(ByteTransport transport, String clientId) {
        this(transport, clientId, null, (short) 1, 3, 100, Compression.NONE, false, null);
    }

    /**
     * Initializes the producer, verifying the connection and (if idempotent) obtaining a
     * producer ID.
     *
     * @throws IOException if connection is not open or initialization fails
     */
    public void init() throws IOException {
        if (!connection.isConnected()) {
            throw new IOException("Connection not open");
        }

        connection.ensureNegotiated();

        if (idempotent) {
            initProducerId();
        }
    }

    /** Exposes the underlying connection (for tests). */
    KafkaConnection connection() {
        return connection;
    }

    private void initProducerId() throws IOException {
        // Find the transaction coordinator first (only for transactional producers)
        if (transactionalId != null) {
            FindCoordinatorResponse coordResp = findCoordinator(transactionalId, FindCoordinatorRequest.KEY_TYPE_TRANSACTION);
            if (coordResp.errorCode() != KafkaErrors.NONE.code()) {
                throw new IOException("FindCoordinator failed: " + KafkaErrors.forCode(coordResp.errorCode()));
            }
        }

        // Retry loop: COORDINATOR_LOAD_IN_PROGRESS and NOT_COORDINATOR are transient
        // during broker startup / rebalance / leader election.
        IOException lastError = null;
        for (int attempt = 0; attempt < 5; attempt++) {
            short version = connection.getNegotiatedVersion(ApiKey.INIT_PRODUCER_ID.key());
            byte[] payload = KafkaCodec.encodeInitProducerIdRequest(version,
                    new InitProducerIdRequest(transactionalId, 60000));
            ByteBuffer resp = connection.sendAndReceive(ApiKey.INIT_PRODUCER_ID.key(), version, payload);
            InitProducerIdResponse response = KafkaCodec.decodeInitProducerIdResponse(version, resp);

            if (response.errorCode() == KafkaErrors.NONE.code()) {
                this.producerId = response.producerId();
                this.producerEpoch = response.producerEpoch();
                LOG.info("Initialized producer: id={}, epoch={}", producerId, producerEpoch);
                return;
            }

            KafkaErrors error = KafkaErrors.forCode(response.errorCode());
            if (error != KafkaErrors.COORDINATOR_LOAD_IN_PROGRESS
                    && error != KafkaErrors.NOT_COORDINATOR) {
                throw new IOException("InitProducerId failed: " + error.message());
            }
            lastError = new IOException("InitProducerId failed: " + error.message()
                    + " — retrying (" + (attempt + 1) + "/5)");
            try {
                Thread.sleep(500L * (attempt + 1));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw lastError;
            }
        }
        throw lastError;
    }

    private FindCoordinatorResponse findCoordinator(String key, byte keyType) throws IOException {
        short version = connection.getNegotiatedVersion(ApiKey.FIND_COORDINATOR.key());
        byte[] payload = KafkaCodec.encodeFindCoordinatorRequest(version, new FindCoordinatorRequest(key, keyType));
        ByteBuffer resp = connection.sendAndReceive(ApiKey.FIND_COORDINATOR.key(), version, payload);
        return KafkaCodec.decodeFindCoordinatorResponse(version, resp);
    }

    /**
     * Sends a record to a topic.
     *
     * @param topic the topic name
     * @param key   the record key (may be null)
     * @param value the record value
     * @return the produce result
     * @throws IOException if the send fails
     */
    public ProduceResult send(String topic, byte[] key, byte[] value) throws IOException {
        return send(topic, key, value, List.of());
    }

    /**
     * Sends a record to a topic with string key and value.
     *
     * @param topic the topic name
     * @param key   the string key (may be null)
     * @param value the string value
     * @return the produce result
     * @throws IOException if the send fails
     */
    public ProduceResult send(String topic, String key, String value) throws IOException {
        return send(topic,
                key != null ? key.getBytes(StandardCharsets.UTF_8) : null,
                value != null ? value.getBytes(StandardCharsets.UTF_8) : null);
    }

    /**
     * Sends a record to a topic with headers.
     *
     * @param topic   the topic name
     * @param key     the record key (may be null)
     * @param value   the record value
     * @param headers the record headers
     * @return the produce result
     * @throws IOException if the send fails
     */
    public ProduceResult send(String topic, byte[] key, byte[] value,
                              List<ssg.legoflow.messaging.kafka.record.Header> headers) throws IOException {
        // Determine partition
        int numPartitions = getPartitionCount(topic);
        int partition = partitioner.partition(topic, key, value, numPartitions);

        return sendToPartition(topic, partition, key, value, headers);
    }

    /**
     * Sends a record to a specific partition.
     *
     * @param topic     the topic name
     * @param partition the partition index
     * @param key       the record key (may be null)
     * @param value     the record value
     * @param headers   the record headers
     * @return the produce result
     * @throws IOException if the send fails
     */
    public ProduceResult sendToPartition(String topic, int partition, byte[] key, byte[] value,
                                         List<ssg.legoflow.messaging.kafka.record.Header> headers)
            throws IOException {

        // Build record batch. A batch produced while a transaction is open
        // MUST carry the IS_TRANSACTION attribute (0x10) with its
        // producerId/epoch/sequence: without the bit the broker stores it as
        // a plain (non-transactional) record — EndTxn(ABORT) then writes the
        // marker but the record was never registered in the transaction's
        // offset range, so it is served to read_committed consumers too.
        // (Verified live against cp-kafka KRaft: a batch stored without the
        // bit bypasses the txnindex/LSO machinery entirely.)
        long now = System.currentTimeMillis();
        RecordBatch batch = new RecordBatch()
                .baseOffset(0)
                .baseTimestamp(now)
                .maxTimestamp(now)
                .compression(compression)
                .producerId(producerId)
                .producerEpoch(producerEpoch)
                .transactional(inTransaction);

        if (idempotent) {
            TopicPartition tp = new TopicPartition(topic, partition);
            int seq = sequenceNumbers.computeIfAbsent(tp, k -> new AtomicInteger(0)).getAndIncrement();
            batch.baseSequence(seq);
        }

        Record record = new Record(0, 0L, key, value, headers != null ? headers : List.of());
        batch.records(List.of(record));
        batch.lastOffsetDelta(0);

        byte[] batchBytes = batch.encode();

        // Build produce request
        ProduceRequest request = new ProduceRequest(
                inTransaction ? transactionalId : null, acks, timeoutMs,
                List.of(new ProduceRequest.TopicData(topic,
                        List.of(new ProduceRequest.PartitionData(partition, batchBytes)))));

        short produceVersion = connection.getNegotiatedVersion(ApiKey.PRODUCE.key());
        byte[] payload = KafkaCodec.encodeProduceRequest(produceVersion, request);

        // Send with retries
        IOException lastError = null;
        for (int attempt = 0; attempt <= retries; attempt++) {
            try {
                ByteBuffer resp = connection.sendAndReceive(ApiKey.PRODUCE.key(), produceVersion, payload);
                ProduceResponse response = KafkaCodec.decodeProduceResponse(produceVersion, resp);

                for (var tr : response.responses()) {
                    for (var pr : tr.partitionResponses()) {
                        if (pr.errorCode() != KafkaErrors.NONE.code()) {
                            KafkaErrors error = KafkaErrors.forCode(pr.errorCode());
                            if (error == KafkaErrors.DUPLICATE_SEQUENCE_NUMBER) {
                                // Duplicate — return success (idempotent guarantee)
                                return new ProduceResult(topic, partition, pr.baseOffset());
                            }
                            throw new IOException("Produce failed: " + error.message());
                        }
                        return new ProduceResult(topic, partition, pr.baseOffset());
                    }
                }
                throw new IOException("Empty produce response");
            } catch (IOException e) {
                lastError = e;
                if (attempt < retries) {
                    try {
                        Thread.sleep(retryBackoffMs * (attempt + 1));
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw e;
                    }
                }
            }
        }
        throw lastError;
    }

    /**
     * Begins a transaction.
     *
     * @throws IllegalStateException if no transactional ID was configured
     */
    public void beginTransaction() {
        if (transactionalId == null) {
            throw new IllegalStateException("Cannot begin transaction without transactional ID");
        }
        inTransaction = true;
        LOG.debug("Transaction begun: {}", transactionalId);
    }

    /**
     * Adds partitions to the current transaction.
     *
     * @param partitions the partitions to add
     * @throws IOException if the request fails
     */
    public void addPartitionsToTransaction(List<TopicPartition> partitions) throws IOException {
        if (!inTransaction) throw new IllegalStateException("No active transaction");

        // Group by topic
        Map<String, List<Integer>> byTopic = new LinkedHashMap<>();
        for (TopicPartition tp : partitions) {
            byTopic.computeIfAbsent(tp.topic(), k -> new ArrayList<>()).add(tp.partition());
        }
        List<AddPartitionsToTxnRequest.TopicPartitions> topics = new ArrayList<>();
        for (var entry : byTopic.entrySet()) {
            topics.add(new AddPartitionsToTxnRequest.TopicPartitions(entry.getKey(), entry.getValue()));
        }

        short version = connection.getNegotiatedVersion(ApiKey.ADD_PARTITIONS_TO_TXN.key());
        byte[] payload = KafkaCodec.encodeAddPartitionsToTxnRequest(version,
                new AddPartitionsToTxnRequest(transactionalId, producerId, producerEpoch, topics));
        ByteBuffer resp = connection.sendAndReceive(
                ApiKey.ADD_PARTITIONS_TO_TXN.key(), version, payload);
        AddPartitionsToTxnResponse response = KafkaCodec.decodeAddPartitionsToTxnResponse(version, resp);

        for (var t : response.topics()) {
            for (var p : t.partitions()) {
                if (p.errorCode() != KafkaErrors.NONE.code()) {
                    throw new IOException("AddPartitionsToTxn failed: "
                            + KafkaErrors.forCode(p.errorCode()).message());
                }
            }
        }
    }

    /**
     * Commits the current transaction.
     *
     * @throws IOException if the commit fails
     */
    public void commitTransaction() throws IOException {
        endTransaction(true);
    }

    /**
     * Aborts the current transaction.
     *
     * @throws IOException if the abort fails
     */
    public void abortTransaction() throws IOException {
        endTransaction(false);
    }

    private void endTransaction(boolean commit) throws IOException {
        if (!inTransaction) throw new IllegalStateException("No active transaction");

        short version = connection.getNegotiatedVersion(ApiKey.END_TXN.key());
        byte[] payload = KafkaCodec.encodeEndTxnRequest(version,
                new EndTxnRequest(transactionalId, producerId, producerEpoch, commit));
        ByteBuffer resp = connection.sendAndReceive(ApiKey.END_TXN.key(), version, payload);
        EndTxnResponse response = KafkaCodec.decodeEndTxnResponse(version, resp);

        if (response.errorCode() != KafkaErrors.NONE.code()) {
            throw new IOException("EndTxn failed: " + KafkaErrors.forCode(response.errorCode()).message());
        }

        inTransaction = false;
        LOG.debug("Transaction {}: {}", commit ? "committed" : "aborted", transactionalId);
    }

    /**
     * Refreshes metadata for a topic.
     *
     * @param topic the topic name
     * @throws IOException if the request fails
     */
    public void refreshMetadata(String topic) throws IOException {
        short version = connection.getNegotiatedVersion(ApiKey.METADATA.key());
        byte[] payload = KafkaCodec.encodeMetadataRequest(version, new MetadataRequest(List.of(topic)));
        ByteBuffer resp = connection.sendAndReceive(ApiKey.METADATA.key(), version, payload);
        MetadataResponse response = KafkaCodec.decodeMetadataResponse(version, resp);

        for (var t : response.topics()) {
            if (t.errorCode() == KafkaErrors.NONE.code()) {
                topicPartitionCounts.put(t.name(), t.partitions().size());
            }
        }
    }

    private int getPartitionCount(String topic) throws IOException {
        Integer count = topicPartitionCounts.get(topic);
        if (count == null) {
            refreshMetadata(topic);
            count = topicPartitionCounts.get(topic);
        }
        return count != null && count > 0 ? count : 1;
    }

    /**
     * Result of a produce operation.
     *
     * @param topic      the topic
     * @param partition  the partition
     * @param offset     the assigned offset
     */
    public record ProduceResult(String topic, int partition, long offset) {
    }

    @Override
    public void close() {
        connection.close();
    }
}
