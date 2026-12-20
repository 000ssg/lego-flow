package ssg.legoflow.blocks;

/**
 * Data filter (DF): transforms, validates, or rejects items at a DP
 * boundary (opt_2 P1-6 contract).
 *
 * <p><b>Pass-through shape:</b> a filter MAY return the input array
 * unchanged when it has nothing to do — the DP pipeline reuses the
 * array reference without copying (a filter that ALLOCATES a fresh
 * array on every pass is out of the common-case contract: it turns the
 * no-op stage into a per-consume allocation). A transforming filter
 * returns a fresh array with the transformed items; a filter that
 * rejects everything returns {@code null} or an empty array — the DP
 * pipeline treats both as "no data" and stops the stage.
 *
 * @param <T> the item type
 */
public interface DataFilter<T> extends AutoCloseable {

    @SuppressWarnings("unchecked")
    T[] filter(Context ctx, T... data);

    ProcessorState getState();

    ProcessorStatistics getStatistics();

    @Override
    void close();
}
