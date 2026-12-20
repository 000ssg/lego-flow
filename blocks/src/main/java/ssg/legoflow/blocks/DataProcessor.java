package ssg.legoflow.blocks;

public interface DataProcessor<I, O> extends AutoCloseable {

    @SuppressWarnings("unchecked")
    void consume(Context ctx, I... data);

    /**
     * Single-item consume (opt_2 P1-6): the one-item form of
     * {@link #consume} for protocol cores that read ONE item per call.
     * The base-class implementation ({@code AbstractDataProcessor})
     * builds the single-element array exactly once, in one place, and
     * runs the same filter/convert/accept pipeline as the varargs form —
     * a filter MAY return the input array unchanged (the in-contract
     * pass-through shape) and the pipeline reuses it without copying.
     *
     * <p>Default: delegates to the varargs form — custom DP
     * implementations that do not override this keep the current
     * behavior.
     *
     * @param ctx  the processing context
     * @param item the single item
     */
    default void consumeSingle(Context ctx, I item) {
        consume(ctx, item);
    }

    @SuppressWarnings("unchecked")
    void produce(Context ctx, I... data);

    @SuppressWarnings("unchecked")
    void accept(Context ctx, O... data);

    @SuppressWarnings("unchecked")
    void submit(Context ctx, O... data);

    /**
     * Single-item submit (opt_2 P1-6): the one-item form of
     * {@link #submit} — the base-class implementation builds the
     * single-element array exactly once and runs the same
     * filter/convert/produce pipeline as the varargs form.
     *
     * <p>Default: delegates to the varargs form (see
     * {@link #consumeSingle}).
     *
     * @param ctx  the processing context
     * @param item the single item
     */
    default void submitSingle(Context ctx, O item) {
        submit(ctx, item);
    }

    ProcessorState getState();

    void addStateListener(StateListener listener);

    void removeStateListener(StateListener listener);

    ProcessorStatistics getStatistics();

    void addInputFilter(DataFilter<I> filter);

    void addOutputFilter(DataFilter<O> filter);

    @Override
    void close();
}
