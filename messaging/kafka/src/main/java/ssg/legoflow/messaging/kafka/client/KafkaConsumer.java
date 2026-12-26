package ssg.legoflow.messaging.kafka.client;

import ssg.legoflow.messaging.kafka.codec.KafkaCodec;
import ssg.legoflow.messaging.kafka.codec.MetadataCodec;
import ssg.legoflow.messaging.kafka.common.*;
import ssg.legoflow.messaging.kafka.broker.ConsumerGroupCoordinator;
import ssg.legoflow.messaging.kafka.broker.PartitionAssigner;
import ssg.legoflow.messaging.kafka.broker.RangeAssigner;
import ssg.legoflow.messaging.kafka.broker.StickyAssigner;
import ssg.legoflow.messaging.kafka.protocol.*;
import ssg.legoflow.messaging.kafka.record.RecordBatch;
import ssg.legoflow.service.channel.ByteTransport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
/**
 * Kafka consumer client with group membership support.
 *
 * <p>Features:
 * <ul>
 *   <li>Consumer group join/sync/heartbeat</li>
 *   <li>Partition assignment</li>
 *   <li>Offset management (auto-commit or manual)</li>
 *   <li>Seek to offset/beginning/end</li>
 *   <li>Poll loop</li>
 *   <li>Rebalance listener</li>
 * </ul>
 *
 * @since 0.1.0
 */
public final class KafkaConsumer implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(KafkaConsumer.class);

    private final KafkaConnection connection;
    private final String groupId;
    private final List<String> subscribedTopics = new ArrayList<>();
    private final boolean autoCommit;
    private final long autoCommitIntervalMs;
    private final int sessionTimeoutMs;
    private final int maxPollRecords;

    // Group state
    private volatile String memberId = "";
    private volatile int generationId = -1;
    private volatile boolean isLeader = false;

    // Partition assignments and offsets
    private final Map<TopicPartition, Long> currentPositions = new ConcurrentHashMap<>();
    private final Set<TopicPartition> assignedPartitions = ConcurrentHashMap.newKeySet();

    // Heartbeat
    private final ScheduledExecutorService heartbeatExecutor = Executors.newSingleThreadScheduledExecutor(
            Thread.ofVirtual().name("kafka-heartbeat-", 0).factory());
    private volatile ScheduledFuture<?> heartbeatFuture;

    // Auto-commit
    private volatile long lastCommitTime = System.currentTimeMillis();

    // Assignment strategy
    private volatile String assignmentStrategy = "range";

    // Fetch isolation level. Default READ_COMMITTED — the reference client's
    // consumer default (isolation.level). READ_UNCOMMITTED fetches no
    // aborted-transaction list and the client-side filter below is a no-op.
    private volatile int isolationLevel = IsolationLevel.READ_COMMITTED;

    // State
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private volatile RebalanceListener rebalanceListener;

    /**
     * Creates a new Kafka consumer over an injected transport.
     *
     * @param transport           the connection transport (service layer or in-memory pair)
     * @param clientId            the client ID
     * @param groupId             the consumer group ID
     * @param autoCommit          whether to auto-commit offsets
     * @param autoCommitIntervalMs  the auto-commit interval
     * @param sessionTimeoutMs    the session timeout
     * @param maxPollRecords      the max records per poll
     */
    public KafkaConsumer(ByteTransport transport, String clientId, String groupId,
                         boolean autoCommit, long autoCommitIntervalMs,
                         int sessionTimeoutMs, int maxPollRecords) {
        this.connection = new KafkaConnection(transport, clientId);
        this.groupId = groupId;
        this.autoCommit = autoCommit;
        this.autoCommitIntervalMs = autoCommitIntervalMs;
        this.sessionTimeoutMs = sessionTimeoutMs;
        this.maxPollRecords = maxPollRecords;
    }

    /**
     * Creates a consumer with defaults.
     *
     * @param transport  the connection transport
     * @param clientId   the client ID
     * @param groupId    the consumer group ID
     */
    public KafkaConsumer(ByteTransport transport, String clientId, String groupId) {
        this(transport, clientId, groupId, true, 5000, 10000, 500);
    }

    /** Exposes the underlying connection (for tests). */
    KafkaConnection connection() {
        return connection;
    }

    /**
     * Sets the rebalance listener.
     *
     * @param listener the listener
     */
    public void setRebalanceListener(RebalanceListener listener) {
        this.rebalanceListener = listener;
    }

    /**
     * Sets the partition assignment strategy.
     *
     * <p>Supported strategies:
     * <ul>
     *   <li>{@code "range"} — default range-based assignment</li>
     *   <li>{@code "sticky"} — sticky assignment that minimizes partition movement</li>
     *   <li>{@code "cooperative-sticky"} — cooperative sticky rebalance (KIP-429):
     *       only revokes actually-moved partitions instead of all partitions</li>
     * </ul>
     *
     * @param strategy the assignment strategy name
     */
    public void setAssignmentStrategy(String strategy) {
        this.assignmentStrategy = strategy;
    }

    /**
     * Returns the current assignment strategy.
     *
     * @return the assignment strategy name
     */
    public String assignmentStrategy() {
        return assignmentStrategy;
    }

    /**
     * Sets the fetch isolation level (effective from the next {@link #poll(long)}).
     *
     * @param level {@link IsolationLevel#READ_UNCOMMITTED} (0) or
     *              {@link IsolationLevel#READ_COMMITTED} (1)
     */
    public void setIsolationLevel(int level) {
        this.isolationLevel = level;
    }

    /**
     * Returns the current fetch isolation level.
     *
     * @return the isolation level
     */
    public int isolationLevel() {
        return isolationLevel;
    }

    /**
     * Subscribes to topics and joins the consumer group.
     *
     * @param topics the topics to subscribe to
     * @throws IOException if subscription fails
     */
    public void subscribe(List<String> topics) throws IOException {
        if (!connection.isConnected()) {
            throw new IOException("Connection not open");
        }
        connection.ensureNegotiated();
        subscribedTopics.clear();
        subscribedTopics.addAll(topics);
        joinGroup();
    }

    /**
     * Polls for records.
     *
     * @param timeoutMs the poll timeout in milliseconds
     * @return the consumed records
     * @throws IOException if the poll fails
     */
    public List<ConsumerRecord> poll(long timeoutMs) throws IOException {
        if (closed.get()) throw new IllegalStateException("Consumer is closed");

        // Auto-commit if needed
        if (autoCommit && System.currentTimeMillis() - lastCommitTime > autoCommitIntervalMs) {
            commitSync();
        }

        if (assignedPartitions.isEmpty()) {
            return List.of();
        }

        // Build fetch request
        Map<String, List<FetchRequest.PartitionFetch>> byTopic = new LinkedHashMap<>();
        for (TopicPartition tp : assignedPartitions) {
            long offset = currentPositions.getOrDefault(tp, 0L);
            byTopic.computeIfAbsent(tp.topic(), k -> new ArrayList<>())
                    .add(new FetchRequest.PartitionFetch(tp.partition(), offset, 1048576));
        }
        List<FetchRequest.TopicFetch> topics = new ArrayList<>();
        for (var entry : byTopic.entrySet()) {
            topics.add(new FetchRequest.TopicFetch(entry.getKey(), entry.getValue()));
        }

        FetchRequest request = new FetchRequest(-1, (int) timeoutMs, 1, 10485760, isolationLevel, topics);
        short fetchVersion = connection.getNegotiatedVersion(ApiKey.FETCH.key());
        byte[] payload = KafkaCodec.encodeFetchRequest(fetchVersion, request);
        ByteBuffer resp = connection.sendAndReceive(ApiKey.FETCH.key(), fetchVersion, payload);
        FetchResponse response = KafkaCodec.decodeFetchResponse(fetchVersion, resp);

        LOG.debug("Fetch v{}: topics={}, partitions={}", fetchVersion,
                response.topics().size(),
                response.topics().stream().mapToInt(t -> t.partitions().size()).sum());
        for (var tr : response.topics()) {
            for (var pr : tr.partitions()) {
                LOG.debug("  Topic {} partition {} error={} hwm={} lso={} lstart={} aborted={} recordsLen={}",
                        tr.name(), pr.partitionIndex(), pr.errorCode(),
                        pr.highWatermark(), pr.lastStableOffset(),
                        pr.logStartOffset(), pr.abortedTransactions() != null ? pr.abortedTransactions().size() : 0,
                        pr.records() != null ? pr.records().length : 0);
            }
        }

        List<ConsumerRecord> records = new ArrayList<>();
        for (var tr : response.topics()) {
            for (var pr : tr.partitions()) {
                if (pr.errorCode() != KafkaErrors.NONE.code()) continue;
                if (pr.records() == null || pr.records().length == 0) continue;

                // Decode record batches. For read_committed the fetch response
                // carries the aborted-transaction list {producerId, firstOffset};
                // hiding the aborted data is the CLIENT's job (mirrors the
                // reference client's CompletedFetch): a producer's window opens
                // when an entry's firstOffset <= batch.lastOffset and closes when
                // that producer's ABORT marker batch is seen. Batches inside an
                // open window are skipped whole, with the position advanced past
                // them.
                var abortedProducers = new HashSet<Long>();
                var pendingAborts = new ArrayList<FetchResponse.AbortedTransaction>(
                        pr.abortedTransactions() != null ? pr.abortedTransactions() : List.of());
                pendingAborts.sort(Comparator.comparingLong(FetchResponse.AbortedTransaction::firstOffset));
                int abortPtr = 0;

                // Decode record batches
                ByteBuffer recBuf = ByteBuffer.wrap(pr.records());
                while (recBuf.hasRemaining() && records.size() < maxPollRecords) {
                    try {
                        RecordBatch batch = RecordBatch.decode(recBuf);
                        // Control batches (txn commit/abort markers, attributes
                        // bit 0x20) are never surfaced as data — the reference
                        // client skips them (a leaked marker would reach
                        // poll() output as an empty-key garbage-value record).
                        long lastOffset = batch.baseOffset() + batch.lastOffsetDelta();
                        if (batch.producerId() != -1) {
                            // Mirror of the reference client's
                            // consumeAbortedTransactionsUpTo(batch.lastOffset()):
                            // run for EVERY batch that carries a producer id
                            // (data and control alike) before the batch's own
                            // transaction checks.
                            while (abortPtr < pendingAborts.size()
                                    && pendingAborts.get(abortPtr).firstOffset() <= lastOffset) {
                                abortedProducers.add(pendingAborts.get(abortPtr).producerId());
                                abortPtr++;
                            }
                            if (batch.controlBatch()) {
                                // An ABORT marker batch (control record key is
                                // {version int16, type int16}; type 0 = ABORT)
                                // closes the producer's aborted window.
                                if (!batch.records().isEmpty()) {
                                    byte[] key = batch.records().get(0).key();
                                    if (key != null && key.length >= 4
                                            && ByteBuffer.wrap(key).getShort(2) == 0) {
                                        abortedProducers.remove(batch.producerId());
                                    }
                                }
                                continue;
                            }
                            if (abortedProducers.contains(batch.producerId())) {
                                // Aborted batch: skip whole, advance past it
                                // (isBatchAborted — the batch is transactional
                                // by construction: it has a producer id).
                                TopicPartition tp = new TopicPartition(tr.name(), pr.partitionIndex());
                                currentPositions.put(tp, lastOffset + 1);
                                continue;
                            }
                        } else if (batch.controlBatch()) {
                            continue;
                        }
                        for (var rec : batch.records()) {
                            long offset = batch.baseOffset() + rec.offsetDelta();
                            records.add(new ConsumerRecord(
                                    tr.name(), pr.partitionIndex(), offset,
                                    rec.key(), rec.value(), rec.headers()));

                            // Update position
                            TopicPartition tp = new TopicPartition(tr.name(), pr.partitionIndex());
                            currentPositions.put(tp, offset + 1);
                        }
                    } catch (Exception e) {
                        LOG.debug("Error decoding record batch: {}", e.getMessage());
                        break;
                    }
                }
            }
        }

        return records;
    }

    /**
     * Commits current offsets synchronously.
     *
     * @throws IOException if the commit fails
     */
    public void commitSync() throws IOException {
        if (currentPositions.isEmpty()) return;

        Map<String, List<OffsetCommitRequest.PartitionOffset>> byTopic = new LinkedHashMap<>();
        for (var entry : currentPositions.entrySet()) {
            byTopic.computeIfAbsent(entry.getKey().topic(), k -> new ArrayList<>())
                    .add(new OffsetCommitRequest.PartitionOffset(
                            entry.getKey().partition(), entry.getValue(), null));
        }
        List<OffsetCommitRequest.TopicOffsets> topics = new ArrayList<>();
        for (var entry : byTopic.entrySet()) {
            topics.add(new OffsetCommitRequest.TopicOffsets(entry.getKey(), entry.getValue()));
        }

        OffsetCommitRequest request = new OffsetCommitRequest(groupId, generationId, memberId, topics);
        short offsetCommitVersion = connection.getNegotiatedVersion(ApiKey.OFFSET_COMMIT.key());
        byte[] payload = KafkaCodec.encodeOffsetCommitRequest(offsetCommitVersion, request);
        connection.sendAndReceive(ApiKey.OFFSET_COMMIT.key(), offsetCommitVersion, payload);
        lastCommitTime = System.currentTimeMillis();
    }

    /**
     * Seeks to a specific offset for a partition.
     *
     * @param tp     the topic-partition
     * @param offset the offset to seek to
     */
    public void seek(TopicPartition tp, long offset) {
        currentPositions.put(tp, offset);
    }

    /**
     * Seeks to the beginning of all assigned partitions.
     */
    public void seekToBeginning() {
        for (TopicPartition tp : assignedPartitions) {
            currentPositions.put(tp, 0L);
        }
    }

    /**
     * Returns the current position for a partition.
     *
     * @param tp the topic-partition
     * @return the current position, or -1 if not assigned
     */
    public long position(TopicPartition tp) {
        return currentPositions.getOrDefault(tp, -1L);
    }

    /**
     * Returns the assigned partitions.
     *
     * @return the assigned partitions
     */
    public Set<TopicPartition> assignment() {
        return Collections.unmodifiableSet(assignedPartitions);
    }

    /**
     * Returns the member ID.
     *
     * @return the member ID
     */
    public String memberId() {
        return memberId;
    }

    /**
     * Returns the generation ID.
     *
     * @return the generation ID
     */
    public int generationId() {
        return generationId;
    }

    // --- Group protocol ---

    private void joinGroup() throws IOException {
        // Find the group coordinator first — COORDINATOR_NOT_AVAILABLE is transient
        // during broker startup / rebalance, so retry a few times.
        FindCoordinatorResponse coordResp = null;
        IOException lastCoordError = null;
        for (int attempt = 0; attempt < 5; attempt++) {
            coordResp = findCoordinator(groupId, FindCoordinatorRequest.KEY_TYPE_GROUP);
            if (coordResp.errorCode() == KafkaErrors.NONE.code()) {
                break;
            }
            KafkaErrors error = KafkaErrors.forCode(coordResp.errorCode());
            if (error != KafkaErrors.COORDINATOR_NOT_AVAILABLE) {
                throw new IOException("FindCoordinator failed: " + error.message());
            }
            lastCoordError = new IOException("FindCoordinator failed: " + error.message()
                    + " — retrying (" + (attempt + 1) + "/5)");
            try {
                Thread.sleep(500L * (attempt + 1));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw lastCoordError;
            }
        }
        if (coordResp == null || coordResp.errorCode() != KafkaErrors.NONE.code()) {
            throw new IOException("FindCoordinator failed: "
                    + (coordResp != null ? KafkaErrors.forCode(coordResp.errorCode()).message() : "null response"));
        }

        // Encode subscription metadata
        byte[] metadata = ConsumerGroupCoordinator.encodeSubscription(subscribedTopics);

        // Rejoin loop: the broker may assign a new member id and ask us to rejoin.
        // We retry with the new memberId until the join succeeds.
        for (int attempt = 0; attempt < 10; attempt++) {
            JoinGroupRequest request = new JoinGroupRequest(
                    groupId, sessionTimeoutMs, sessionTimeoutMs, memberId, "consumer",
                    List.of(new JoinGroupRequest.Protocol(assignmentStrategy, metadata)));

            short version = connection.getNegotiatedVersion(ApiKey.JOIN_GROUP.key());
            byte[] payload = KafkaCodec.encodeJoinGroupRequest(version, request);
            ByteBuffer resp = connection.sendAndReceive(ApiKey.JOIN_GROUP.key(), version, payload);
            JoinGroupResponse response = KafkaCodec.decodeJoinGroupResponse(version, resp);

            LOG.debug("JoinGroup v{}: errorCode={} ({}) memberId='{}' generationId={}",
                    version, response.errorCode(), KafkaErrors.forCode(response.errorCode()).message(),
                    response.memberId(), response.generationId());

            if (response.errorCode() == KafkaErrors.REJOIN_GROUP.code()
                    || (response.errorCode() != KafkaErrors.NONE.code() && !response.memberId().isEmpty())) {
                // Broker assigned a new member id — update and retry.
                // Some brokers return UNKNOWN_SERVER_ERROR instead of REJOIN_GROUP when
                // the member id is empty, but still populate the memberId field.
                this.memberId = response.memberId();
                LOG.debug("Rejoining group '{}' with new memberId={} (errorCode={})",
                        groupId, memberId, KafkaErrors.forCode(response.errorCode()).message());
                continue;
            }

            if (response.errorCode() != KafkaErrors.NONE.code()) {
                throw new IOException("JoinGroup failed: " + KafkaErrors.forCode(response.errorCode())
                        + " (raw=" + response.errorCode() + ")");
            }

            this.memberId = response.memberId();
            this.generationId = response.generationId();
            this.isLeader = response.leader().equals(memberId);

            LOG.info("Joined group '{}': memberId={}, generationId={}, isLeader={}",
                    groupId, memberId, generationId, isLeader);

            // Sync group
            syncGroup(response);

            // Start heartbeat
            startHeartbeat();

            // Fetch committed offsets
            fetchCommittedOffsets();
            return;
        }

        throw new IOException("JoinGroup failed: exceeded max rejoin attempts for group '" + groupId + "'");
    }

    private void syncGroup(JoinGroupResponse joinResponse) throws IOException {
        List<SyncGroupRequest.Assignment> assignments = new ArrayList<>();

        if (isLeader) {
            // Leader performs partition assignment (range assignor)
            assignments = assignPartitions(joinResponse);
        }

        SyncGroupRequest request = new SyncGroupRequest(groupId, generationId, memberId, assignments);
        short version = connection.getNegotiatedVersion(ApiKey.SYNC_GROUP.key());
        byte[] payload = KafkaCodec.encodeSyncGroupRequest(version, request);
        ByteBuffer resp = connection.sendAndReceive(ApiKey.SYNC_GROUP.key(), version, payload);
        SyncGroupResponse response = KafkaCodec.decodeSyncGroupResponse(version, resp);

        if (response.errorCode() != KafkaErrors.NONE.code()) {
            throw new IOException("SyncGroup failed: " + KafkaErrors.forCode(response.errorCode()));
        }

        // Parse assignment
        Set<TopicPartition> oldPartitions = new LinkedHashSet<>(assignedPartitions);
        List<TopicPartition> newPartitions = ConsumerGroupCoordinator.decodeAssignment(response.assignment());
        Set<TopicPartition> newPartitionSet = new LinkedHashSet<>(newPartitions);

        if ("cooperative-sticky".equals(assignmentStrategy)) {
            // Cooperative rebalance: only revoke partitions that actually moved
            Set<TopicPartition> revoked = new LinkedHashSet<>(oldPartitions);
            revoked.removeAll(newPartitionSet);

            Set<TopicPartition> added = new LinkedHashSet<>(newPartitionSet);
            added.removeAll(oldPartitions);

            // Update assignments
            assignedPartitions.clear();
            assignedPartitions.addAll(newPartitions);

            // Initialize positions for new partitions
            for (TopicPartition tp : newPartitions) {
                currentPositions.putIfAbsent(tp, 0L);
            }

            // Notify listener — only for actually changed partitions
            if (rebalanceListener != null) {
                if (!revoked.isEmpty()) {
                    rebalanceListener.onPartitionsRevoked(revoked);
                }
                if (!added.isEmpty()) {
                    rebalanceListener.onPartitionsAssigned(added);
                }
            }
        } else {
            // Eager rebalance: revoke all, assign all (existing behavior)
            assignedPartitions.clear();
            assignedPartitions.addAll(newPartitions);

            // Initialize positions for new partitions
            for (TopicPartition tp : newPartitions) {
                currentPositions.putIfAbsent(tp, 0L);
            }

            // Notify listener
            if (rebalanceListener != null) {
                if (!oldPartitions.isEmpty()) {
                    rebalanceListener.onPartitionsRevoked(oldPartitions);
                }
                if (!newPartitions.isEmpty()) {
                    rebalanceListener.onPartitionsAssigned(newPartitions);
                }
            }
        }

        LOG.info("Assigned partitions: {}", assignedPartitions);
    }

    private List<SyncGroupRequest.Assignment> assignPartitions(JoinGroupResponse joinResponse) throws IOException {
        // Fetch metadata for subscribed topics
        short metaVersion = connection.getNegotiatedVersion(ApiKey.METADATA.key());
        byte[] metaPayload = KafkaCodec.encodeMetadataRequest(metaVersion, new MetadataRequest(subscribedTopics));
        ByteBuffer metaResp = connection.sendAndReceive(ApiKey.METADATA.key(), metaVersion, metaPayload);
        MetadataResponse metadata = KafkaCodec.decodeMetadataResponse(metaVersion, metaResp);

        // Collect all topic-partitions
        List<TopicPartition> allPartitions = new ArrayList<>();
        for (var t : metadata.topics()) {
            if (t.errorCode() == KafkaErrors.NONE.code()) {
                for (var p : t.partitions()) {
                    allPartitions.add(new TopicPartition(t.name(), p.partitionIndex()));
                }
            }
        }

        List<String> memberIds = joinResponse.members().stream()
                .map(JoinGroupResponse.Member::memberId).sorted().toList();

        // Build current assignment from member metadata (for sticky/cooperative)
        Map<String, List<TopicPartition>> currentAssignment = new LinkedHashMap<>();
        for (String mid : memberIds) {
            currentAssignment.put(mid, new ArrayList<>()); // default empty
        }

        // Select assigner based on strategy
        PartitionAssigner assigner = switch (assignmentStrategy) {
            case "sticky", "cooperative-sticky" -> new StickyAssigner();
            default -> new RangeAssigner();
        };

        Map<String, List<TopicPartition>> memberPartitions = assigner.assign(memberIds, allPartitions, currentAssignment);

        // Encode assignments
        List<SyncGroupRequest.Assignment> assignments = new ArrayList<>();
        for (var entry : memberPartitions.entrySet()) {
            byte[] assignmentBytes = ConsumerGroupCoordinator.encodeAssignment(entry.getValue());
            assignments.add(new SyncGroupRequest.Assignment(entry.getKey(), assignmentBytes));
        }
        return assignments;
    }

    private void fetchCommittedOffsets() throws IOException {
        if (assignedPartitions.isEmpty()) return;

        Map<String, List<Integer>> byTopic = new LinkedHashMap<>();
        for (TopicPartition tp : assignedPartitions) {
            byTopic.computeIfAbsent(tp.topic(), k -> new ArrayList<>()).add(tp.partition());
        }
        List<OffsetFetchRequest.TopicPartitions> topics = new ArrayList<>();
        for (var entry : byTopic.entrySet()) {
            topics.add(new OffsetFetchRequest.TopicPartitions(entry.getKey(), entry.getValue()));
        }

        OffsetFetchRequest request = new OffsetFetchRequest(groupId, topics);
        short offsetFetchVersion = connection.getNegotiatedVersion(ApiKey.OFFSET_FETCH.key());
        byte[] payload = KafkaCodec.encodeOffsetFetchRequest(offsetFetchVersion, request);
        ByteBuffer resp = connection.sendAndReceive(ApiKey.OFFSET_FETCH.key(), offsetFetchVersion, payload);
        OffsetFetchResponse response = KafkaCodec.decodeOffsetFetchResponse(offsetFetchVersion, resp);

        for (var t : response.topics()) {
            for (var p : t.partitions()) {
                if (p.committedOffset() >= 0) {
                    currentPositions.put(new TopicPartition(t.name(), p.partitionIndex()),
                            p.committedOffset());
                }
            }
        }
    }

    private void startHeartbeat() {
        if (heartbeatFuture != null) heartbeatFuture.cancel(false);
        heartbeatFuture = heartbeatExecutor.scheduleAtFixedRate(() -> {
            try {
                sendHeartbeat();
            } catch (IOException e) {
                LOG.warn("Heartbeat failed: {}", e.getMessage());
            }
        }, sessionTimeoutMs / 3, sessionTimeoutMs / 3, TimeUnit.MILLISECONDS);
    }

    private void sendHeartbeat() throws IOException {
        short version = connection.getNegotiatedVersion(ApiKey.HEARTBEAT.key());
        byte[] payload = KafkaCodec.encodeHeartbeatRequest(
                version, new HeartbeatRequest(groupId, generationId, memberId));
        ByteBuffer resp = connection.sendAndReceive(ApiKey.HEARTBEAT.key(), version, payload);
        HeartbeatResponse response = KafkaCodec.decodeHeartbeatResponse(version, resp);

        if (response.errorCode() == KafkaErrors.REBALANCE_IN_PROGRESS.code()) {
            LOG.info("Rebalance triggered, rejoining group");
            joinGroup();
        } else if (response.errorCode() != KafkaErrors.NONE.code()) {
            LOG.warn("Heartbeat error: {}", KafkaErrors.forCode(response.errorCode()));
        }
    }

    /**
     * Leaves the consumer group and closes the consumer.
     *
     * @throws IOException if the leave request fails
     */
    public void leaveGroup() throws IOException {
        if (!memberId.isEmpty()) {
            short version = connection.getNegotiatedVersion(ApiKey.LEAVE_GROUP.key());
            byte[] payload = KafkaCodec.encodeLeaveGroupRequest(
                    version, new LeaveGroupRequest(groupId, memberId));
            connection.sendAndReceive(ApiKey.LEAVE_GROUP.key(), version, payload);
            LOG.info("Left group '{}'", groupId);
        }
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            if (heartbeatFuture != null) heartbeatFuture.cancel(false);
            heartbeatExecutor.close();
            try {
                if (autoCommit) commitSync();
            } catch (IOException e) {
                LOG.debug("Error committing on close", e);
            }
            try {
                leaveGroup();
            } catch (IOException e) {
                LOG.debug("Error leaving group on close", e);
            }
            connection.close();
        }
    }

    private FindCoordinatorResponse findCoordinator(String key, byte keyType) throws IOException {
        short version = connection.getNegotiatedVersion(ApiKey.FIND_COORDINATOR.key());
        byte[] payload = KafkaCodec.encodeFindCoordinatorRequest(version, new FindCoordinatorRequest(key, keyType));
        ByteBuffer resp = connection.sendAndReceive(ApiKey.FIND_COORDINATOR.key(), version, payload);
        return KafkaCodec.decodeFindCoordinatorResponse(version, resp);
    }
}
