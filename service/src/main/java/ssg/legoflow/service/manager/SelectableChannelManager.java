package ssg.legoflow.service.manager;

import ssg.legoflow.service.Service;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.ServiceContext;
import ssg.legoflow.service.channel.ChannelPipeline;
import ssg.legoflow.service.channel.DataChannel;
import ssg.legoflow.service.channel.ServerDataChannel;
import ssg.legoflow.service.channel.TcpDataChannel;
import ssg.legoflow.service.channel.UdpDataChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.nio.ByteBuffer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.ClosedSelectorException;
import java.nio.channels.CancelledKeyException;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
/**
 * Single-selector channel manager. The selector thread drives connects,
 * accepts, reads and writes for every registered channel; protocol work is
 * dispatched off the loop on the connection/processing pools.
 *
 * <h2>Select poll modes (P0-2)</h2>
 * <ul>
 *   <li><b>No-timeout (default):</b> the loop parks in unbounded
 *   {@code select()}. Every cross-thread state change that the loop must
 *   observe calls {@code selector.wakeup()} explicitly (registration sites,
 *   {@link #updateChannelOps}, the transport's OP_WRITE edge-wake), and a
 *   backstop scheduler wakes the loop once per second so a LOST wakeup
 *   costs at most one tick and the loop always re-checks
 *   {@code running} for teardown. Measured: an unbounded-parked selector
 *   wakes on a {@code wakeup()} in ~µs, while a stranded interest-set or
 *   registration change under the bounded poll cost the FULL poll window
 *   (the dns service-branch p99 sat in the ~60 ms regime — opt_2 WIP B-2).
 *   JDK 25 rationale (opt_2 WIP O2-6): on kqueue a virtual thread in
 *   unbounded {@code select()} parks via the JDK poller and is woken by any
 *   kqueue event, but cross-thread {@code register()}/{@code interestOps()}
 *   queue their change and are installed only at the next select entry —
 *   with no event or explicit wakeup they stay dormant.</li>
 *   <li><b>Bounded (legacy, {@code selectTimeoutMs > 0}):</b>
 *   {@code select(timeoutMs)}; the timeout itself is the liveness backstop.
 *   Documented ladder: {@link #LATENCY_SENSITIVE_SELECT_TIMEOUT_MS} for
 *   latency-sensitive groups, {@value #DEFAULT_SELECT_TIMEOUT_MS} ms
 *   otherwise.</li>
 * </ul>
 */
public class SelectableChannelManager extends AbstractServicesManager {

    private static final Logger LOG = LoggerFactory.getLogger(SelectableChannelManager.class);
    private static final int DEFAULT_BUFFER_SIZE = 8192;
    /** Default bounded select timeout (the legacy ladder's general rung). */
    public static final long DEFAULT_SELECT_TIMEOUT_MS = 100;
    /** Bounded-select ladder rung for latency-sensitive groups
     *  (dns, one-shot connect-then-exchange protocols). */
    public static final long LATENCY_SENSITIVE_SELECT_TIMEOUT_MS = 10;
    /** {@code selectTimeoutMs == 0} selects the no-timeout mode
     *  (unbounded select + the 1 s backstop wakeup scheduler). */
    public static final long NO_TIMEOUT_SELECT = 0;
    /** Backstop tick of the no-timeout mode: bounds a lost wakeup at one
     *  tick and lets the loop observe {@code running} for teardown.
     *  Per-tick cost is one µs-scale idle wake (wakeup → select return →
     *  re-park), so 1 s keeps stop() well inside its join deadline. */
    static final long SCHEDULER_WAKEUP_INTERVAL_MS = 1000;

    private final Selector selector;
    private final ExecutorService connectionPool;
    private final ExecutorService processingPool;
    private final int bufferSize;
    private final long selectTimeoutMs;
    private final boolean noTimeoutSelect;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Map<String, DataChannel> channelsByService = new ConcurrentHashMap<>();
    private final Map<String, ChannelPipeline> pipelinesByService = new ConcurrentHashMap<>();
    private final Map<String, ServerDataChannel> serverChannelsByService = new ConcurrentHashMap<>();
    /**
     * Per-transfer (auxiliary) channels — dual-channel protocols (e.g. FTP's
     * control + per-transfer data connection, enforce_dpdf Phase 4) own
     * short-lived extra channels that share the owner service's pipeline
     * without occupying its 1:1 primary slots.
     */
    private final Set<DataChannel> auxiliaryChannels = ConcurrentHashMap.newKeySet();
    private final Set<ServerDataChannel> auxiliaryServerChannels = ConcurrentHashMap.newKeySet();
    private volatile Thread selectorThread;
    private volatile Thread schedulerThread;

    /**
     * Default constructor — the no-timeout select mode (P0-2): unbounded
     * {@code select()} with the 1 s backstop scheduler, the documented
     * default for data selection.
     */
    public SelectableChannelManager(ServiceContext context) {
        this(context, DEFAULT_BUFFER_SIZE, NO_TIMEOUT_SELECT);
    }

    /**
     * @param selectTimeoutMs the bounded select timeout in ms;
     *        {@link #NO_TIMEOUT_SELECT} (0) selects the no-timeout mode,
     *        a positive value the legacy bounded poll (ladder:
     *        {@link #LATENCY_SENSITIVE_SELECT_TIMEOUT_MS} /
     *        {@link #DEFAULT_SELECT_TIMEOUT_MS}), negative is rejected
     */
    public SelectableChannelManager(ServiceContext context, int bufferSize, long selectTimeoutMs) {
        if (selectTimeoutMs < 0) {
            throw new IllegalArgumentException(
                    "selectTimeoutMs must be 0 (no-timeout mode) or a positive timeout: " + selectTimeoutMs);
        }
        super(context);
        this.bufferSize = bufferSize;
        this.selectTimeoutMs = selectTimeoutMs;
        this.noTimeoutSelect = selectTimeoutMs == NO_TIMEOUT_SELECT;
        try {
            this.selector = Selector.open();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to open selector", e);
        }
        this.connectionPool = Executors.newVirtualThreadPerTaskExecutor();
        this.processingPool = Executors.newVirtualThreadPerTaskExecutor();
    }

    public void registerChannel(Service<?, ?> service, DataChannel channel) {
        registerChannel(service, channel, null);
    }

    public void registerChannel(Service<?, ?> service, DataChannel channel, ChannelHandler handler) {
        var name = service.getDescriptor().name();
        // Fail fast on a concurrent same-name primary registration. The
        // primary maps are 1:1 by design (multi-channel services use
        // registerAuxiliaryChannel); if a second service instance still
        // holds the name, `pipelinesByService.computeIfAbsent` below would
        // return the FIRST service's pipeline and append this one's handler
        // to it — every event of the new channel then fires at BOTH
        // handlers, and the first handler consumes the shared read buffer
        // into the WRONG service's transport ring (kafka interop txn hang:
        // the verification consumer's responses were delivered to the still
        // open producer's ring and the consumer parked in waitForData
        // forever while the selector loop stayed alive — WIP.md Phase 8).
        // putIfAbsent (not put): on collision the ORIGINAL holder's entry
        // stays in the map — a failed registration must not replace the
        // live holder's channel with a half-registered one (selector
        // dispatch itself is unaffected — it rides the key attachment —
        // but map lookups: getChannel/updateChannelOps/getChannelPipeline
        // would point at the dead registration).
        var existing = channelsByService.putIfAbsent(name, channel);
        if (existing != null) {
            throw new IllegalStateException("Service name '" + name + "' already has a registered "
                    + "primary channel — a different service instance (or a stale registration) "
                    + "uses the same descriptor name. Same-named concurrent services cross-wire "
                    + "their event pipelines; use a unique name per service instance.");
        }
        var pipeline = pipelinesByService.computeIfAbsent(name, _ -> new ChannelPipeline());
        if (handler != null) {
            pipeline.addLast(handler);
        }
        // Register with the selector — persistent registration for backpressure
        try {
            var reg = new ChannelRegistration(channel, pipeline, bufferSize);
            if (channel instanceof TcpDataChannel tcp) {
                var socketChannel = tcp.getSocketChannel();
                var key = socketChannel.register(selector, SelectionKey.OP_CONNECT, reg);
                tcp.setSelectionKey(key);
                LOG.debug("Registered TCP channel for service: {} with OP_CONNECT", name);
            } else if (channel instanceof UdpDataChannel udp) {
                var key = udp.getDatagramChannel().register(selector, SelectionKey.OP_READ, reg);
                udp.setSelectionKey(key);
            }
            // JDK 25: a cross-thread registration queues its interest change,
            // installed only at the next select entry — in no-timeout mode
            // this wakeup is what delivers the new channel's first event
            // (opt_2 WIP O2-6); in bounded mode it only shortens the poll.
            selector.wakeup();
        } catch (IOException e) {
            channelsByService.remove(name);
            pipelinesByService.remove(name);
            throw new UncheckedIOException("Failed to register channel for service: " + name, e);
        }
        LOG.debug("Registered channel for service: {} with handler={}", name, handler != null);
    }

    /**
     * Update interest ops for an already-registered channel (e.g., after TCP connect,
     * switch from OP_CONNECT to OP_READ | OP_WRITE).
     */
    public void updateChannelOps(Service<?, ?> service, int ops) {
        var name = service.getDescriptor().name();
        var channel = channelsByService.get(name);
        if (channel instanceof TcpDataChannel tcp) {
            var key = tcp.getSelectionKey();
            if (key != null) {
                key.interestOps(ops);
                selector.wakeup(); // Force selector to see the new interest set
                LOG.debug("Updated interest ops for service: {} to {} and woke up selector", name, ops);
            }
        }
    }

    public void registerServerChannel(Service<?, ?> service, ServerDataChannel channel) {
        var name = service.getDescriptor().name();
        serverChannelsByService.put(name, channel);
        var pipeline = pipelinesByService.computeIfAbsent(name, _ -> new ChannelPipeline());

        // Register with the selector for OP_ACCEPT
        try {
            channel.registerWith(selector);
            var key = channel.getSelectionKey();
            if (key != null) {
                key.attach(new ServerChannelRegistration(channel, pipeline));
            }
            channel.setSelectionKey(key);
            selector.wakeup(); // O2-6 — deliver the listener's first accept
            LOG.debug("Registered server channel for service: {} with OP_ACCEPT", name);
        } catch (IOException e) {
            serverChannelsByService.remove(name);
            pipelinesByService.remove(name);
            throw new UncheckedIOException("Failed to register server channel for service: " + name, e);
        }
    }

    public void unregisterServerChannel(Service<?, ?> service) {
        var name = service.getDescriptor().name();
        var channel = serverChannelsByService.remove(name);
        pipelinesByService.remove(name);
        if (channel != null) {
            try {
                var key = channel.getSelectionKey();
                if (key != null) key.cancel();
                if (channel.isOpen()) channel.close();
            } catch (IOException e) {
                LOG.warn("Error closing server channel for service: {}", name, e);
            }
        }
        LOG.debug("Unregistered server channel for service: {}", name);
    }

    public void unregisterChannel(Service<?, ?> service) {
        var name = service.getDescriptor().name();
        var channel = channelsByService.remove(name);
        pipelinesByService.remove(name);
        if (channel != null) {
            try {
                // Deregister from selector first
                if (channel instanceof TcpDataChannel tcp) {
                    var key = tcp.getSelectionKey();
                    if (key != null) key.cancel();
                } else if (channel instanceof UdpDataChannel udp) {
                    var key = udp.getSelectionKey();
                    if (key != null) key.cancel();
                }
                if (channel.isOpen()) channel.close();
            } catch (IOException e) {
                LOG.warn("Error closing channel for service: {}", name, e);
            }
        }
        LOG.debug("Unregistered channel for service: {}", name);
    }

    /**
     * Registers a per-transfer (auxiliary) channel owned by a service
     * (enforce_dpdf Phase 4 — dual-channel protocols such as FTP open a
     * second channel per data transfer in addition to the control channel).
     *
     * <p>Auxiliary channels share the owner service's pipeline — handlers
     * route by channel identity (the per-client map pattern) — but do NOT
     * occupy the owner's primary slot: the 1:1 primary channel maps are
     * left untouched, so one service can own one control channel plus any
     * number of short-lived data channels. Teardown order: unregister the
     * auxiliaries before the owner's primary channel/server channel
     * (the primary unregister removes the shared pipeline map entry).
     *
     * <p>Connectable channels register with {@code OP_CONNECT} and follow
     * the primary lifecycle (finishConnect → READ|WRITE → fireConnect);
     * datagram channels register with {@code OP_READ}.
     *
     * @param owner    the owning service (its pipeline receives the events)
     * @param channel  the channel to register
     * @param handler  additional handler to append (may be null)
     */
    public void registerAuxiliaryChannel(Service<?, ?> owner, DataChannel channel, ChannelHandler handler) {
        var name = owner.getDescriptor().name();
        var pipeline = pipelinesByService.computeIfAbsent(name, _ -> new ChannelPipeline());
        if (handler != null) {
            pipeline.addLast(handler);
        }
        try {
            var reg = new ChannelRegistration(channel, pipeline, bufferSize);
            if (channel instanceof TcpDataChannel tcp) {
                var key = tcp.getSocketChannel().register(selector, SelectionKey.OP_CONNECT, reg);
                tcp.setSelectionKey(key);
            } else if (channel instanceof UdpDataChannel udp) {
                var key = udp.getDatagramChannel().register(selector, SelectionKey.OP_READ, reg);
                udp.setSelectionKey(key);
            } else {
                throw new IllegalArgumentException(
                        "Unsupported auxiliary channel type: " + channel.getClass().getName());
            }
            auxiliaryChannels.add(channel);
            selector.wakeup(); // O2-6 — deliver the data channel's first event
        } catch (IOException e) {
            try { channel.close(); } catch (IOException ignored) {}
            throw new UncheckedIOException("Failed to register auxiliary channel for service: " + name, e);
        }
    }

    /**
     * Unregisters a previously registered auxiliary channel: cancels its
     * selection key and closes it.
     *
     * @param owner   the owning service
     * @param channel the channel to unregister
     */
    public void unregisterAuxiliaryChannel(Service<?, ?> owner, DataChannel channel) {
        auxiliaryChannels.remove(channel);
        try {
            if (channel instanceof TcpDataChannel tcp) {
                var key = tcp.getSelectionKey();
                if (key != null) key.cancel();
            } else if (channel instanceof UdpDataChannel udp) {
                var key = udp.getSelectionKey();
                if (key != null) key.cancel();
            }
            if (channel.isOpen()) channel.close();
        } catch (IOException e) {
            LOG.warn("Error closing auxiliary channel for service: {}", owner.getDescriptor().name(), e);
        }
    }

    /**
     * Registers a per-transfer auxiliary <b>server</b> channel (listener)
     * owned by a service — e.g. FTP's passive data port, one per
     * transfer. Accepted clients follow the primary accept path: each is
     * registered with {@code OP_READ} and fired on the owner's pipeline.
     *
     * @param owner   the owning service
     * @param channel the bound server channel
     */
    public void registerAuxiliaryServerChannel(Service<?, ?> owner, ServerDataChannel channel) {
        var name = owner.getDescriptor().name();
        var pipeline = pipelinesByService.computeIfAbsent(name, _ -> new ChannelPipeline());
        try {
            channel.registerWith(selector);
            var key = channel.getSelectionKey();
            if (key != null) {
                key.attach(new ServerChannelRegistration(channel, pipeline));
            }
            channel.setSelectionKey(key);
            auxiliaryServerChannels.add(channel);
            selector.wakeup(); // O2-6 — deliver the listener's first accept
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to register auxiliary server channel for service: " + name, e);
        }
    }

    /**
     * Unregisters a previously registered auxiliary server channel:
     * cancels its selection key and closes it.
     *
     * @param owner   the owning service
     * @param channel the server channel to unregister
     */
    public void unregisterAuxiliaryServerChannel(Service<?, ?> owner, ServerDataChannel channel) {
        auxiliaryServerChannels.remove(channel);
        try {
            var key = channel.getSelectionKey();
            if (key != null) key.cancel();
            if (channel.isOpen()) channel.close();
        } catch (IOException e) {
            LOG.warn("Error closing auxiliary server channel for service: {}", owner.getDescriptor().name(), e);
        }
    }

    public ChannelPipeline getChannelPipeline(Service<?, ?> service) {
        return pipelinesByService.get(service.getDescriptor().name());
    }

    public DataChannel getChannel(Service<?, ?> service) {
        return channelsByService.get(service.getDescriptor().name());
    }

    public ServerDataChannel getServerChannel(Service<?, ?> service) {
        return serverChannelsByService.get(service.getDescriptor().name());
    }

    public void startEventLoop() {
        if (running.compareAndSet(false, true)) {
            // An uncaught Throwable in the loop vthread kills ONLY the
            // vthread (JDK 25) — without this handler the death is silent
            // and every channel of the manager goes inert (D-47 class).
            Thread.UncaughtExceptionHandler deathHandler = (Thread t, Throwable e) ->
                    LOG.error("Selector {} vthread died with uncaught {}", t.getName(), e);
            if (noTimeoutSelect) {
                // No-timeout mode backstop (P0-2 / O2-6): the loop parks in
                // an unbounded select(); the normal wakeup paths are
                // explicit at every registration site, and this scheduler
                // bounds any LOST wakeup at one tick and keeps the loop
                // re-checking `running` even if stop()'s wakeup is missed.
                schedulerThread = Thread.ofVirtual()
                        .name("selector-scheduler")
                        .uncaughtExceptionHandler(deathHandler)
                        .start(this::schedulerLoop);
            }
            selectorThread = Thread.ofVirtual()
                    .name("selector-loop")
                    .uncaughtExceptionHandler(deathHandler)
                    .start(this::eventLoop);
            LOG.info("Selector event loop started");
        }
    }

    /** Backstop tick of the no-timeout mode: wake the selector once per
     *  {@link #SCHEDULER_WAKEUP_INTERVAL_MS} while the loop runs. */
    private void schedulerLoop() {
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

    public void stopEventLoop() {
        // Idempotent: close() calls this and a caller often calls it too —
        // the double join + double "stopped" log muddied the mid-suite death
        // diagnosis (the kafka interop txn hang).
        if (!running.compareAndSet(true, false)) {
            return;
        }
        var scheduler = schedulerThread;
        if (scheduler != null) {
            scheduler.interrupt(); // wake it from the sleep so it exits at once
        }
        selector.wakeup();
        var t = selectorThread;
        if (t != null) {
            try {
                t.join(5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (scheduler != null) {
            try {
                scheduler.join(5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        schedulerThread = null;
        selectorThread = null;
        LOG.info("Selector event loop stopped");
    }

    public boolean isEventLoopRunning() {
        return running.get();
    }

    private void eventLoop() {
        try {
        while (running.get()) {
            try {
                // No-timeout mode parks until an event (or the backstop
                // scheduler / stop() wakes it); bounded mode keeps the
                // legacy poll window (P0-2, O2-6).
                int selected = noTimeoutSelect
                        ? selector.select()
                        : selector.select(selectTimeoutMs);
                if (selected == 0) continue;

                var selectedKeys = selector.selectedKeys();
                var iterator = selectedKeys.iterator();
                while (iterator.hasNext()) {
                    var key = iterator.next();
                    iterator.remove();
                    if (!key.isValid()) continue;

                    dispatchKey(key);
                }
            } catch (ClosedSelectorException e) {
                // warn, not debug: a selector closed MID-SUITE (a stray
                // close() on a manager whose tests are still running) is
                // exactly the silent-death shape this instrumentation
                // exists to catch (kafka interop txn hang, WIP.md Phase 8).
                LOG.warn("Selector closed, exiting event loop");
                break;
            } catch (RuntimeException e) {
                // D-47: a non-IOException escaping dispatchKey (handler bug,
                // null attachment, ...) must not kill the loop — an uncaught
                // exception in the selector-loop virtual thread dies SILENTLY
                // and takes every channel of this manager with it, leaving
                // peers blocked on open sockets (CI run 132357596061: the
                // FTP E2E server died mid-transfer and the client's then
                // unbounded data read pinned the build for 40 min). Log and
                // keep serving the other channels.
                LOG.error("Error in selector event loop — continuing", e);
            } catch (IOException e) {
                if (running.get()) {
                    LOG.error("Error in selector event loop", e);
                }
            }
        }
        } catch (Throwable t) {
            // D-47 class, widened: the RuntimeException guard above covers
            // dispatchKey; an Error (OOM, StackOverflow, a JDK-25 vthread
            // platform exception) or an escaped IOException would kill the
            // vthread and take EVERY channel of this manager with it. Log
            // the exact death — the kafka interop txn hang left only
            // "the loop thread is gone" without this.
            LOG.error("Selector event loop terminated abnormally — manager is now inert", t);
        } finally {
            if (running.get()) {
                LOG.error("Selector event loop EXITED while the running flag is still set — "
                        + "the manager was closed or the loop died mid-run; all its channels are inert");
            }
        }
    }

    /**
     * Dispatches a ready {@link SelectionKey} in the selector thread.
     *
     * <h2>TCP read contract (fully synchronous, order-preserving, lossless)</h2>
     * <ol>
     *   <li>Any remainder in the persistent TCP buffer ({@code reg.tcpBuf}) — data the protocol
     *       did not consume in the previous cycle — is flushed first via {@code fireRead}.</li>
     *   <li>A new TCP read happens <b>only if</b> the previous flush was fully consumed. This is
     *       the backpressure gate: while the protocol is holding data, no new TCP data is pulled,
     *       so the socket-level backlog applies pressure to the sender.</li>
     *   <li>Unconsumed bytes after a flush remain in the buffer and are retried on the next
     *       read/write cycle. Nothing is cleared or discarded in this class — the buffer position
     *       is the consumption contract (the handler advances {@code position} as it consumes).</li>
     * </ol>
     *
     * <h2>UDP (datagram) contract</h2>
     * <p>A readable event on a {@link UdpDataChannel} is handled by
     * {@link #processUdpRead}: every datagram queued on the channel is drained
     * via {@code receiveDatagram()} — preserving the sender address — and each
     * is fired as {@code fireDatagram} on the processing pool. A stream
     * {@code read()} + {@code fireRead} would discard the sender and hand the
     * payload to {@code onRead}, whose {@code DatagramHandler} default then
     * called {@code receiveDatagram()} a second time: with two queued datagrams
     * it delivered the second and lost the first, and with one queued it lost
     * it entirely (WIP.md D-9).</p>
     *
     * <h2>Responsibility separation</h2>
     * <p>TCP lifecycle (finishConnect, reads, EOF detection, key cancellation) belongs here.
     * TCP EOF is a <b>transport error</b>: {@code fireDisconnect} is fired so the handler can
     * process whatever data the protocol has buffered, then tear down. This class never
     * interprets data contents and never blocks on protocol state.</p>
     */
    private void dispatchKey(SelectionKey key) {
        var attachment = key.attachment();
        if (attachment instanceof ServerChannelRegistration srvReg) {
            if (key.isAcceptable()) {
                // Use connectionPool for accepting connections to avoid
                // overloading the processingPool with connection setup.
                connectionPool.submit(() -> handleAccept(srvReg));
            }
            return;
        }
        if (!(attachment instanceof ChannelRegistration reg)) return;

        var channel = reg.channel;
        var pipeline = reg.pipeline;

        // Wrap all key operations in try-catch to handle race conditions where the key
        // is cancelled between selection and this code running (e.g., during teardown).
        try {
            // OP_CONNECT: TCP lifecycle — finish the connection, switch to READ|WRITE, notify pipeline.
            if (key.isConnectable()) {
                try {
                    ((TcpDataChannel) channel).getSocketChannel().finishConnect();
                    key.interestOps(SelectionKey.OP_READ | SelectionKey.OP_WRITE);
                    pipeline.fireConnect(channel);
                } catch (IOException e) {
                    LOG.error("finishConnect failed for {}", channel, e);
                    key.cancel();
                    pipeline.fireDisconnect(channel);
                }
            }

            if (key.isReadable()) {
                if (channel instanceof TcpDataChannel) {
                    var buf = reg.tcpBuf;
                    try {
                        // 1. Flush remainder from the previous cycle first (relative-position buffer).
                        //    A flag (not position) marks pending data: a handler that consumed zero
                        //    bytes leaves position at 0, indistinguishable from a fresh buffer.
                        if (reg.tcpBufHasData) {
                            pipeline.fireRead(channel, buf);
                            reg.tcpBufHasData = buf.hasRemaining(); // handler may consume 0..all bytes
                            if (reg.tcpBufHasData) {
                                return; // protocol still holding data — no new TCP read (backpressure)
                            }
                        }
                        // 2. Read new TCP data only when the previous flush was fully consumed
                        buf.clear();
                        int n = channel.read(buf);
                        if (n < 0) {
                            // TCP closed — transport error. We only reach the read with tcpBufHasData
                            // false, i.e. every byte previously read has been delivered to the pipeline.
                            // Data buffered deeper in the protocol layer is its responsibility to
                            // process after the disconnect event.
                            LOG.debug("TCP EOF on {}", channel);
                            key.cancel();
                            pipeline.fireDisconnect(channel);
                            return;
                        }
                        if (n > 0) {
                            buf.flip();
                            pipeline.fireRead(channel, buf);
                            // Any remainder stays in tcpBuf — flushed on the next cycle (backpressure).
                            reg.tcpBufHasData = buf.hasRemaining();
                        }
                    } catch (IOException e) {
                        LOG.debug("Read error on {}: {}", channel, e.getMessage());
                        key.cancel();
                        try { channel.close(); } catch (IOException ignored) {}
                        pipeline.fireDisconnect(channel);
                    }
                } else if (channel instanceof UdpDataChannel) {
                    // Datagram semantics — preserved sender address, all queued
                    // datagrams drained, each fired as fireDatagram (WIP.md D-9).
                    processUdpRead(key, channel, pipeline);
                } else {
                    // Other non-TCP channel types: stream read of one buffer per
                    // cycle, no remainder carried across cycles.
                    var buf = ByteBuffer.allocate(bufferSize);
                    try {
                        int n = channel.read(buf);
                        if (n < 0) {
                            key.cancel();
                            pipeline.fireDisconnect(channel);
                            return;
                        }
                        if (n > 0) {
                            buf.flip();
                            pipeline.fireRead(channel, buf);
                        }
                    } catch (IOException e) {
                        key.cancel();
                        try { channel.close(); } catch (IOException ignored) {}
                        pipeline.fireDisconnect(channel);
                    }
                }
            }

            // OP_WRITE: first retry flushing any TCP remainder the protocol may have consumed since
            // the last attempt (the protocol drains its ring buffer while producing writes),
            // then drain the outbound queue INLINE on the selector thread (opt_2 P0-1): the
            // drain is a non-blocking channel.write loop bounded by socket readiness — the
            // same discipline the inline fireRead above runs — so the processingPool hop
            // (measured ~6.8 µs/op task-handoff, JMH drainViaPool) is gone. Coalescing falls
            // out: a key is dispatched once per select iteration, and a drain that empties
            // the queue disarms OP_WRITE via the transport's registerOps, so a channel
            // drains at most once per cycle. Error containment matches the old pool task
            // (log + fireError, no loop kill).
            if (key.isWritable()) {
                if (channel instanceof TcpDataChannel && reg.tcpBufHasData) {
                    pipeline.fireRead(channel, reg.tcpBuf); // retry flush; no new TCP read — not readable
                    reg.tcpBufHasData = reg.tcpBuf.hasRemaining();
                }
                try {
                    pipeline.fireWrite(channel);
                } catch (Exception e) {
                    LOG.error("Error processing write on {}", channel, e);
                    pipeline.fireError(channel, e);
                }
            }
        } catch (CancelledKeyException e) {
            // Key was cancelled between selection and this code running — ignore.
            LOG.debug("CancelledKeyException during dispatch for {}", channel);
        }
    }
    /**
     * Handles a readable event on a datagram channel: drains every datagram
     * currently queued on the channel and fires each as a
     * {@code fireDatagram} event, preserving the sender address.
     *
     * <p>Runs on the processing pool — {@code onDatagram} handlers do
     * protocol work. The selector may fire a readable event per queued
     * datagram, so several drain tasks can overlap; the drain therefore runs
     * under the channel monitor, and delivery happens inline within the
     * single task that holds it. Both properties keep the per-channel
     * datagram stream exactly FIFO: an overlapping task waits for the lock,
     * then finds the queue already drained.
     *
     * <p>Subclasses may override to route the dispatch through their own
     * pool — but must keep the same lock-and-inline-delivery discipline.
     *
     * @param key      the selection key that fired (checked for validity during the drain)
     * @param channel  the datagram channel; must be a {@link UdpDataChannel}
     * @param pipeline the channel's handler pipeline
     */
    protected void processUdpRead(SelectionKey key, DataChannel channel, ChannelPipeline pipeline) {
        processingPool.submit(() -> {
            if (!(channel instanceof UdpDataChannel udp)) return;
            synchronized (channel) {
                try {
                    while (key.isValid()) {
                        var packet = udp.receiveDatagram();
                        if (packet == null) return;
                        pipeline.fireDatagram(udp, packet);
                    }
                } catch (IOException e) {
                    LOG.debug("Datagram channel error on {}: {}", channel, e.getMessage());
                    if (key.isValid()) key.cancel();
                    try { channel.close(); } catch (IOException ignored) {}
                    pipeline.fireDisconnect(channel);
                }
            }
        });
    }

    private void handleAccept(ServerChannelRegistration srvReg) {
        try {
            var clientChannel = srvReg.serverChannel().accept();
            if (clientChannel != null) {
                var pipeline = srvReg.pipeline();
                var reg = new ChannelRegistration(clientChannel, pipeline, bufferSize);
                var key = clientChannel.getSocketChannel().register(selector, SelectionKey.OP_READ, reg);
                clientChannel.setSelectionKey(key);
                selector.wakeup(); // O2-6 — the accepted client's first read
                pipeline.fireConnect(clientChannel);
                LOG.debug("Accepted client connection");
            }
        } catch (IOException e) {
            LOG.warn("Error accepting connection", e);
        }
    }

    @Override
    public void close() {
        stopEventLoop();
        for (var channel : auxiliaryChannels) {
            try {
                var key = channel.getSelectionKey();
                if (key != null) key.cancel();
                if (channel.isOpen()) channel.close();
            } catch (IOException e) {
                LOG.warn("Error closing auxiliary channel", e);
            }
        }
        auxiliaryChannels.clear();
        for (var channel : auxiliaryServerChannels) {
            try {
                var key = channel.getSelectionKey();
                if (key != null) key.cancel();
                if (channel.isOpen()) channel.close();
            } catch (IOException e) {
                LOG.warn("Error closing auxiliary server channel", e);
            }
        }
        auxiliaryServerChannels.clear();
        channelsByService.values().forEach(channel -> {
            try {
                if (channel.isOpen()) channel.close();
            } catch (IOException e) {
                LOG.warn("Error closing channel", e);
            }
        });
        channelsByService.clear();
        serverChannelsByService.values().forEach(channel -> {
            try {
                if (channel.isOpen()) channel.close();
            } catch (IOException e) {
                LOG.warn("Error closing server channel", e);
            }
        });
        serverChannelsByService.clear();
        pipelinesByService.clear();
        connectionPool.close();
        processingPool.close();
        try {
            selector.close();
        } catch (IOException e) {
            LOG.warn("Error closing selector", e);
        }
        super.close();
    }

    public Selector getSelector() {
        return selector;
    }

    /**
     * Per-channel registration state. All fields are touched only by the selector thread
     * (tcpBuf) or at registration time; no synchronization needed.
     */
    static class ChannelRegistration {
        final DataChannel channel;
        final ChannelPipeline pipeline;
        final ByteBuffer tcpBuf;   // persistent TCP read buffer — selector thread only
        boolean tcpBufHasData;     // true when tcpBuf holds unconsumed TCP data

        ChannelRegistration(DataChannel channel, ChannelPipeline pipeline, int bufferSize) {
            this.channel = channel;
            this.pipeline = pipeline;
            this.tcpBuf = ByteBuffer.allocate(bufferSize);
        }
    }
    record ServerChannelRegistration(ServerDataChannel serverChannel, ChannelPipeline pipeline) {}
}
