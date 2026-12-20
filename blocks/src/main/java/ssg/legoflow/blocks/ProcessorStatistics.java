package ssg.legoflow.blocks;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

public class ProcessorStatistics {

    private final ConcurrentHashMap<String, AtomicLong> inCounts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicLong> outCounts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicLong> inAmounts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicLong> outAmounts = new ConcurrentHashMap<>();

    /**
     * opt_2 P1-7 fast path: the per-direction counter pair for the one type
     * resolved at first use (the type set is closed per processor — an
     * {@code AbstractDataProcessor} records exactly one type per direction).
     * The pair holds the VERY SAME {@code AtomicLong} instances the
     * {@link ConcurrentHashMap} maps hold for that type, so the fast path and
     * the full path write into the same counters — when a second type
     * appears and the holder is invalidated, no merge is needed: every count
     * recorded so far is already in the counters the full path reads.
     */
    private static final class FastPair {
        final Class<?> type;
        final AtomicLong count;
        final AtomicLong amount;

        FastPair(Class<?> type, AtomicLong count, AtomicLong amount) {
            this.type = type;
            this.count = count;
            this.amount = amount;
        }
    }

    private volatile FastPair inFast;
    private volatile FastPair outFast;
    /** Latches (direction-specific, cleared only by {@link #reset()}). */
    private volatile boolean inMultiType;
    private volatile boolean outMultiType;
    /**
     * opt_2 P1-7: benchmarking contexts can switch the hot-path records off;
     * the production entry points ({@link #recordIn}/{@link #recordOut})
     * honor it, the full-path records ({@link #recordInFull}/
     * {@link #recordOutFull}) do not (they are the fallback and the
     * legacy-shape measurement entry). Default: on.
     */
    private volatile boolean statisticsEnabled = true;

    public void setStatisticsEnabled(boolean enabled) {
        statisticsEnabled = enabled;
    }

    public boolean isStatisticsEnabled() {
        return statisticsEnabled;
    }

    public void recordIn(Class<?> type, long count, long amount) {
        if (!statisticsEnabled) {
            return;
        }
        var fast = inFast;
        if (!inMultiType && fast != null && fast.type == type) {
            fast.count.addAndGet(count);
            fast.amount.addAndGet(amount);
            return;
        }
        recordInFull(type, count, amount);
    }

    public void recordOut(Class<?> type, long count, long amount) {
        if (!statisticsEnabled) {
            return;
        }
        var fast = outFast;
        if (!outMultiType && fast != null && fast.type == type) {
            fast.count.addAndGet(count);
            fast.amount.addAndGet(amount);
            return;
        }
        recordOutFull(type, count, amount);
    }

    /**
     * The full {@link ConcurrentHashMap}-backed record (the pre-opt_2
     * P1-7 shape): one path for every type, the fallback for multi-type
     * processors, and the legacy-shape measurement entry. Does not check
     * {@link #isStatisticsEnabled()} (see the field javadoc).
     */
    public void recordInFull(Class<?> type, long count, long amount) {
        var key = type.getName();
        var counter = inCounts.computeIfAbsent(key, _ -> new AtomicLong());
        var amountCounter = inAmounts.computeIfAbsent(key, _ -> new AtomicLong());
        counter.addAndGet(count);
        amountCounter.addAndGet(amount);
        if (!inMultiType) {
            claimInFast(type, counter, amountCounter);
        }
    }

    /** The full record for the output direction (see {@link #recordInFull}). */
    public void recordOutFull(Class<?> type, long count, long amount) {
        var key = type.getName();
        var counter = outCounts.computeIfAbsent(key, _ -> new AtomicLong());
        var amountCounter = outAmounts.computeIfAbsent(key, _ -> new AtomicLong());
        counter.addAndGet(count);
        amountCounter.addAndGet(amount);
        if (!outMultiType) {
            claimOutFast(type, counter, amountCounter);
        }
    }

    private void claimInFast(Class<?> type, AtomicLong count, AtomicLong amount) {
        var current = inFast;
        if (current == null) {
            var candidate = new FastPair(type, count, amount);
            if (inFast == null) {
                inFast = candidate;
            } else if (inFast.type != type) {
                // a different type claimed the holder concurrently — multi-type
                inMultiType = true;
                inFast = null;
            }
        } else if (current.type != type) {
            // a second type appeared — permanent fallback for this direction
            inMultiType = true;
            inFast = null;
        }
    }

    private void claimOutFast(Class<?> type, AtomicLong count, AtomicLong amount) {
        var current = outFast;
        if (current == null) {
            var candidate = new FastPair(type, count, amount);
            if (outFast == null) {
                outFast = candidate;
            } else if (outFast.type != type) {
                outMultiType = true;
                outFast = null;
            }
        } else if (current.type != type) {
            outMultiType = true;
            outFast = null;
        }
    }

    public long getInCount(Class<?> type) {
        var counter = inCounts.get(type.getName());
        return counter != null ? counter.get() : 0;
    }

    public long getOutCount(Class<?> type) {
        var counter = outCounts.get(type.getName());
        return counter != null ? counter.get() : 0;
    }

    public long getInAmount(Class<?> type) {
        var counter = inAmounts.get(type.getName());
        return counter != null ? counter.get() : 0;
    }

    public long getOutAmount(Class<?> type) {
        var counter = outAmounts.get(type.getName());
        return counter != null ? counter.get() : 0;
    }

    public record Snapshot(Map<String, Long> inCounts, Map<String, Long> outCounts,
                           Map<String, Long> inAmounts, Map<String, Long> outAmounts) {}

    public Snapshot snapshot() {
        return new Snapshot(
                snapshotMap(inCounts),
                snapshotMap(outCounts),
                snapshotMap(inAmounts),
                snapshotMap(outAmounts)
        );
    }

    public void reset() {
        inCounts.clear();
        outCounts.clear();
        inAmounts.clear();
        outAmounts.clear();
        // invalidate the resolved fast pairs — the next record re-resolves
        inFast = null;
        outFast = null;
        inMultiType = false;
        outMultiType = false;
    }

    private static Map<String, Long> snapshotMap(ConcurrentHashMap<String, AtomicLong> source) {
        var result = new java.util.HashMap<String, Long>(source.size());
        source.forEach((k, v) -> result.put(k, v.get()));
        return Map.copyOf(result);
    }
}
