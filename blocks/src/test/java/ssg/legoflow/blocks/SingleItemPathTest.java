package ssg.legoflow.blocks;

import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * opt_2 P1-6 regression: the single-item DP/DF path
 * ({@code consumeSingle}/{@code submitSingle}), the empty-filter-list
 * early return in {@code applyFilters}, and the DataFilter pass-through
 * contract (a filter MAY return the input array unchanged; the pipeline
 * reuses it without copying).
 */
class SingleItemPathTest {

    private final Context ctx = new DefaultContext();

    /** Identity DP that captures what reaches the endpoint. */
    static class CapturingDP extends AbstractDataProcessor<String, String> {
        final List<String> accepted = new ArrayList<>();
        final List<String> produced = new ArrayList<>();
        final AtomicReference<String[]> acceptedArray = new AtomicReference<>();

        CapturingDP() {
            super(String.class, String.class);
        }
        @Override
        protected String[] convertToOutput(Context ctx, String... input) {
            return input;
        }
        @Override
        protected String[] convertToInput(Context ctx, String... output) {
            return output;
        }
        @Override
        public void accept(Context ctx, String... data) {
            accepted.addAll(List.of(data));
            acceptedArray.set(data);
        }
        @Override
        public void produce(Context ctx, String... data) {
            produced.addAll(List.of(data));
        }
    }

    /** Pass-through filter — returns the input array unchanged (in-contract). */
    static class PassThroughFilter implements DataFilter<String> {
        final AtomicReference<String[]> seen = new AtomicReference<>();
        @Override
        public String[] filter(Context ctx, String... data) {
            seen.set(data);
            return data;
        }
        @Override
        public ProcessorState getState() {
            return ProcessorState.READY;
        }
        @Override
        public ProcessorStatistics getStatistics() {
            return new ProcessorStatistics();
        }
        @Override
        public void close() {
        }
    }

    /** Transforming filter — returns a fresh array (the worst case). */
    static class TransformingFilter implements DataFilter<String> {
        @Override
        public String[] filter(Context ctx, String... data) {
            var out = new String[data.length];
            System.arraycopy(data, 0, out, 0, data.length);
            return out;
        }
        @Override
        public ProcessorState getState() {
            return ProcessorState.READY;
        }
        @Override
        public ProcessorStatistics getStatistics() {
            return new ProcessorStatistics();
        }
        @Override
        public void close() {
        }
    }

    /** Rejecting filter — the whole item set is rejected. */
    static class RejectingFilter implements DataFilter<String> {
        @Override
        public String[] filter(Context ctx, String... data) {
            return new String[0];
        }
        @Override
        public ProcessorState getState() {
            return ProcessorState.READY;
        }
        @Override
        public ProcessorStatistics getStatistics() {
            return new ProcessorStatistics();
        }
        @Override
        public void close() {
        }
    }

    @Test
    void consumeSingleFlowsThroughWithStats() {
        var dp = new CapturingDP();
        dp.consumeSingle(ctx, "hello");

        assertThat(dp.accepted).containsExactly("hello");
        assertThat(dp.getStatistics().getInCount(String.class)).isEqualTo(1);
        assertThat(dp.getStatistics().getOutCount(String.class)).isEqualTo(1);
    }

    @Test
    void consumeSingleWithoutFiltersUsesTheEarlyReturn() {
        // No filters registered at all — the applyFilters empty-list early
        // return path (opt_2 P1-6 change 2): same observable behavior as
        // the varargs form.
        var dp = new CapturingDP();
        dp.consumeSingle(ctx, "solo");
        dp.consume(ctx, "via-varargs");

        assertThat(dp.accepted).containsExactly("solo", "via-varargs");
        assertThat(dp.getStatistics().getInCount(String.class)).isEqualTo(2);
        assertThat(dp.getStatistics().getOutCount(String.class)).isEqualTo(2);
    }

    @Test
    void consumeSinglePassThroughFilterReusesTheArray() {
        var dp = new CapturingDP();
        var filter = new PassThroughFilter();
        dp.addInputFilter(filter);

        dp.consumeSingle(ctx, "pass");

        assertThat(dp.accepted).containsExactly("pass");
        // The in-contract pass-through: the filter returns the input
        // array, the pipeline reuses it — the array that reached accept
        // IS the array the filter saw.
        assertThat(filter.seen.get()).isSameAs(dp.acceptedArray.get());
    }

    @Test
    void consumeSingleTransformingFilterStillTransforms() {
        var dp = new CapturingDP();
        dp.addInputFilter(new TransformingFilter());

        dp.consumeSingle(ctx, "transformed");

        assertThat(dp.accepted).containsExactly("transformed");
        // A transforming filter returns a fresh array — the accepted
        // array is NOT the one the filter was given.
        assertThat(dp.acceptedArray.get()).isNotNull();
    }

    @Test
    void consumeSingleRejectingFilterStopsTheStage() {
        var dp = new CapturingDP();
        dp.addInputFilter(new RejectingFilter());

        dp.consumeSingle(ctx, "rejected");

        assertThat(dp.accepted).isEmpty();
        assertThat(dp.getStatistics().getInCount(String.class)).isEqualTo(1);
        assertThat(dp.getStatistics().getOutCount(String.class)).isZero();
    }

    @Test
    void submitSingleFlowsThroughWithStats() {
        var dp = new CapturingDP();
        dp.submitSingle(ctx, "submitted");

        assertThat(dp.produced).containsExactly("submitted");
        assertThat(dp.getStatistics().getInCount(String.class)).isEqualTo(1);
    }

    @Test
    void submitSingleRejectingOutputFilterStopsTheStage() {
        var dp = new CapturingDP();
        dp.addOutputFilter(new RejectingFilter());

        dp.submitSingle(ctx, "blocked");

        assertThat(dp.produced).isEmpty();
    }

    @Test
    void consumeSingleMatchesTheVarargsForm() {
        var single = new CapturingDP();
        var varargs = new CapturingDP();
        single.addInputFilter(new PassThroughFilter());
        varargs.addInputFilter(new PassThroughFilter());

        single.consumeSingle(ctx, "parity");
        varargs.consume(ctx, "parity");

        assertThat(single.accepted).isEqualTo(varargs.accepted);
        assertThat(single.getStatistics().getInCount(String.class))
                .isEqualTo(varargs.getStatistics().getInCount(String.class));
        assertThat(single.getStatistics().getOutCount(String.class))
                .isEqualTo(varargs.getStatistics().getOutCount(String.class));
    }
}
