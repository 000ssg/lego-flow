package ssg.legoflow.messaging.kafka.common;

/**
 * Fetch / ListOffsets {@code IsolationLevel} wire values (int8), per the 3.6.1 spec
 * ({@code doc/spec/message/FetchRequest.json} and {@code ListOffsetsRequest.json}):
 *
 * <blockquote>
 * "This setting controls the visibility of transactional records. Using
 * READ_UNCOMMITTED (isolation_level = 0) makes all records visible. With
 * READ_COMMITTED (isolation_level = 1), non-transactional and COMMITTED
 * transactional records are visible. To be more concrete, READ_COMMITTED returns
 * all data from offsets smaller than the current LSO (last stable offset), and
 * enables the inclusion of the list of aborted transactions in the result,
 * which allows consumers to discard ABORTED transactional records."
 * </blockquote>
 *
 * <p>The reference client's consumer default ({@code isolation.level}) is
 * {@code READ_COMMITTED}; its ListOffsets default is {@code READ_UNCOMMITTED}
 * (offset lookups report the true log end, markers included).
 *
 * @since 0.1.0
 */
public final class IsolationLevel {

    /** All records visible, including ABORTED transactional data (no aborted list, no LSO clamp). */
    public static final int READ_UNCOMMITTED = 0;

    /** Records below LSO only; the response carries the aborted-transaction list the
     *  client must use to hide aborted data (see the reference client's CompletedFetch). */
    public static final int READ_COMMITTED = 1;

    private IsolationLevel() {
    }
}
