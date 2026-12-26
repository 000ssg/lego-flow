package ssg.legoflow.messaging.kafka.protocol;

import java.util.List;

/**
 * AddPartitionsToTxn response (API key 24).
 *
 * @param transactionalId the client's transactional id — the
 *                        {@code ResultsByTransaction} key in the v4
 *                        (KIP-482 batched) response; a real broker
 *                        echoes the request's id. {@code null} =
 *                        unspecified (written as a null compact string
 *                        in v4). Ignored by v0–v3 (no such field).
 * @param topics the per-topic responses
 * @since 0.1.0
 */
public record AddPartitionsToTxnResponse(String transactionalId, List<TopicResponse> topics) {

    /**
     * Convenience constructor without a transactional id (the pre-fix
     * shape; v4 writes it as a null compact string).
     */
    public AddPartitionsToTxnResponse(List<TopicResponse> topics) {
        this(null, topics);
    }

    /**
     * Per-topic response.
     *
     * @param name       the topic name
     * @param partitions the per-partition responses
     */
    public record TopicResponse(String name, List<PartitionResponse> partitions) {
    }

    /**
     * Per-partition response.
     *
     * @param partitionIndex the partition index
     * @param errorCode      the error code
     */
    public record PartitionResponse(int partitionIndex, short errorCode) {
    }
}
