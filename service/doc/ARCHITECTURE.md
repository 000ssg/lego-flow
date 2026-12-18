# Service Module — Architecture

## Module Purpose

Extends the blocks module's DataProcessor/DataFilter abstractions into a service-oriented framework with lifecycle management, scoped context propagation, user/role-based access control, dual API support, NIO channel management, and virtual-thread I/O event dispatch.

## Key Abstractions

### ServiceState
Rich enum of 9 service states that maps to `ProcessorState` while providing finer-grained semantics:

| ServiceState | ProcessorState | Description |
|---|---|---|
| IDLE | IDLE | Not yet started |
| CONNECTING_TRANSPORT | CONNECTING | Transport-level handshake in progress |
| AUTHENTICATING | CONNECTING | Authentication in progress |
| READY | READY | Fully operational |
| PAUSED | PAUSED | Temporarily suspended |
| DRAINING | READY | Finishing in-flight work before disconnect |
| DISCONNECTING | READY | Shutdown initiated |
| FAILED | FAILED | Irrecoverable error |
| STOPPED | STOPPED | Terminated (no further transitions) |

Valid transitions are enforced via a static `Map<ServiceState, Set<ServiceState>>`; `canTransitionTo()` is O(1).

### Service<I,O>
Extends `DataProcessor<I,O>` with:
- **ServiceDescriptor** — record with name, description, priority, dependencies
- **Connection lifecycle** — connect(ctx)/disconnect(ctx)/isConnected()
- **Default async()** — returns AsyncService wrapper

### AsyncService<I,O>
Lightweight wrapper pattern:
- Delegates all operations to sync Service on virtual threads
- Uses `CompletableFuture.runAsync(sync::method, virtualThreadExecutor)`
- `sync()` method returns back-reference to original

### ServiceContext
Extends Context with:
- 4-level scope hierarchy: SiteScope → ApplicationScope → SessionScope → RequestScope
- User identity (ServiceUser) with types: ANONYMOUS, SHARED, EXACT
- Role-based permission checking via AccessControl

### DataChannel
NIO-oriented channel interface extending `AutoCloseable`:
- `read(ByteBuffer)` / `write(ByteBuffer)` — raw byte I/O
- `isOpen()` — liveness check
- `getSelectionKey()` — exposes the NIO `SelectionKey` for use with a `Selector`

### ChannelHandler
Event callback interface for I/O lifecycle events on a `DataChannel`:
- `onRead(channel, data)` — called with a read-only view of the received bytes
- `onWrite(channel)` — called when the channel is writable
- `onConnect(channel)` / `onDisconnect(channel)` — connection lifecycle
- `onError(channel, cause)` — exception from any other callback

### ChannelPipeline
Ordered chain of `ChannelHandler` instances backed by `CopyOnWriteArrayList`:
- `addFirst/addLast/remove` — dynamic handler management, safe under concurrent modification
- `fire*` methods propagate events through all handlers in insertion order; if a handler throws, propagation stops and `fireError` is called on **all** handlers (iterates from the beginning, not just the remaining ones)
- `fireRead` passes `data.asReadOnlyBuffer()` to each handler to protect the shared buffer position

## Design Patterns

### Wrapper Pattern (Async) — Deliberate Virtual Thread Strategy

Core implementation is always synchronous. Async variant delegates to sync on virtual threads. No parallel code paths — async is never a separate implementation. Applies at two levels:
- `AsyncService` wraps a single `Service`
- `AsyncServicesManager` wraps a `ServicesManager`; mirrors the same API with `CompletableFuture` returns and a `sync()` back-reference

**Why sync-primary despite async-primary NIO?** The NIO layer (`SelectableChannelManager`) is inherently event-driven and non-blocking — the selector loop dispatches I/O events to virtual thread pools, and `ConnectionThread` already returns `CompletableFuture<Void>`. However, the `DataProcessor<I,O>` API at the blocks level uses synchronous signatures (`void consume(...)`, `void produce(...)`) as a deliberate JDK 25 design choice. Virtual threads eliminate the traditional cost of blocking: a sync method running on a virtual thread is effectively async from the platform scheduler's perspective, with near-zero overhead. This gives us the simplicity of synchronous code (easier to reason about, debug, test, and stack-trace) without the throughput penalty that motivated async frameworks in pre-virtual-thread Java. Inverting the relationship (async-primary with sync wrapping via `.join()`) would require rewriting `DataProcessor` and all 42 module implementations for no measurable runtime benefit — virtual threads already bridge the impedance mismatch at the JVM level.

### Builder Pattern (ServiceBuilder)
Lambda-based service construction:
- `onConvertToOutput(BiFunction)` — I→O conversion
- `onConvertToInput(BiFunction)` — O→I conversion
- `onConnect/onDisconnect(BiConsumer<ServiceContext, Service<I,O>>)` — lifecycle hooks

### Template Method (AbstractService)
Extends AbstractDataProcessor, adds:
- `doConnect(ctx)` / `doDisconnect(ctx)` — overridable hooks
- Automatic state transitions: `IDLE → CONNECTING → READY` on connect, using `ProcessorState` values directly (`transitionTo(ProcessorState.CONNECTING)` then `transitionTo(ProcessorState.READY)`). `AbstractService` does **not** use `ServiceState`'s fine-grained values (`CONNECTING_TRANSPORT`, `AUTHENTICATING`); those are available for custom subclasses that manage their own state via `ServiceState`.

### Composition (ServiceComposer)
Composes multiple services into ordered chains with `connectAll`/`disconnectAll` respecting insertion order.

### Event Loop + Handler Chain (NIO)
`SelectableChannelManager` runs a single virtual-thread selector loop. TCP data events run INLINE on the loop thread — readable keys read into a per-channel buffer and fire `fireRead` (a remainder flag carries backpressure), writable keys fire `fireWrite` (the non-blocking drain), connectable keys finish the connection and fire `fireConnect` — because a handler's read/write work is a non-blocking drain delegate. Pooled paths: server ACCEPT hops to a dedicated virtual-thread pool (`connectionPool`) to keep connection setup off the loop, and UDP datagram drains run on the `processingPool` (handlers do protocol work per datagram). Each fired event walks the service's `ChannelPipeline` handler chain in order.

### Multi-Selector Event Loop (ServiceGroup)
`ServiceGroup` extends the single-selector design to N+1 selectors:
- **Selector[0]** (connector) — handles OP_ACCEPT and OP_CONNECT events
- **Selectors[1..N]** (data) — handle OP_READ and OP_WRITE events
- Round-robin channel assignment distributes load across data selectors
- Each selector runs in its own virtual thread
- `ServiceGroupStatistics` uses ThreadLocal<Integer> for automatic per-selector routing
- Builder pattern: `ServiceGroup.builder("name").dataSelectorCount(2).bufferSize(8192).build()`
- `ChannelRegistration` record associates a `DataChannel` with its `ChannelPipeline` as SelectionKey attachment
- `UdpDataChannel` supports deferred registration (construct without Selector, register later via `registerWith(Selector)`)

### Select Poll Modes
Both event loops support two select modes:

- **No-timeout (the data-selection default):** the loop parks in unbounded `select()`. On JDK 25 (kqueue/epoll) a virtual thread in unbounded `select()` parks via the JDK poller and is woken by any readiness event — but a cross-thread `register()` or `interestOps()` only queues its change, installed at the next select entry, so it stays dormant until an event or an explicit `wakeup()`. The loops therefore call `selector.wakeup()` at every cross-thread registration site (and `PipelineByteTransport` edge-wakes when it arms `OP_WRITE`), and a backstop scheduler virtual thread wakes the loop once per second so a LOST wakeup costs at most one tick and the loop always re-checks `running` for teardown. Per-tick cost is µs-scale (measured: `SelectWakeupBenchmark.schedulerTickCost` ≈ 2.7 µs). Measured effect: the dns service-branch A/B p99 left the ~60 ms poll-window regime (60.87 → 0.59 ms) and its throughput went 190 → 8439 queries/s (opt_2 WIP B-2, Phase 1).
- **Bounded (legacy):** `select(timeoutMs)`; the timeout itself is the liveness backstop. `SelectableChannelManager` takes it in the 3-arg constructor (`0` = no-timeout, negative rejected); `ServiceGroup`'s `selectTimeoutMs(t)` pins it for all selectors, and `dataSelectTimeoutMs(t)` (0 = no-timeout) sets it for the data selectors only. Documented ladder: `LATENCY_SENSITIVE_SELECT_TIMEOUT_MS = 10` for latency-sensitive groups, `DEFAULT_SELECT_TIMEOUT_MS = 100` otherwise. The `ServiceGroup` connector selector stays bounded (100 ms) in all modes — the connector path is low-rate and the bounded window is its liveness backstop.

### Inbound Handoff (SPSC)
`PipelineByteTransport` moves bytes from the selector thread to the protocol thread through the growable ring buffer with a strict one-writer / one-reader discipline (writer = `onRead` on the selector thread, reader = `receiveWithTimeout` on the protocol virtual thread). The signaling is a volatile `ready` flag plus a `LockSupport` park of the reader (opt_2 P0-3) — no AQS:

- **Wake:** the writer sets the flag and calls `unpark(readerThread)` on every append; the reader publishes its own thread before parking. The wake is unconditional — a transition guard on the writer races with the reader's pre-park clear and can drop the last wake of a cycle. Batching is realized consumer-side: the reader drains the WHOLE ring per wake, so a burst of fires within one select cycle costs one release.
- **Re-check:** the reader's pre-park `ready = false` clear can erase a writer's flag write before the writer's unpark lands, so the post-wake re-check trusts the ring as well (`ready || count > 0 || open/eof`).
- **Slices:** the reader parks in bounded 10 ms slices so an INTERRUPTED reader exits within one slice (the replaced `Semaphore.tryAcquire` returned on interrupt; `LockSupport` park ignores the flag — the slice checks it and preserves it).
- **Data section:** `add`/`fetch` stay `synchronized` — the monitor is the SPSC guard; the grow/compact path is the fallback the ring's contract already documents.

Measured effect (opt_2 WIP B-1/B-2, Phase 2): the JMH `inboundHandoff` pair is time-neutral (149,041 → 146,554 ops/s per thread, error bands overlap) but halves the allocation traffic (32.0 → 16.0 B/op — the per-wait AQS Park Node is gone), and the ssh service-branch A/B went 419.51 → 900.34 exchanges/s with p50 0.74 → 0.32 ms and p99 19.99 → 9.36 ms (with the P0-2 no-timeout select in the same run). The TLS subclass (`SslPipelineByteTransport`) and the MQTT one-shot receiver (`MqttPipelineTransport`) drive the same `wakeReader()` / `waitForData()` sections. Contract regression: `PipelineByteTransportSpscHandoffTest` (100k-iteration lockstep with per-byte order verification, burst through the grow/compact path, EOF/close/interrupt wakes of a parked reader) alongside the unchanged `PipelineTransportTest` / `PipelineByteTransportShortReadTest`.

### Outbound Dispatch (inline drain)
Outbound is symmetric with inbound: both managers fire `ChannelPipeline.fireWrite(channel)` inline on the selector thread for writable keys, where `PipelineByteTransport.onWrite` drains the send queue in a non-blocking `channel.write` loop bounded by socket readiness (opt_2 P0-1). That removed the task hop between the writable event and the drain — the VT task handoff measured at ~6.8 µs/op in JMH (`TransportHandoffBenchmark.drainViaPool` vs `drainInline`; production now runs the inline row). Coalescing falls out: a key dispatches once per select iteration, and a drain that empties the queue disarms `OP_WRITE` via `registerOps`, so a duplicate writable event cannot re-run a drain that is in flight. The D-4 FIFO write-ordering invariant is preserved — `onWrite` drains under the transport's lock and re-inserts a partially written buffer at the HEAD of the queue. Error containment matches the removed pool task (handler exception → log + `fireError`, no loop kill; `ServiceGroup.selectorLoop` carries the D-47 `RuntimeException` guard for in-loop dispatch). `ProcessingThread.processWritable()` remains available for direct use as the legacy pool-hop shape; the managers no longer call it.

**Send-copy pooling (opt_2 P1-4).** The mandatory enqueue-time copy in `send()` takes its backing array from `BufferPool` for copies ≤ 64 KiB (`BufferPool.MAX_POOLABLE_CAPACITY`); larger copies allocate directly — the shared pool must not park large buffers (a RAM policy, not a perf one: parking `maxPoolSize` large buffers holds O(maxPoolSize × message size) for no reuse). The buffer is returned at the points where its last byte is consumed: in `onWrite` after the buffer's last byte is handed to the socket (a partial write keeps it checked out — the D-4 head requeue already tracks the live buffer), in `close()` for whatever is still queued, and on the drain's `IOException` path before the transport closes. `InMemoryByteTransport` runs the same scheme (sender pools the send copy and the TCP-semantic chunk splits; the receiver's `receiveWithTimeout` returns the buffer once fully consumed, head-requeued on a partial read; the zero-length poison marker is skipped by a `capacity > 0` guard). Two JDK-25 realities the pooling surfaced: `ByteBuffer.get(ByteBuffer)` is gone (the copy is `put`/`arraycopy` — `put(src)` takes ALL of src's remaining, so the chunk split uses a bounded `copyBounded`), and `BufferPool.getBuffer` enforces its documented `capacity ≥ required` contract — its scan now HOLDS every polled buffer until it ends, because re-offering a too-small buffer mid-scan lets a concurrent getter poll it right back and two scans ping-pong it forever (unbounded livelock — the in-memory transport tests caught it), while the lazy staging list keeps the steady-state hit path allocation-free. Measured (opt_2 WIP B-1 `sendCopyAlloc`, same shape both sides): 1,096 → 24 B/op per 1 KB send (−97.8 %), 55.9 → 36.7 ns/op. The send copy itself is allocation-free in steady state; the residual 24 B is `ConcurrentLinkedQueue` node bookkeeping in the bench's degenerate single-connection regime (its one-element pool queue oscillates empty↔1 — an offer into the empty state allocates a node; in a multi-connection production regime the queue is never empty and the offer appends to the existing tail).

**Idle-Drain Receive (opt_2 P1-5).** `ByteTransport.receiveUntilIdle(dst, idleMs, timeout, unit)` — the quiet-gap read for line/framed protocol readers: the first-byte wait runs the FULL budget (the gate paces delivery, not first-byte latency), then a quiet gap of `idleMs` ends the read; -1 only when nothing arrived and the transport is closed or the budget exhausted; `idleMs == 0` degenerates to a single short read. `PipelineByteTransport` overrides it ring-native (direct `fetch` + the P0-3 wait section) and `SslPipelineByteTransport` mirrors via `observeHandshake()`; `MqttPipelineTransport` is deliberately not overridden (its one-shot receive contract is specific to the legacy path). The facility is for slice-honoring transports: the gate is only as tight as the transport's `receiveWithTimeout` honors the requested slice — for a read that blocks for a FIXED bound (a blocking socket read on a fixed `SO_TIMEOUT`) the gate degrades to that bound, and one call can take up to two of the caller's per-call budgets, so a caller enforcing its own deadline between calls loses that enforcement on a delivered-byte return. Measured (opt_2 WIP O2-13, B-1 burst row, B-2 Phase-5 rows): the microbench park count per line is equal-or-worse (2.004 → 2.990) while call re-entry halves (2.0 → 1.0); the socket-branch reader opt-in (1 ms gate) collapsed the imap socket-server eval to ≈ 1.67 fetches/s in-flight (baseline 8,839), and under concurrent-run load the opt-in run failed 3 of 4 eval cells with 5 s SOTEs and hung the fourth while the same code without the opt-in was 4/4 green in the full-suite run — the opt-in was rejected and the readers reverted; the facility remains available for slice-honoring transports.

### Accept Path Contract (D-16)
`SelectableChannelManager.handleAccept` runs on the connection pool virtual thread in the order `register(channel, OP_READ) → selector.wakeup() → pipeline.fireConnect(channel)` — the wakeup happens BEFORE `fireConnect`, so the selector thread may read a fast client's bytes and dispatch `fireRead` before the handler's `onConnect` runs. The order is a de-facto contract and must NOT be reordered at the manager level: a handler's first `send()` needs the selection key registered to arm `OP_WRITE` through `registerOps`, and the reordering tried during the original D-16 work broke the dns server deterministically. The discipline lives in the handlers instead: **service-branch handlers create per-client state through the channel-keyed map's `computeIfAbsent` from BOTH `onConnect` and the first `onRead`** — if the first read wins the race its bytes are buffered into the transport, never dropped (a dropped first read dies on the connection's read budget: the one-shot dns TC→TCP exchange lost its query and the client saw a bare EOF — opt_2 WIP O2-11, which full-suite regression caught at a ~1 %-per-exchange rate once the registration-site wakeup made the interleaving systematic). Carrying the discipline: syslog, ftp, modbus, telnet (original D-16) plus, after O2-11, dns (`DnsServerServiceHandler`), ssh (`SshServerServiceHandler`), amqp (`AmqpContainerChannelHandler`), kafka (`KafkaBrokerChannelHandler`), stomp (`StompServerChannelHandler`), mqtt (`MqttBrokerChannelHandler` — its `newTransport` factory wraps TLS initialization in `IllegalStateException` because a `computeIfAbsent` mapping function cannot throw checked exceptions, and `onRead` handles a failure exactly as `onConnect` does: log + close). Regression: `DnsOneShotTcpConnectRaceTest` (3000 one-shot TCP exchanges; pre-fix it failed within the first ~100).

#### UDP Dispatch in ServiceGroup
ServiceGroup dispatches UDP readable events differently from TCP. For non-UDP channels, `dispatchKey()` submits a `ProcessingThread` task which calls `channel.read(buffer)` and then `ChannelPipeline.fireRead()`. This does not work for UDP because `ProcessingThread` consumes the datagram via `channel.read()`, and then `DatagramHandler.onRead()` tries `receiveDatagram()` on an already-empty channel.

For `UdpDataChannel`, `dispatchKey()` instead:
1. Calls `receiveDatagram()` directly on the `UdpDataChannel` to get the datagram data and sender address (`DatagramPacketInfo`)
2. Invokes `ChannelPipeline.fireDatagram(channel, packetInfo)` to dispatch the datagram to all `DatagramHandler` instances in the pipeline

`ChannelPipeline.fireDatagram(DataChannel, DatagramPacketInfo)` iterates all handlers, invoking `onDatagram()` on each `DatagramHandler` in the chain (non-datagram handlers are skipped). This preserves the sender address metadata that would be lost if the datagram were read as raw bytes through the TCP-oriented `fireRead()` path.

### ByteBuffer Stream Contract (DP/DF Pipeline)
The transport layer (`ProcessingThread` + `SelectableChannelManager`) and the codec layer have a clear contract for handling TCP byte streams:

- **Transport hands chunks, carries only the handler's remainder**: `SelectableChannelManager.dispatchKey()` reads INLINE on the selector thread into the persistent per-channel buffer; any bytes the pipeline did not consume stay in that buffer and are flushed first on the next cycle (the backpressure gate). `ProcessingThread.processReadable()` (the ServiceGroup-only path) does the same with its per-instance buffer — it reads up to the full buffer and holds the unconsumed tail. Protocol-unit accumulation lives in the codec layer.
- **Codecs DO accumulate**: Codecs in the pipeline (e.g. `Http2FrameCodec`, `RtspCodec`, `SipCodec`, `LdapCodec`) are stateful stream transformers. Each maintains an internal `ByteBuffer` accumulator, combines incoming chunks with previously buffered partial data, extracts complete protocol units, and saves the remainder.
- **Partial data is normal**: A single `read()` may deliver a fragment of a message, exactly one message, or multiple messages. This is a normal TCP condition, not an error.

This contract is documented in the Javadoc of both `ProcessingThread` (class-level) and `SelectableChannelManager.dispatchKey()`. The pattern originates from `Http2FrameCodec` and has been adopted by `RtspCodec`, `SipCodec`, and `LdapCodec`.

### Decorator / Filter (ContextPropagationFilter)
`ContextPropagationFilter<T>` extends `AbstractDataFilter` and is installed in a service's filter chain. On each `doFilter` call it copies Request- and Session-scope attributes from a source `ServiceContext` into the current context, enabling scope propagation across service boundaries without coupling the services directly.

## Data Flow

### Service data processing (unchanged)
```mermaid
graph LR
    subgraph "Service.consume(ctx, I...)"
        DFI1["DF&lt;I&gt; filters"] --> CTO["convertToOutput"] --> DFO1["DF&lt;O&gt; filters"] --> Accept["accept(O...)"]
    end

    subgraph "Service.submit(ctx, O...)"
        DFO2["DF&lt;O&gt; filters"] --> CTI["convertToInput"] --> DFI2["DF&lt;I&gt; filters"] --> Produce["produce(I...)"]
    end
```

### NIO channel I/O
```mermaid
graph TD
    SCM["SelectableChannelManager<br/>(selector virtual thread)"] --> Sel["Selector.select() → selected keys"]
    Sel --> Dispatch["dispatchKey(key)"]
    Dispatch --> Readable["key.isReadable()"]
    Dispatch --> Writable["key.isWritable()"]
    Dispatch --> Connectable["key.isConnectable()"]
    Readable --> ReadCh["channel.read into the persistent per-channel buffer<br/>(inline on the selector thread)"]
    ReadCh --> FireRead["ChannelPipeline.fireRead(channel, buffer)<br/>(unconsumed remainder stays — backpressure)"]
    FireRead --> Handlers1["handler1.onRead → handler2.onRead → ..."]
    Writable --> FireWrite["ChannelPipeline.fireWrite(channel)<br/>(inline non-blocking drain)"]
    Connectable --> FireConn["finish connect + ChannelPipeline.fireConnect(channel)<br/>(inline)"]
```

## Dual API Approach

| Style | Sync (primary) | Async (wrapper) |
|-------|------|-------|
| **Procedural** | `service.consume(ctx, data)` | `asyncService.consume(ctx, data)` → `CompletableFuture<Void>` |
| **Functional** | `ServicePipeline.map().filter().process()` | `AsyncServicePipeline.process()` → `CompletableFuture<List<T>>` |
| **Manager** | `servicesManager.startAll()` | `asyncServicesManager.startAll()` → `CompletableFuture<Void>` |

The sync variant is the core implementation; the async variant is a thin wrapper that submits work to `Executors.newVirtualThreadPerTaskExecutor()`. Callers who need `CompletableFuture` composability (e.g., combining results from multiple services, timeouts, or reactive pipelines) use the async API. Callers who prefer straightforward sequential code use the sync API directly — on virtual threads, this is equally performant.

## Scope Hierarchy

```mermaid
graph TD
    Site["SiteScope<br/>(global, shared across all)"] --> App["ApplicationScope<br/>(per application)"]
    App --> Session["SessionScope<br/>(per user session)"]
    Session --> Request["RequestScope<br/>(per request, short-lived)"]
```

All scopes use ConcurrentHashMap for thread-safe attribute storage. Each scope has independent lifecycle — destroying a child scope does not affect parent.

## Thread Safety Model

- **Scopes**: ConcurrentHashMap for attributes, UUID-based IDs
- **State**: AtomicReference<ProcessorState> (inherited from AbstractDataProcessor)
- **Statistics**: Atomic counters per type (inherited from ProcessorStatistics)
- **Connected flag**: AtomicBoolean in AbstractService
- **ServicesManager**: ConcurrentHashMap<String, Service<?,?>>
- **Async execution**: Virtual thread per task via Executors.newVirtualThreadPerTaskExecutor()
- **SelectableChannelManager**:
  - `channelsByService` / `pipelinesByService` — ConcurrentHashMap, safe for concurrent register/unregister
  - `running` — AtomicBoolean guards event loop start/stop
  - `selectorThread` — volatile reference; joined with 5 s timeout on stopEventLoop
  - Two independent virtual-thread pools: `connectionPool` (connection tasks) and `processingPool` (I/O dispatch)
- **ChannelPipeline**: CopyOnWriteArrayList allows handler add/remove during event dispatch without locking
- **ProcessingThread**: each readiness event gets its own virtual thread; `ByteBuffer` is owned per-instance and not shared
- **ConnectionThread**: volatile Thread reference; `cancel()` uses thread interrupt for cooperative cancellation
- **ServiceGroup**: AtomicBoolean `running`, AtomicInteger `nextSelectorIndex` for round-robin, CopyOnWriteArrayList for registered channels
- **ServiceGroupStatistics**: ThreadLocal<Integer> for per-thread selector index; all counters are AtomicLong or AtomicLongArray; `Snapshot` record is immutable
- **UdpDataChannel**: `selectionKey` is volatile to support deferred registration from a different thread

## Extension Points

- Subclass `AbstractService` for custom services
- Use `ServiceBuilder` for lambda-defined services
- Implement `Scope` for custom scope types
- Extend `AccessControl` for custom permission logic
- Implement `ServicesManager` for custom lifecycle management
- Implement `DataChannel` for custom transport (in-memory, socket, pipe, etc.)
- Implement `ChannelHandler` and add to a service's `ChannelPipeline` for custom I/O processing
- Extend `SelectableChannelManager` to override buffer sizes, selector timeout, or dispatch strategy
- Implement `DatagramHandler` for custom UDP datagram processing
- Extend `UdpDataChannel` or `MulticastDataChannel` for custom UDP transport behavior
- Configure `UdpChannelManager` for custom receive buffer sizes or handler chains
- Install `ContextPropagationFilter` in a service filter chain to propagate ServiceContext scopes across service boundaries

## Package Map

| Package | Contents |
|---|---|
| `service` | Service, AsyncService, ServiceState, ServiceContext |
| `service.user` | ServiceUser, AccessControl |
| `service.scope` | SiteScope, ApplicationScope, SessionScope, RequestScope |
| `service.manager` | ServicesManager, AbstractServicesManager, SelectableChannelManager, UdpChannelManager, AsyncServicesManager, ConnectionThread, ProcessingThread, ServiceGroup, ServiceGroupStatistics |
| `service.channel` | DataChannel, ChannelHandler, ChannelPipeline, UdpDataChannel, DatagramHandler, MulticastDataChannel, MulticastConfig, DatagramPacketInfo |
| `service.filter` | ContextPropagationFilter |
| `service.functional` | ServicePipeline, AsyncServicePipeline, ServiceBuilder, ServiceComposer |
| `service.util` | BufferPool |
| `service.passthrough` | Pass-through connection infrastructure (BufferUtils, WireCaptureInterceptor, …) |

## UDP Transport

The service module provides UDP-based communication alongside the existing TCP/NIO channel infrastructure.

### UdpDataChannel

Implements `DataChannel` for UDP datagrams, wrapping a `java.nio.channels.DatagramChannel`. Provides `sendTo(ByteBuffer, SocketAddress)` and `receiveDatagram()` (returns the `DatagramPacketInfo`) in addition to the standard `read`/`write` from `DataChannel` (unconnected `read` discards the sender address — use `receiveDatagram()` to keep it; `write` requires connected mode, use `sendTo()` for unconnected UDP). Unlike TCP channels, each datagram operation operates on a complete datagram rather than a byte stream.

### DatagramHandler

Event callback interface for datagram I/O events, analogous to `ChannelHandler` for TCP:
- `onDatagram(channel, packet)` — called when a datagram is received (the `DatagramPacketInfo` carries sender, payload, timestamp)
- `onSendComplete(channel, target)` — called after a datagram has been sent to `target`
- `onError(channel, cause)` — called on I/O errors

### MulticastDataChannel

Extends `UdpDataChannel` with multicast group management:
- `joinGroup(MulticastConfig)` / `leaveGroup(MulticastConfig)` — multicast membership (join requires a bound socket)
- `MulticastConfig(networkInterface, group, ttl, loopback)` — the membership key
- Supports multiple simultaneous group memberships

### MulticastConfig

Configuration record for multicast settings `(networkInterface, group, ttl, loopback)`:
- Group address (multicast IP)
- Network interface selection
- Time-to-live (TTL) for outgoing datagrams (1-255)
- Loopback option (whether multicast packets loop back to the sender)

### DatagramPacketInfo

Metadata record `(sender, data, timestamp)` — the datagram's sender address, its payload buffer, and the receive timestamp (nanoseconds). Passed to `DatagramHandler.onDatagram` to identify the sender without parsing the datagram payload.

### UdpChannelManager

Selector-driven UDP channel manager extending `SelectableChannelManager`:
- On each OP_READ, drains the channel's queued datagrams on a dedicated `datagramPool` of virtual threads, invoking `onDatagram` on `DatagramHandler` instances (other handlers get `onRead` with the payload)
- `registerUdpChannel(service, channel)` / `bindAndRegister(service, address)` are the registration entry points; the event loop starts via the inherited `startEventLoop()` + `startAll()`
- `processUdpRead` preserves datagram order within one drain task (a re-queued task per packet would let deliveries interleave)

### ServiceGroup Multi-Selector I/O
```mermaid
graph TD
    SG["ServiceGroup"] --> CS["Selector[0] (connector)<br/>OP_ACCEPT, OP_CONNECT"]
    SG --> DS1["Selector[1] (data)<br/>OP_READ, OP_WRITE"]
    SG --> DS2["Selector[2] (data)<br/>OP_READ, OP_WRITE"]
    CS --> CT["Connector virtual thread"]
    DS1 --> DT1["Data virtual thread 1"]
    DS2 --> DT2["Data virtual thread 2"]
    DT1 --> Dispatch1["dispatchKey → ProcessingThread"]
    DT2 --> Dispatch2["dispatchKey → ProcessingThread"]
    Dispatch1 --> Pool["processingPool<br/>(virtual thread per task)"]
    Dispatch2 --> Pool
    Pool --> Pipeline["ChannelPipeline.fireRead/fireWrite"]
    SG --> Stats["ServiceGroupStatistics<br/>(ThreadLocal auto-routing)"]
```

### UDP Data Flow

```mermaid
graph TD
    UCM["UdpChannelManager"] --> VT["per-channel virtual thread<br/>(receive loop)"]
    VT --> Recv["UdpDataChannel.receive(buffer)<br/>→ DatagramPacketInfo"]
    Recv --> OnRecv["DatagramHandler.onReceive<br/>(channel, data, packetInfo)"]
    OnRecv --> Chain["handler1.onReceive → handler2.onReceive → ..."]
```

## Dependencies

- `blocks` — DataProcessor, DataFilter, Context, ProcessorState, ProcessorStatistics
- `slf4j-api` — Logging
- JDK NIO — `java.nio.channels.{Selector, SelectionKey, SelectableChannel, DatagramChannel}` (no external NIO library)

## Related Documentation

- [Module README](../README.md) | [Requirements](REQUIREMENTS.md)
- [Root Architecture](../../doc/ARCHITECTURE.md) | [Root README](../../README.md)
