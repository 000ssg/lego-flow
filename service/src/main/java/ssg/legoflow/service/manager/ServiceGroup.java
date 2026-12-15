package ssg.legoflow.service.manager;

import ssg.legoflow.service.channel.ChannelPipeline;
import ssg.legoflow.service.channel.DataChannel;
import ssg.legoflow.service.channel.UdpDataChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.ClosedSelectorException;
import java.nio.channels.SelectableChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
/**
 * Multi-selector I/O event loop for managing multiple NIO selectors.
 *
 * <p>Distributes channels across multiple selectors for parallel I/O processing.
 * Selector[0] is the connector selector handling OP_ACCEPT and OP_CONNECT events,
 * while selectors[1..N] are data selectors handling OP_READ and OP_WRITE events.
 * Channels are distributed across data selectors using round-robin assignment.
 *
 * <p>Each selector runs in its own virtual thread. Key dispatch creates new
 * {@link ProcessingThread} instances on a virtual-thread-per-task executor.
 *
 * <h2>Select poll modes (P0-2)</h2>
 * <p>The <b>data selectors</b> default to the no-timeout mode: each parks in
 * unbounded {@code select()} and is woken by events, the explicit
 * {@code wakeup()} calls at the registration sites, and a 1 s backstop
 * scheduler (a lost wakeup costs at most one tick; the loop always
 * re-checks {@code running} for teardown). The <b>connector selector</b>
 * keeps the bounded 100 ms poll — the connector path is low-rate
 * (accepts/connects) and a bounded window is its liveness backstop.
 * <pre>{@code
 * try (var group = ServiceGroup.builder("my-group")
 *         .dataSelectorCount(2)
 *         .bufferSize(8192)                     // no-timeout data selectors
 *         .build()) {
 *     group.start();
 *     // register channels, process I/O...
 *     group.stop();
 * }
 * }</pre>
 * <p>Legacy bounded form (all selectors poll with the same window):
 * {@code .selectTimeoutMs(100)}; bounded data selectors only:
 * {@code .dataSelectTimeoutMs(10)} — documented ladder:
 * {@link #LATENCY_SENSITIVE_SELECT_TIMEOUT_MS} ms for latency-sensitive
 * groups, {@value #DEFAULT_SELECT_TIMEOUT_MS} ms otherwise.
 *
 * @since 0.1.0
 */
public class ServiceGroup implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(ServiceGroup.class);
    private static final int DEFAULT_DATA_SELECTOR_COUNT = 2;
    private static final int DEFAULT_BUFFER_SIZE = 8192;
    /** Default bounded select timeout (connector default, bounded ladder rung). */
    public static final long DEFAULT_SELECT_TIMEOUT_MS = 100;
    /** Bounded-select ladder rung for latency-sensitive groups
     *  (dns, one-shot connect-then-exchange protocols). */
    public static final long LATENCY_SENSITIVE_SELECT_TIMEOUT_MS = 10;
    /** {@code dataSelectTimeoutMs == 0} selects the no-timeout mode for the
     *  data selectors (unbounded select + the 1 s backstop scheduler). */
    public static final long NO_TIMEOUT_SELECT = 0;
    /** Backstop tick of the no-timeout mode: bounds a lost wakeup at one
     *  tick and lets the loop observe {@code running} for teardown. */
    static final long SCHEDULER_WAKEUP_INTERVAL_MS = 1000;

    private final String name;
    private final int dataSelectorCount;
    private final Selector connectorSelector;
    private final Selector[] dataSelectors;
    private final AtomicInteger nextSelectorIndex = new AtomicInteger(0);
    private final ServiceGroupStatistics statistics;
    private final int bufferSize;
    private final long connectorSelectTimeoutMs;
    private final long dataSelectTimeoutMs;
    private final boolean dataNoTimeout;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final List<Thread> selectorThreads = new ArrayList<>();
    private volatile Thread[] schedulerThreads;
    private final ExecutorService processingPool;
    private final CopyOnWriteArrayList<DataChannel> registeredChannels = new CopyOnWriteArrayList<>();

    private ServiceGroup(String name, int dataSelectorCount, int bufferSize,
                         long connectorSelectTimeoutMs, long dataSelectTimeoutMs) {
        this.name = Objects.requireNonNull(name, "name must not be null");
        this.dataSelectorCount = dataSelectorCount;
        this.bufferSize = bufferSize;
        this.connectorSelectTimeoutMs = connectorSelectTimeoutMs;
        this.dataSelectTimeoutMs = dataSelectTimeoutMs;
        this.dataNoTimeout = dataSelectTimeoutMs == NO_TIMEOUT_SELECT;
        this.statistics = new ServiceGroupStatistics(dataSelectorCount + 1);
        this.processingPool = Executors.newVirtualThreadPerTaskExecutor();

        try {
            this.connectorSelector = Selector.open();
            this.dataSelectors = new Selector[dataSelectorCount];
            for (int i = 0; i < dataSelectorCount; i++) {
                dataSelectors[i] = Selector.open();
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to open selectors for group: " + name, e);
        }
    }

    /**
     * Creates a new builder for a {@code ServiceGroup}.
     *
     * @param name the group name
     * @return a new builder
     * @since 0.1.0
     */
    public static Builder builder(String name) {
        return new Builder(name);
    }

    /**
     * Starts the event loop by creating virtual threads for each selector.
     *
     * <p>Creates N+1 virtual threads: one for the connector selector and one
     * for each data selector.
     *
     * @since 0.1.0
     */
    public void start() {
        if (running.compareAndSet(false, true)) {
            // Connector selector thread (index 0)
            var connThread = Thread.ofVirtual()
                    .name(name + "-connector-0")
                    .start(() -> selectorLoop(connectorSelector, 0));
            selectorThreads.add(connThread);

            // Data selector threads (index 1..N), plus the no-timeout-mode
            // backstop schedulers (one per data selector, P0-2 / O2-6)
            if (dataNoTimeout) {
                schedulerThreads = new Thread[dataSelectorCount];
            }
            for (int i = 0; i < dataSelectorCount; i++) {
                final int selectorIndex = i + 1;
                final var dataSelector = dataSelectors[i];
                if (dataNoTimeout) {
                    schedulerThreads[i] = Thread.ofVirtual()
                            .name(name + "-scheduler-" + selectorIndex)
                            .start(() -> schedulerLoop(dataSelector));
                }
                var thread = Thread.ofVirtual()
                        .name(name + "-data-" + selectorIndex)
                        .start(() -> selectorLoop(dataSelectors[selectorIndex - 1], selectorIndex));
                selectorThreads.add(thread);
            }
            LOG.info("ServiceGroup '{}' started with {} data selectors", name, dataSelectorCount);
        }
    }

    /** Backstop tick of the no-timeout mode: wake one data selector once
     *  per {@link #SCHEDULER_WAKEUP_INTERVAL_MS} while the group runs. */
    private void schedulerLoop(Selector selector) {
        while (running.get()) {
            try {
                Thread.sleep(SCHEDULER_WAKEUP_INTERVAL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            selector.wakeup();
        }
    }

    /**
     * Stops the event loop by setting the running flag to false and waking all selectors.
     *
     * @since 0.1.0
     */
    public void stop() {
        if (running.compareAndSet(true, false)) {
            var schedulers = schedulerThreads;
            if (schedulers != null) {
                for (var scheduler : schedulers) {
                    if (scheduler != null) scheduler.interrupt(); // exit the sleep at once
                }
            }
            connectorSelector.wakeup();
            for (var sel : dataSelectors) {
                sel.wakeup();
            }
            for (var thread : selectorThreads) {
                try {
                    thread.join(5000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            selectorThreads.clear();
            if (schedulers != null) {
                for (var scheduler : schedulers) {
                    if (scheduler != null) {
                        try {
                            scheduler.join(5000);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
                schedulerThreads = null;
            }
            LOG.info("ServiceGroup '{}' stopped", name);
        }
    }

    /**
     * Returns whether the event loop is running.
     *
     * @return {@code true} if the event loop is active
     * @since 0.1.0
     */
    public boolean isRunning() {
        return running.get();
    }

    /**
     * Registers a channel with the connector selector for OP_ACCEPT or OP_CONNECT.
     *
     * @param selectableChannel the NIO channel to register
     * @param ops               the interest operations (OP_ACCEPT or OP_CONNECT)
     * @param channel           the data channel
     * @param pipeline          the channel pipeline
     * @return the selection key
     * @throws IOException if registration fails
     * @since 0.1.0
     */
    public SelectionKey registerConnector(SelectableChannel selectableChannel, int ops,
                                          DataChannel channel, ChannelPipeline pipeline) throws IOException {
        var key = selectableChannel.register(connectorSelector, ops, new ChannelRegistration(channel, pipeline));
        registeredChannels.add(channel);
        connectorSelector.wakeup();
        LOG.debug("Registered connector channel on group '{}': ops={}", name, ops);
        return key;
    }

    /**
     * Registers a channel with the next data selector for OP_READ and/or OP_WRITE.
     *
     * <p>Uses round-robin distribution across data selectors.
     *
     * @param selectableChannel the NIO channel to register
     * @param ops               the interest operations (OP_READ, OP_WRITE, or both)
     * @param channel           the data channel
     * @param pipeline          the channel pipeline
     * @return the selection key
     * @throws IOException if registration fails
     * @since 0.1.0
     */
    public SelectionKey registerData(SelectableChannel selectableChannel, int ops,
                                     DataChannel channel, ChannelPipeline pipeline) throws IOException {
        int idx = nextSelectorIndex.getAndUpdate(i -> (i + 1) % dataSelectorCount);
        var selector = dataSelectors[idx];
        var key = selectableChannel.register(selector, ops, new ChannelRegistration(channel, pipeline));
        registeredChannels.add(channel);
        selector.wakeup();
        LOG.debug("Registered data channel on group '{}': selector={}, ops={}", name, idx, ops);
        return key;
    }

    /**
     * Returns the index of the data selector that will be used for the next registration.
     *
     * @return the next data selector index (0-based within data selectors)
     * @since 0.1.0
     */
    public int getNextDataSelectorIndex() {
        return nextSelectorIndex.get() % dataSelectorCount;
    }

    /**
     * Returns the connector selector (index 0).
     *
     * @return the connector selector
     * @since 0.1.0
     */
    public Selector getConnectorSelector() {
        return connectorSelector;
    }

    /**
     * Returns the data selector at the given index.
     *
     * @param index the data selector index (0-based)
     * @return the data selector
     * @throws IndexOutOfBoundsException if index is out of range
     * @since 0.1.0
     */
    public Selector getDataSelector(int index) {
        return dataSelectors[index];
    }

    /**
     * Returns the statistics tracker for this group.
     *
     * @return the statistics
     * @since 0.1.0
     */
    public ServiceGroupStatistics getStatistics() {
        return statistics;
    }

    /**
     * Returns the group name.
     *
     * @return the name
     * @since 0.1.0
     */
    public String getName() {
        return name;
    }

    /**
     * Returns the number of data selectors.
     *
     * @return the data selector count
     * @since 0.1.0
     */
    public int getDataSelectorCount() {
        return dataSelectorCount;
    }

    /**
     * Returns the buffer size used for processing.
     *
     * @return the buffer size in bytes
     * @since 0.1.0
     */
    public int getBufferSize() {
        return bufferSize;
    }

    /**
     * Returns the list of currently registered channels.
     *
     * @return an unmodifiable view of registered channels
     * @since 0.1.0
     */
    public List<DataChannel> getRegisteredChannels() {
        return List.copyOf(registeredChannels);
    }

    private void selectorLoop(Selector selector, int selectorIndex) {
        statistics.setSelectorIndex(selectorIndex);
        boolean dataNoTimeout = selectorIndex > 0 && this.dataNoTimeout;
        long timeout = selectorIndex > 0 ? dataSelectTimeoutMs : connectorSelectTimeoutMs;
        while (running.get()) {
            try {
                long cycleStart = System.nanoTime();
                // Data selectors default to the no-timeout mode (P0-2 /
                // O2-6); the connector keeps its bounded poll window.
                int selected = dataNoTimeout
                        ? selector.select()
                        : selector.select(timeout);
                if (selected == 0) continue;

                var it = selector.selectedKeys().iterator();
                while (it.hasNext()) {
                    var key = it.next();
                    it.remove();
                    if (!key.isValid()) continue;
                    dispatchKey(key, selectorIndex);
                }
                statistics.addSelectorDuration(selectorIndex, System.nanoTime() - cycleStart);
            } catch (ClosedSelectorException e) {
                LOG.debug("Selector closed in group '{}', index {}", name, selectorIndex);
                break;
            } catch (RuntimeException e) {
                // D-47 (same guard as SelectableChannelManager): a
                // non-IOException escaping dispatchKey (handler bug, null
                // attachment, ...) must not kill the loop — an uncaught
                // exception in the selector-loop virtual thread dies
                // SILENTLY and takes every channel of this selector with
                // it. Required now that the write drain runs inline on
                // the loop thread (P0-1).
                LOG.error("Error in selector loop for group '{}', index {} — continuing",
                        name, selectorIndex, e);
            } catch (IOException e) {
                if (running.get()) {
                    LOG.error("Error in selector loop for group '{}', index {}", name, selectorIndex, e);
                }
            }
        }
    }

    private void dispatchKey(SelectionKey key, int selectorIndex) {
        var attachment = key.attachment();
        if (!(attachment instanceof ChannelRegistration reg)) return;

        var channel = reg.channel();
        var pipeline = reg.pipeline();

        if (key.isReadable()) {
            long started = System.nanoTime();
            if (channel instanceof UdpDataChannel udpChannel) {
                // UDP channels need special handling: use receiveDatagram() to preserve
                // sender address, then dispatch via fireDatagram(). Using ProcessingThread
                // would call channel.read() (consuming the datagram) then DatagramHandler.onRead()
                // would call receiveDatagram() again on an already-empty channel.
                processingPool.submit(() -> {
                    try {
                        var packet = udpChannel.receiveDatagram();
                        if (packet != null) {
                            pipeline.fireDatagram(udpChannel, packet);
                        }
                    } catch (Exception e) {
                        LOG.error("Error processing UDP read in group '{}'", name, e);
                        pipeline.fireError(channel, e);
                    }
                    statistics.addKeyProcessed(ServiceGroupStatistics.READ, System.nanoTime() - started);
                });
            } else {
                var processingThread = new ProcessingThread(channel, pipeline, bufferSize);
                processingPool.submit(() -> {
                    processingThread.processReadable();
                    statistics.addKeyProcessed(ServiceGroupStatistics.READ, System.nanoTime() - started);
                });
            }
        }
        if (key.isWritable()) {
            // P0-1: drain INLINE on the selector thread (see
            // SelectableChannelManager.dispatchKey for the rationale) —
            // this path also drops the second hop that
            // ProcessingThread.processWritable() added via its own
            // PROCESSING_POOL.
            long started = System.nanoTime();
            try {
                pipeline.fireWrite(channel);
            } catch (Exception e) {
                LOG.error("Error processing write in group '{}'", name, e);
                pipeline.fireError(channel, e);
            }
            statistics.addKeyProcessed(ServiceGroupStatistics.WRITE, System.nanoTime() - started);
        }
        if (key.isAcceptable()) {
            long started = System.nanoTime();
            processingPool.submit(() -> {
                // Accept handled by connector
                statistics.addKeyProcessed(ServiceGroupStatistics.ACCEPT, System.nanoTime() - started);
            });
        }
        if (key.isConnectable()) {
            long started = System.nanoTime();
            var processingThread = new ProcessingThread(channel, pipeline, bufferSize);
            processingPool.submit(() -> {
                processingThread.processConnectable();
                statistics.addKeyProcessed(ServiceGroupStatistics.CONNECT, System.nanoTime() - started);
            });
        }
    }

    /**
     * Closes this service group, stopping the event loop and releasing all resources.
     *
     * @since 0.1.0
     */
    @Override
    public void close() {
        stop();
        registeredChannels.forEach(ch -> {
            try {
                if (ch.isOpen()) ch.close();
            } catch (IOException e) {
                LOG.warn("Error closing channel in group '{}'", name, e);
            }
        });
        registeredChannels.clear();
        processingPool.close();
        try {
            connectorSelector.close();
        } catch (IOException e) {
            LOG.warn("Error closing connector selector in group '{}'", name, e);
        }
        for (var sel : dataSelectors) {
            try {
                sel.close();
            } catch (IOException e) {
                LOG.warn("Error closing data selector in group '{}'", name, e);
            }
        }
    }

    /**
     * Channel registration record associating a {@link DataChannel} with its {@link ChannelPipeline}.
     *
     * @param channel  the data channel
     * @param pipeline the channel pipeline
     * @since 0.1.0
     */
    public record ChannelRegistration(DataChannel channel, ChannelPipeline pipeline) {}

    /**
     * Builder for {@link ServiceGroup}.
     *
     * @since 0.1.0
     */
    public static class Builder {

        private final String name;
        private int dataSelectorCount = DEFAULT_DATA_SELECTOR_COUNT;
        private int bufferSize = DEFAULT_BUFFER_SIZE;
        private long connectorSelectTimeoutMs = DEFAULT_SELECT_TIMEOUT_MS;
        /** Data selectors default to the no-timeout mode (P0-2). */
        private long dataSelectTimeoutMs = NO_TIMEOUT_SELECT;

        private Builder(String name) {
            this.name = name;
        }

        /**
         * Sets the number of data selectors.
         *
         * @param count the number of data selectors (must be positive)
         * @return this builder
         * @since 0.1.0
         */
        public Builder dataSelectorCount(int count) {
            if (count <= 0) throw new IllegalArgumentException("dataSelectorCount must be positive: " + count);
            this.dataSelectorCount = count;
            return this;
        }

        /**
         * Sets the buffer size for read operations.
         *
         * @param size the buffer size in bytes (must be positive)
         * @return this builder
         * @since 0.1.0
         */
        public Builder bufferSize(int size) {
            if (size <= 0) throw new IllegalArgumentException("bufferSize must be positive: " + size);
            this.bufferSize = size;
            return this;
        }

        /**
         * Sets the select timeout in milliseconds for <b>all</b> selectors
         * (connector AND data) — the legacy bounded form. The data
         * selectors then poll with this window instead of the default
         * no-timeout mode.
         *
         * @param timeoutMs the timeout in milliseconds (must be positive)
         * @return this builder
         * @since 0.1.0
         */
        public Builder selectTimeoutMs(long timeoutMs) {
            if (timeoutMs <= 0) throw new IllegalArgumentException("selectTimeoutMs must be positive: " + timeoutMs);
            this.connectorSelectTimeoutMs = timeoutMs;
            this.dataSelectTimeoutMs = timeoutMs;
            return this;
        }

        /**
         * Sets the select timeout for the <b>data selectors only</b> (the
         * connector keeps its bounded default). {@link #NO_TIMEOUT_SELECT}
         * (0) selects the no-timeout mode — unbounded select with the 1 s
         * backstop scheduler — the documented default for data selection.
         * Bounded ladder: {@link #LATENCY_SENSITIVE_SELECT_TIMEOUT_MS} ms
         * for latency-sensitive groups, {@link #DEFAULT_SELECT_TIMEOUT_MS}
         * ms otherwise.
         *
         * @param timeoutMs the timeout in milliseconds; 0 = no-timeout mode
         * @return this builder
         * @since 0.3.0
         */
        public Builder dataSelectTimeoutMs(long timeoutMs) {
            if (timeoutMs < 0) {
                throw new IllegalArgumentException(
                        "dataSelectTimeoutMs must be 0 (no-timeout mode) or a positive timeout: " + timeoutMs);
            }
            this.dataSelectTimeoutMs = timeoutMs;
            return this;
        }

        /**
         * Builds and returns a new {@link ServiceGroup}.
         *
         * @return the new service group
         * @since 0.1.0
         */
        public ServiceGroup build() {
            return new ServiceGroup(name, dataSelectorCount, bufferSize,
                    connectorSelectTimeoutMs, dataSelectTimeoutMs);
        }
    }
}
