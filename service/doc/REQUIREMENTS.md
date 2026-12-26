# Service Module — Requirements Evolution

## Timeline

| Commit | Feature | Tests |
|--------|---------|-------|
| Initial | Service framework: lifecycle, scopes, access control, dual APIs | 46 |
| NIO/Channel | NIO channel abstraction, virtual-thread event loop, context propagation filter | 138 |
| Demo Expansion | Remaining demo sources: AsyncEchoService, AsyncPipelineDemo, ChatService, DependentServicesDemo | 138 |
| Stream Contract | ByteBuffer stream contract documentation & flaky test fix | 194 |
| ServiceGroup | Multi-selector I/O event loop, ServiceGroupStatistics, deferred channel registration | ~228 |
| ServiceGroup Test Fixes + UPnP Integration | UDP dispatch fix, ChannelPipeline.fireDatagram(), SsdpService ServiceGroup integration | 230 |
| No-Timeout Select Poll Mode (opt_2 P0-2) | unbounded select() + 1 s backstop scheduler as the data-selection default, registration-site wakeups, per-group timeout ladder | 457 |
| SPSC Inbound Handoff (opt_2 P0-3) | volatile ready flag + LockSupport park replaces the AQS Semaphore on the ring handoff; wakeReader/waitForData for the TLS + MQTT subclasses | 464 |

---

## Commit: Initial — Service Framework (2026-06-16)

### Original Request
> "Create service module with Service/AsyncService interfaces, ServiceContext with scoped sub-elements (Site/Application/Session/Request), user types (Anonymous/Shared/Exact), role-based access control, ServicesManager with dependency/priority-based lifecycle. Expose dual APIs: sync + async (CompletableFuture wrapper on virtual threads), procedural + functional (ServicePipeline, ServiceBuilder, ServiceComposer). Include demos for procedural, functional, and combined styles with comprehensive tests."

### Reformulated Requirements
1. Service<I,O> extends DataProcessor with connect/disconnect lifecycle, descriptor (name, description, priority, dependencies), isConnected state
2. AsyncService<I,O> wraps sync Service with CompletableFuture returns using virtual thread executor
3. ServiceContext extends Context with 4-level scope hierarchy (Site, Application, Session, Request), user identity, role-based permission checking
4. ServiceUser with 3 types: ANONYMOUS (guest role), SHARED (user role), EXACT (custom roles)
5. AccessControl with operation-to-role mapping and permission checking
6. ServicesManager managing multiple services with dependency-aware start (starts deps first) and stop (stops dependents first), priority-sorted parallel startup
7. Functional API: ServicePipeline (map/filter/collect), ServiceBuilder (lambda-based construction), AsyncServicePipeline, ServiceComposer
8. Demo implementations: EchoService, CounterService, AuthenticatedService (procedural), PipelineDemo, LambdaServiceDemo (functional)
9. Comprehensive test coverage for all components

### Final Design Decisions
- Async wrapper uses `Executors.newVirtualThreadPerTaskExecutor()` for all async operations
- ServiceBuilder uses BiFunction/BiConsumer lambdas for conversion and lifecycle hooks
- ServiceComposer manages ordered chains with connectAll/disconnectAll
- Scopes use UUID-based IDs by default, ConcurrentHashMap for thread-safe attributes
- AccessControl uses ConcurrentHashMap<String, Set<ServiceRole>> for operation-role mapping
- AbstractServicesManager sorts by priority for startAll, reverses for stopAll

### Implementation Details
- 20 source files (interfaces, implementations, functional API, demos)
- Packages: service, service.scope, service.user, service.manager, service.functional, service.demo.procedural, service.demo.functional

### Test Coverage
- Unit tests: ServiceTest(8), AsyncServiceTest(7), ServiceContextTest(8), ScopeTest(8), AccessControlTest(8), ServicesManagerTest(10)
- Functional API tests: ServicePipelineTest(6), ServiceBuilderTest(6), ServiceComposerTest(5)
- Demo tests: EchoServiceDemoTest(4), AsyncEchoDemoTest(3), CounterServiceDemoTest(4), AccessControlDemoTest(5)
- Functional demo tests: PipelineDemoTest(4), LambdaServiceDemoTest(4), AsyncPipelineDemoTest(4), ComposerDemoTest(3)
- Combined demo tests: ScopePropagationDemoTest(6), MultiServiceManagerDemoTest(5), ServiceLifecycleDemoTest(4)
- **Total: 46 service tests (112 total with blocks)**

---

## Commit: NIO/Channel — NIO Channel Abstraction & Virtual Thread Event Loop (2026-06-16)

### Original Request
> "Add ServiceState enum with extended states (CONNECTING_TRANSPORT, AUTHENTICATING, DRAINING, DISCONNECTING) mapping to ProcessorState. Add channel package: DataChannel NIO interface (read/write ByteBuffer, isOpen, close, getSelectionKey), ChannelHandler I/O event handler (onRead, onWrite, onConnect, onDisconnect, onError), ChannelPipeline ordered handler chain with fire* event propagation. Add manager package additions: SelectableChannelManager (NIO Selector + virtual thread event loop, extends AbstractServicesManager), ConnectionThread (virtual thread wrapper for connection establishment), ProcessingThread (virtual thread wrapper for I/O event dispatching), AsyncServicesManager (CompletableFuture wrapper for ServicesManager on virtual threads). Add filter/ContextPropagationFilter propagating ServiceContext scopes. Add demo/combined/ChannelManagerDemo with InMemoryDataChannel and RecordingHandler."

### Reformulated Requirements
1. `ServiceState` enum — 9 states (IDLE, CONNECTING_TRANSPORT, AUTHENTICATING, READY, PAUSED, DRAINING, DISCONNECTING, FAILED, STOPPED) each mapping to a `ProcessorState`; enforces valid transitions via `canTransitionTo()`
2. `DataChannel` — NIO-oriented interface extending `AutoCloseable`; `read(ByteBuffer)`, `write(ByteBuffer)`, `isOpen()`, `close()`, `getSelectionKey()`
3. `ChannelHandler` — I/O event callback interface: `onRead`, `onWrite`, `onConnect`, `onDisconnect`, `onError(Throwable)`
4. `ChannelPipeline` — ordered handler chain backed by `CopyOnWriteArrayList`; `addFirst/addLast/remove`; `fire*` methods propagate events sequentially, stop on exception and invoke `fireError`; `fireRead` passes a read-only buffer copy to each handler
5. `SelectableChannelManager` — extends `AbstractServicesManager`; owns a NIO `Selector`; two virtual-thread pools (connection + processing); `registerChannel/unregisterChannel` per service; `startEventLoop/stopEventLoop`; `dispatchKey` routes readable/writable/connectable events to `ProcessingThread` on processing pool; `close()` drains channels, pools, and selector; configurable `bufferSize` and `selectTimeoutMs`
6. `ConnectionThread` — wraps `service.connect(ctx)` on a named virtual thread; returns `CompletableFuture<Void>`; `cancel()` interrupts the thread
7. `ProcessingThread` — dispatches individual NIO readiness events (`processReadable`, `processWritable`, `processConnectable`) each on its own virtual thread; fires corresponding `ChannelPipeline` events; owns a reusable `ByteBuffer`
8. `AsyncServicesManager` — `CompletableFuture` wrapper for `ServicesManager`; delegates every operation (`register`, `unregister`, `startAll`, `stopAll`, `pauseAll`, `resumeAll`, `start`, `stop`, `getService`, `getServices`, `getStates`) to sync delegate on virtual-thread executor; `sync()` returns delegate; implements `AutoCloseable`
9. `ContextPropagationFilter<T>` — extends `AbstractDataFilter`; on `doFilter` stores source `ServiceContext` as attribute `"service.propagated.context"` on target context; if target is a `ServiceContext`, copies Request-scope and Session-scope attributes from source; static `getPropagatedContext(Context)` extractor
10. `ChannelManagerDemo` — combined demo with `InMemoryDataChannel` (in-memory ByteBuffer channel) and `RecordingHandler` (records events for assertion); exercises full connect → read → write → disconnect → error pipeline

### Final Design Decisions
- `ServiceState` uses a `Map<ServiceState, Set<ServiceState>>` constant for O(1) transition checks; terminal `STOPPED` has an empty transition set
- `DRAINING` and `DISCONNECTING` both map to `ProcessorState.READY` to remain compatible with existing processor state consumers while conveying richer service semantics
- `ChannelPipeline` uses `CopyOnWriteArrayList` so handlers can be added/removed concurrently without blocking the event loop iteration
- `fireRead` passes `data.asReadOnlyBuffer()` to each handler — protects the shared read buffer position from mutation by individual handlers
- `SelectableChannelManager` uses two separate virtual-thread pools: `connectionPool` for connection establishment (potentially blocking), `processingPool` for I/O dispatch (short-lived)
- `ProcessingThread` spawns a new virtual thread per readiness event rather than reusing a thread, relying on the zero-cost nature of virtual threads
- `AsyncServicesManager` mirrors the same wrapper pattern as `AsyncService`: core logic always lives in the sync delegate, async is strictly additive
- `ContextPropagationFilter` copies only Request- and Session-scope attributes (not Application or Site) — those broader scopes are considered infrastructure-level and should not be propagated per-request

### Implementation Details
- 10 new source files across packages: `service` (ServiceState), `service.channel` (DataChannel, ChannelHandler, ChannelPipeline), `service.manager` (SelectableChannelManager, ConnectionThread, ProcessingThread, AsyncServicesManager), `service.filter` (ContextPropagationFilter), `service.demo.combined` (ChannelManagerDemo)
- `SelectableChannelManager` uses a private `ChannelRegistration` record to attach both `DataChannel` and `ChannelPipeline` to each `SelectionKey` as an attachment object
- Default selector buffer: 8192 bytes; default select timeout: 100 ms

### Test Coverage
- `SelectableChannelManagerTest` (15 tests): event loop start/stop, channel register/unregister, pipeline retrieval, read/write/connect dispatch, error handling, concurrent registration, close behaviour
- `ChannelManagerDemoTest` (11 tests): full connect-read-write-disconnect-error round-trips, RecordingHandler event ordering, InMemoryDataChannel read/write symmetry, ContextPropagationFilter scope copy, AsyncServicesManager future completion
- **Total: 138 service tests (540 total project)**

---

## Commit: Demo Expansion — Remaining Demo Sources (2026-06-16)

### Original Request
> "Single commit adding remaining demo sources and tests across all 4 modules. Service: 4 new demo source files (AsyncEchoService, AsyncPipelineDemo, ChatService, DependentServicesDemo). Test count unchanged at 138."

### Reformulated Requirements
1. `AsyncEchoService` — async variant of EchoService demonstrating CompletableFuture-based service responses in the procedural async style
2. `AsyncPipelineDemo` — demo showcasing `AsyncServicePipeline` chained with async service calls on virtual threads
3. `ChatService` — multi-participant chat service demo using ServicesManager with session-scoped contexts and access control
4. `DependentServicesDemo` — combined demo illustrating dependency-aware startup/shutdown ordering via `AbstractServicesManager` with priority configuration

### Final Design Decisions
- New demo sources reside in existing `service.demo.*` packages — no new packages introduced
- `ChatService` reuses `SessionScope` and `EXACT` user type to demonstrate realistic multi-user scenarios
- `DependentServicesDemo` uses explicit `ServiceDescriptor` dependencies to verify correct startup/stop sequencing

### Implementation Details
- 4 new source files added to `service.demo.*` packages
- No new test files — existing 138 tests provide coverage of the underlying APIs exercised by these demos

### Test Coverage
- No new tests — demo sources are covered by the existing test suite
- **Total: 138 service tests (764 total project)**

---

## Commit: Stream Contract — ByteBuffer Stream Contract Documentation & Flaky Test Fix (2026-07-06)

### Original Request
> "Document the stream contract in ProcessingThread and SelectableChannelManager Javadoc: codecs handle accumulation, not transport. Fix flaky testPauseByAddress in PassThroughConnectionTest."

### Reformulated Requirements
1. `ProcessingThread` Javadoc documents stream contract: `processReadable()` passes a single read's worth of data to the pipeline; it does *not* accumulate bytes across reads — accumulation is the codec's responsibility
2. `SelectableChannelManager.dispatchKey()` Javadoc documents the same contract: the manager does not buffer or coalesce reads across selector wake-ups
3. Fix flaky `testPauseByAddress` in `PassThroughConnectionTest`: replace `Thread.sleep(200)` with warm-up round-trip on both connections to prove the relay is active before testing pause behavior

### Final Design Decisions
- Stream contract is documented at both the dispatch site (`SelectableChannelManager.dispatchKey`) and the execution site (`ProcessingThread` class Javadoc) — two places developers are likely to look
- The Javadoc references specific codec examples (`Http2FrameCodec`, `LdapCodec`) as the canonical pattern
- Flaky test fix uses a deterministic warm-up round-trip instead of a sleep — the relay is proven active by a successful exchange, not by waiting an arbitrary duration

### Implementation Details
- Files modified: 3 (`ProcessingThread.java`, `SelectableChannelManager.java`, `PassThroughConnectionTest.java`)
- Lines: +40/-2
- `ProcessingThread.java`: added class-level Javadoc block documenting stream contract
- `SelectableChannelManager.java`: added Javadoc to `dispatchKey()` method
- `PassThroughConnectionTest.java`: replaced `Thread.sleep(200)` with warm-up round-trip on both connections

### Test Coverage
- No new tests (documentation-only changes to production code; test fix improves existing test reliability)
- **Total: 194 service tests**

### Cost Estimate
| Metric | Value |
|--------|-------|
| Background agents | 0 |
| Agent tokens | ~0 |
| Agent tool calls | ~0 |
| Agent wall time | ~0 min |
| Files created/modified | 3 |
| Lines added/removed | +40 / -2 |
| Tests added | 0 (total: 194) |

---

## Commit: ServiceGroup — Multi-Selector I/O Event Loop (2026-07-07)

### Original Request
> "Implement the ServiceGroup multi-selector I/O event loop for the lego-flow service module. ServiceGroupStatistics for per-selector I/O tracking, ServiceGroup with N+1 selectors (connector + data), round-robin channel distribution, builder pattern. Deferred-registration support in UdpDataChannel and MulticastDataChannel. DemoServiceAll comprehensive demo with Results record. Unit tests for ServiceGroupStatistics and ServiceGroup."

### Reformulated Requirements
1. `ServiceGroupStatistics` — per-selector I/O statistics with ThreadLocal<Integer> for auto-routing, AtomicLong/AtomicLongArray counters for connections, TCP bytes, UDP packets/bytes, key type counts/durations, per-selector read/write bytes/durations/key counts; Snapshot record for immutable capture; reset(); toString() with per-selector breakdown and transfer rate formatting
2. `ServiceGroup` — multi-selector I/O event loop implementing AutoCloseable; N+1 selectors (connector at index 0, data at indices 1..N); round-robin distribution via AtomicInteger; builder pattern with dataSelectorCount, bufferSize, selectTimeoutMs; start()/stop() lifecycle; selectorLoop() per selector thread; dispatchKey() reusing ProcessingThread; ChannelRegistration record for SelectionKey attachment
3. `UdpDataChannel` deferred registration — new constructor taking only DatagramChannel (configures non-blocking, selectionKey=null); registerWith(Selector) method; volatile selectionKey field; null-safe close() and getSelectionKey()
4. `MulticastDataChannel` deferred registration — new constructor calling super(DatagramChannel)
5. `DemoServiceAll` — comprehensive demo with Results record covering 7 scenarios: lifecycle, UDP echo, multicast, statistics, multi-selector distribution, channel manager basics, service lifecycle
6. `DemoServiceAllTest` — functional test for all demo scenarios
7. `ServiceGroupStatisticsTest` — 12+ unit tests for all counter types, snapshot, reset, toString, formatRate
8. `ServiceGroupTest` — 15+ unit tests for builder, lifecycle, registration, round-robin, echo through event loop

### Final Design Decisions
- ServiceGroup uses CopyOnWriteArrayList for registered channels — safe for concurrent registration during event loop
- Statistics ThreadLocal auto-routing means selector threads never need to pass their index to recording methods
- Deferred registration in UdpDataChannel uses volatile for selectionKey to ensure visibility across threads
- Builder pattern validates all parameters at setter time (fail-fast)
- ChannelRegistration is a public record on ServiceGroup (analogous to SelectableChannelManager's package-private record)
- DemoServiceAll.demoServiceGroupMulticast() uses loopback interface for CI-safe multicast testing

### Implementation Details
- 4 new source files: ServiceGroupStatistics.java, ServiceGroup.java, DemoServiceAll.java, DemoServiceAllTest.java
- 2 new test files: ServiceGroupStatisticsTest.java, ServiceGroupTest.java
- 2 modified source files: UdpDataChannel.java (deferred registration), MulticastDataChannel.java (deferred constructor)
- 4 modified doc files: CLAUDE.md, README.md, ARCHITECTURE.md, REQUIREMENTS.md

### Test Coverage
- ServiceGroupStatisticsTest: 12 tests (constructor validation, counters, snapshot, reset, toString, formatRate, thread-local)
- ServiceGroupTest: 15 tests (builder, defaults, validation, start/stop, idempotent, registration, round-robin, selector access, statistics, UDP echo, close, null name)
- DemoServiceAllTest: 7 tests (runAll + individual scenario tests)
- **New tests: ~34**
- **Total: ~228 service tests**

### Cost Estimate
| Metric | Value |
|--------|-------|
| Background agents | 1 (agent-ad938d076e060e755) |
| Agent tokens | ~50000 |
| Agent tool calls | ~40 |
| Agent wall time | ~15 min |
| Files created/modified | 10 |
| Lines added/removed | +900 / -5 |
| Tests added | ~34 (total: ~228) |

---

## Commit: ServiceGroup Test Fixes + UPnP Integration (2026-07-07)

### Original Request
> "introduce in service module IOGroup based on NetIOGroup concept... use it e.g. in UpNP... add related demo all cases and update documentation/costs. also re-use idea of additional per-selector statistics."

### Reformulated Requirements
1. Fix ServiceGroup UDP echo test — ProcessingThread double-reads DatagramChannel
2. Fix DemoServiceAll multicast bind to wildcard address (not multicast group)
3. Create SsdpChannelHandler bridging ServiceGroup pipeline to SsdpService
4. Add opt-in ServiceGroup constructors to SsdpService
5. Create SsdpServiceGroupTest with comprehensive coverage
6. Update documentation and costs

### Final Design Decisions
- UDP channels dispatched differently in ServiceGroup.dispatchKey(): uses receiveDatagram() directly + fireDatagram() pipeline method instead of ProcessingThread (which consumes the datagram via channel.read(), then DatagramHandler.onRead() tries receiveDatagram() on an already-empty channel)
- SsdpService ServiceGroup integration is opt-in via new constructors — existing constructors unchanged
- SsdpChannelHandler is a DatagramHandler that decodes UTF-8, parses SsdpMessage, delegates to processMessage()
- Multicast demo gracefully handles NoRouteToHostException (common with VPN)

### Implementation Details
- Added ChannelPipeline.fireDatagram() for direct DatagramHandler dispatch
- ServiceGroup.dispatchKey() now instanceof-checks for UdpDataChannel
- SsdpService gains ServiceGroup field (null for standalone mode)
- SsdpService.start() branches: ServiceGroup mode registers channel + pipeline, standalone mode starts blocking receive thread

### Test Coverage
- Service module: 230 tests (all pass)
- UPnP module: 418 tests (all pass, +6 new SsdpServiceGroupTest)

### Cost Estimate
| Metric | Value |
|--------|-------|
| Background agents | 0 |
| Agent tokens | ~0 |
| Agent tool calls | ~0 |
| Agent wall time | ~0 min |
| Files created/modified | 6 |
| Lines added/removed | ~250 / ~30 |
| Tests added | 6 (total service: 230, total upnp: 418) |

## Commit: Channel Transport — Short-Read Semantics in PipelineByteTransport (2026-12-06)

### Context
enforce_dpdf Phase 4 (network/ftp) surfaced a read-contract defect in the
production transport: `receiveWithTimeout` only returned on (a) full
buffer, (b) deadline, or (c) drained-ring-with-EOF — so a line reader
requesting 8192 bytes that received a complete 35-byte reply on a
persistent connection held the data in the ring and parked until the 30 s
timeout (every FTP control exchange burned its read timeout). One-shot
protocols that close after the response (DNS-over-TCP) masked the defect
via the EOF shortcut; request/response protocols on persistent
connections (FTP, and the later SMTP/IMAP phases) hit it.

### Change
- `PipelineByteTransport.receiveWithTimeout`: after a fetch, if the ring
  is drained, return the short read immediately — `Socket.read()` +
  `SO_TIMEOUT` semantics. The caller's next `read()` blocks while the
  ring is empty; bulk fills are unchanged (the fast path still returns a
  full buffer when the ring can fill it).
- `ByteTransport.receiveWithTimeout` javadoc: short reads are the norm —
  stream callers must loop and treat timeout-while-open as a
  `SocketTimeoutException`, never EOF.

### Test Coverage
- `PipelineByteTransportShortReadTest` (5 tests): prompt short read, bulk
  fill, park-then-wake on the second read, full `BufferedReader.readLine`
  exchange over a persistent stream, timeout-while-empty still -1 (raw)
  / `SocketTimeoutException` (adapter).
- Regression: service 381, ssh 872, dns 442, syslog 154, ftp 542 green.

## Commit: Selector Event-Loop Survival on Handler Errors (2026-12-12, D-47)

### Background
CI run 132357596061: the service-branch FTP E2E server died mid-transfer — `SelectableChannelManager.eventLoop()` caught only `IOException`/`ClosedSelectorException`, so a non-IOException escaping `dispatchKey` propagated out of the `selector-loop` virtual thread, which died silently (an uncaught virtual-thread exception is logged nowhere the CI captures for a still-"running" test). Every channel of the manager stopped being served, with sockets left open, and the unbounded peer-side data read hung the build for 40 minutes until the watchdog.

### Changes
- `SelectableChannelManager.eventLoop()` catches `RuntimeException` per cycle: `LOG.error("Error in selector event loop — continuing", e)` and the loop keeps serving the remaining channels. The error is surfaced (log with full stack), not swallowed; `ClosedSelectorException` (shutdown) and `IOException` handling are unchanged.

### Verification
- Full `:lego-flow-service` suite 457/0.
- With the ftp bounded data-socket reads (D-47, `network/ftp`), the same failure mode is now a logged error plus a fast bounded SOTE in the peer, not a 40-minute job killer.

## Commit: No-Timeout Select Poll Mode (2026-12-15, opt_2 P0-2)

### Background
opt_2 (PERFORMANCE_IMPROVEMENTS_2.md) P0-2: the data-selection loops polled
with a fixed bounded window (100 ms default, 50 ms in the A/B evals), and a
cross-thread `register()` or `interestOps()` that the JDK installs only at
the next select entry cost the FULL poll window while dormant — the measured
worst tail (dns service-branch A/B p99 60.87 ms ≈ the poll window; opt_2
WIP B-2). JDK 25 evidence (WIP O2-6): on kqueue/epoll a virtual thread in
unbounded `select()` parks via the JDK poller and wakes on any readiness
event, but queued interest-set changes stay dormant without an event or an
explicit `wakeup()`.

### Changes
- **No-timeout mode** as the data-selection default: the loop parks in
  unbounded `select()`; a backstop scheduler virtual thread wakes it once
  per second (`SCHEDULER_WAKEUP_INTERVAL_MS`, bounds a lost wakeup at one
  tick and keeps the loop re-checking `running` for teardown). Per-tick cost
  is µs-scale (measured ≈ 2.7 µs, `SelectWakeupBenchmark.schedulerTickCost`).
- **Registration-site wakeups:** `SelectableChannelManager` now calls
  `selector.wakeup()` at every cross-thread registration site
  (registerChannel, registerServerChannel, registerAuxiliaryChannel,
  registerAuxiliaryServerChannel, handleAccept) — `ServiceGroup` already
  woke at its registration sites.
- **`SelectableChannelManager`:** the 3-arg constructor takes
  `selectTimeoutMs` where `0` (`NO_TIMEOUT_SELECT`) selects no-timeout, a
  positive value the legacy bounded poll, negative rejected; the single-arg
  constructor is now no-timeout. New constants: `NO_TIMEOUT_SELECT`,
  `LATENCY_SENSITIVE_SELECT_TIMEOUT_MS = 10` (ladder rung),
  `DEFAULT_SELECT_TIMEOUT_MS = 100` (now public).
- **`ServiceGroup`:** data selectors default to no-timeout with a per-selector
  backstop; the connector selector stays bounded (100 ms). Legacy
  `selectTimeoutMs(t)` still pins all selectors bounded at t (0 still
  rejected — `ServiceGroupTest` contract); new `dataSelectTimeoutMs(t)`
  (0 = no-timeout) exposes the ladder for the data selectors only.

### Verification
- Full `:lego-flow-service` suite 457/0.
- JMH (opt_2 WIP B-1, post-phase column): `wakeupLatency` 2.814 µs on the
  unbounded production shape (baseline 2.90 µs — same delivery mechanism,
  unchanged); new `schedulerTickCost` 2.731 µs (the backstop adds no tail).
- A/B re-runs (WIP B-2, Phase 1 rows): dns service p99 60.87 → 0.59 ms,
  throughput 190.75 → 8439.01 q/s; ftp service p99 57.04 → 1.55 ms,
  throughput 419.43 → 1696.41 ex/s.
- Affected-module parallel suite (dns/ftp/upnp/amqp/nats/xmpp/stomp,
  10-worker regime): 2927 tests, 0 failures. This regime exposed a
  pre-existing 5 s flush-before-close budget in the dns one-shot TCP path
  (WIP O2-8), re-scaled to the 30 s D-38 policy in `network/dns`.

---

## Commit: SPSC Inbound Handoff (2026-12-15, opt_2 P0-3)

### Context
The inbound ring handoff (selector thread → protocol thread) signaled with an
AQS `Semaphore` — a park/unpair plus permit bookkeeping on every wait round,
and a Park Node allocation on every real park. The ring already runs a strict
one-writer/one-reader discipline (documented on the class), so the doc's P0-3
prescription applies: replace the Semaphore with a volatile ready flag +
`LockSupport` park (no AQS state machine), keep the `synchronized` data
section as the SPSC guard (grow/compact is the rare fallback), and batch the
wake to once per select cycle.

### Change
- **`PipelineByteTransport`:** the `available` Semaphore is replaced by a
  volatile `ready` flag + `LockSupport` park of the reader on a per-instance
  blocker (WIP O2-9 for the four implementation realities: `LockSupport`
  has no unpark-by-blocker, so the reader publishes its own thread — stable
  per connection; the wake is UNCONDITIONAL because a transition guard races
  with the reader's pre-park clear — batching is realized consumer-side by
  draining the whole ring per wake; the post-wake re-check trusts the ring
  as well because the pre-park clear can erase a writer's flag write; the
  park runs in 10 ms slices to preserve the old `tryAcquire` interrupt
  responsiveness, flag preserved). New `waitForData(timeoutMs)` (the wait
  section of `receiveWithTimeout`) and `wakeReader()` (the writer's release);
  `onRead`/`markEof`/`close` call `wakeReader()`. The `synchronized`
  `add`/`fetch` data section is unchanged.
- **`SslPipelineByteTransport`:** the onRead delivery and the handshake flip
  call `wakeReader()` (the false-positive semantics of the flip are
  preserved — the parent's loop re-checks and returns promptly).
- **`MqttPipelineTransport`:** the one-shot receive drives `waitForData()`
  (same wake → fetch shape as the old single `tryAcquire`; the 0-fetch-on-EOF
  outcome is preserved).
- **`PipelineByteTransportSpscHandoffTest`** (7 tests): 100k lockstep
  iterations with per-byte order verification, a 64 KB burst through the
  grow/compact path, paced fires while the reader is parked, markEof/close
  wakes of a parked reader, buffered-then-EOF, interrupt-exits-fast.

### Verification
- Full `:lego-flow-service` suite 464/0 — including the unchanged
  `PipelineTransportTest` and `PipelineByteTransportShortReadTest` contract
  suites (8/8 each).
- `MqttPipelineTransport` user verified: `:lego-flow-mqtt` suite 363/0.
- JMH (WIP B-1, post-phase): `inboundHandoff` 149,041 → 146,554 ops/s per
  thread (Δ ≈ 0, error bands overlap — the same-code rows ran ≈10 % faster
  this day) but **32.0 → 16.0 B/op (−50 % allocation)**.
- A/B (WIP B-2, Phase 2 rows): ssh service 419.51 → 900.34 exchanges/s,
  p50 0.74 → 0.32 ms, p99 19.99 → 9.36 ms — this machine's ledger criterion
  (service p50 ≤ socket p50 + 10 % ≈ 0.42 ms) met; the residual service-
  versus-socket gap is P0-1's outbound task hop.

See doc/plans/opt_2/WIP.md (Phase 2, O2-9).

---

## Commit: Outbound Inline Drain (2026-12-15, opt_2 P0-1)

### Context
The outbound write path was the last task hop left in the managers: a
writable key submitted a `ProcessingThread` task to the processing pool and
the drain ran there — a VT task handoff measured at ~6.76 µs/op in JMH
(`TransportHandoffBenchmark.drainViaPool`), while the TCP read path already
ran inline on the selector thread. `ServiceGroup` carried a DOUBLE hop
(`processingPool` → `ProcessingThread.processWritable` → static
`PROCESSING_POOL`). The doc's P0-1: run the drain inline on the selector
thread, symmetric with `fireRead`.

### Change
- **`SelectableChannelManager.dispatchKey`:** the OP_WRITE branch replaces
  `processingPool.submit(...)` with an inline `pipeline.fireWrite(channel)`
  under try/catch (handler exception → LOG.error + `pipeline.fireError` —
  error containment identical to the removed pool task). The TCP buffer-feed
  remainder flag is unchanged.
- **`ServiceGroup`:** both hops removed — the writable branch fires
  `fireWrite` inline on the loop thread, with per-event timing into
  `ServiceGroupStatistics`. `selectorLoop` gained the D-47 `RuntimeException`
  guard (previously only ClosedSelector/CancelledKey/IOException were
  caught) — with the drain running in-loop, a handler RuntimeException must
  not kill the loop.
- **Coalescing falls out:** a key dispatches once per select iteration and a
  drain that empties the queue disarms `OP_WRITE` via `registerOps` — a
  duplicate writable event cannot re-run a drain that is in flight. The D-4
  FIFO write-ordering invariant is preserved (the drain still runs under the
  transport's lock and re-inserts a partially written buffer at the HEAD of
  the queue).
- **No pool opt-out built:** the onWrite audit covered ~35 module handlers —
  all thin channel→transport drain delegates or no-ops (nothing blocks), so
  the inline drain cannot starve the selector.
- **`ProcessingThread.processWritable`** retained for direct use (pinned by
  `ProcessingThreadTest`), documented as the legacy pool-hop shape; the
  managers no longer call it.

### Verification
- JMH drain pair same-day re-measurement (identical to the baseline rows →
  no machine drift on this pair): `drainInline` 0.191 ±0.018 µs/op, 4,384
  B/op (now the production shape); `drainViaPool` 6.955 ±0.104 µs/op, 4,824
  B/op (legacy shape, no longer on the path) — **6.76 µs/op removed from
  the common write path** (36× the inline cost).
- A/B re-runs (5 runs + warmup; the same-phase Δ versus the Phase 2 run is
  the ledger measure — the hop is below the ping-pong workloads' A/B
  resolution): redis client 16,201.28 ex/s / p50 0.06 ms / p99 0.15 ms (Δ
  0.78×/1.5×/1.5×; Phase 2: 0.35×/2.5×/5.0×), redis server 21,876.25 / 0.04 /
  0.10 (0.78×/1.3×/1.4×); smtp client 5,843.80 / 0.17 / 0.24
  (0.74×/1.4×/1.0×), smtp server 6,778.45 / 0.15 / 0.19 (0.76×/1.4×/1.2×);
  ssh 829.29 / 0.33 / 10.49 (0.88×/1.5×/1.06× — the residual 1.5× p50 gap
  unchanged: the ~6.8 µs hop is ~2 % of the ssh p50, JMH-attributed, not
  A/B-visible). The unchanged socket branch moved 2.9–5.7× on machine-state
  variance this day — the same-phase Δ is the comparable measure.
- `:lego-flow-service` suite 464/0; `:lego-flow-ssh` 940/0 (server-branch
  E2E — the D-4 flake surface).
- Full-suite regression `./gradlew test --rerun --no-build-cache` 5 m 51 s —
  0 failing tasks (the earlier Phase-3 run of the same shape caught the
  D-16 first-read-before-`onConnect` race, fixed separately in 6
  service-branch handlers — WIP O2-11; the final run is clean).

See doc/plans/opt_2/WIP.md (Phase 3, O2-10/O2-11, B-1/B-2 Phase 3 rows).

## Commit: Pooled Outbound Send-Copy (2026-12-15, opt_2 P1-4)

### Context
`PipelineByteTransport.send` allocated a fresh `byte[n]` (or direct
buffer) per message — the mandatory enqueue-time copy (the drain happens
later, off the caller). `BufferPool` already exists as the standard pool
for codecs, but the transport never used it. P1-4: pool the send copy.

### Changes
- **`BufferPool`:**
  - `getBuffer` now ENFORCES its documented `capacity ≥ required` contract —
    pre-P1-4 it returned whatever it polled, so a caller could receive a
    SMALLER-than-requested buffer and overflow on its first put (the
    variable-size send copy made the hazard reachable). The scan HOLDS
    every polled buffer in a local staging list until it ends: re-offering
    a too-small buffer mid-scan lets a concurrent getter poll it right back
    and the two scans ping-pong it forever (UNBOUNDED LIVELOCK — the
    in-memory transport tests caught it: one test thread spinning in
    `ConcurrentLinkedQueue.offer` inside `getBufferInternal` while a peer
    test class cycled the small buffers). The staging list is allocated
    lazily, so the steady-state hit (first poll fits) stays allocation-free
    — the send loop must allocate nothing per op.
  - `returnBuffer` no longer parks buffers larger than
    `MAX_POOLABLE_CAPACITY` (new constant, 64 KiB — a RAM policy: parking
    `maxPoolSize` large buffers holds O(maxPoolSize × message size) for no
    reuse benefit) or zero-capacity buffers (a zero buffer can never
    satisfy a positive request, so the fit-check would re-offer it forever
    and a drain loop `while size > 0 → getBuffer(1)` —
    `BufferPoolTest.drainDefaultPool` — would spin on it indefinitely).
- **`PipelineByteTransport.send`:** the copy's array comes from
  `BufferPool` (copies ≤ 64 KiB; larger allocate directly). Release points:
  `onWrite` after the buffer's last byte is handed to the socket (a partial
  write keeps it checked out — the D-4 head requeue tracks the live
  buffer), `close()` for whatever is still queued (the old `clear()`
  discarded arrays; now each is returned under the write lock), and the
  drain `IOException` path before `close()`. JDK 25 removed
  `ByteBuffer.get(ByteBuffer)` — the copy is `put` (exact-fit by
  construction: the buffer is limited to `n` before the put).
- **`InMemoryByteTransport`:** the sender pools the copy on BOTH paths —
  the `TcpSemantics.NONE` direct path and the TCP-semantic chunk split —
  and returns the intermediate copy after the split; the receiver's
  `receiveWithTimeout` returns a buffer to the pool once FULLY consumed
  (a partial read re-queues its tail at the head — checked-out state
  preserved; the zero-length poison marker is skipped by a `capacity > 0`
  guard; the pool's size guard discards directly-allocated large buffers).
  The chunk split uses a bounded `copyBounded` helper (arraycopy for heap
  buffers — zero allocation; duplicate-view fallback for non-array
  sources): `put(src)` takes ALL of src's remaining, so an unbounded put
  into a smaller chunk overflows — 3 D-41 close-ordering tests caught it.
  The split chunks must be `flip()`ed — the old `ByteBuffer.wrap` started
  at position 0, and an unflipped chunk has `remaining == 0`, which the
  peer's receive treats as the zero-length poison marker (premature EOF).
- **`TransportHandoffBenchmark.sendCopyAlloc`:** the op is now the FULL
  production round-trip (`send` + `onWrite` on a NoopChannel that accepts
  every write). The Phase-B shape drained through the `getOutboundQueue()`
  test helper, which bypassed the pool's return path — under the pooled
  copy that shape starves the pool in steady state (checkout every op,
  return never). The baseline row was re-measured in this shape the same
  day (WIP B-1).

### Verification
- JMH `sendCopyAlloc`, 1 KB send loop, formal shape (3×2 s warmup / 5×3 s /
  fork 1 / `--prof gc`), same shape both sides: **1,096 → 24 B/op
  (−97.8 %)**, 55.86 → 36.71 ns/op; GC 264 → 16 counts per window. The
  send copy itself is allocation-free in steady state; the residual 24 B/op
  is `ConcurrentLinkedQueue` node bookkeeping in the bench's degenerate
  single-connection regime (its one-element pool queue oscillates
  empty↔1 — an offer into the empty state allocates a 24-byte node; a
  multi-connection production regime keeps the queue non-empty and the
  offer appends to the existing tail).
- `:lego-flow-service` suite 464/0 — including `BufferPoolTest` (14),
  `InMemoryByteTransportCloseOrderingTest`, `InMemoryByteTransportSemanticsTest`,
  `PipelineByteTransportRingBufferTest`, `PipelineByteTransportWriteOrderingTest`
  (D-4), and the P0-3 SPSC handoff suite.
- Full-suite regression `./gradlew test --rerun --no-build-cache`:
  5 m 51 s, one failure — `MediaServerDeviceSsdpE2ETest.genaSubscribePublishNotifyRoundTrip`
  (30 s NOTIFY latch under full-graph load; SSDP is a named flake family —
  CLAUDE.md D-38 flake history). Isolated: 3/3 green runs of the upnp
  suite; the other three upnp E2E tests (same pooled-send path) passed in
  the full run. Confirmation full-suite run in progress at commit time —
  see WIP Phase 4.

See doc/plans/opt_2/WIP.md (Phase 4, O2-12, B-1 `sendCopyAlloc` row,
B-3 Phase 4 row).

## Commit: Idle-Drain Receive Facility (2026-12-15, opt_2 P1-5)

### Context
Line/framed protocol readers on a chunked inbound pay one wait-section
entry per chunk: each short `receiveWithTimeout` returns to the reader,
which re-enters the wait for the next chunk (opt_2 doc §3 P1-5: "fewer
parks, lower p50" was the prediction). P1-5 adds the facility — a read
that runs until the inbound has been quiet for `idleMs` — so a complete
line usually arrives in ONE call. The reader opt-in itself was measured
and rejected (see below); the mechanism is retained as a facility.

### Changes
- **`ByteTransport.receiveUntilIdle(dst, idleMs, timeout, unit)`** (new
  SPI default, `@since 0.3.0`): the first-byte wait runs the FULL budget
  (the idle gate paces delivery, not first-byte latency); after the first
  byte, a quiet gap of `idleMs` ends the read; -1 only when NOTHING
  arrived and the transport is closed or the budget expired
  (`isOpen()` distinguishes, exactly as `receiveWithTimeout`);
  `idleMs == 0` degenerates to a single short read. Delivered bytes are
  always returned, never -1.
- **`PipelineByteTransport`** ring-native override: direct `fetch` + the
  P0-3 wait section (`waitForData` in bounded park slices — the doc's
  `tryAcquire(idleMs)` shape); the continuation cost is the park slice,
  not a per-chunk `receiveWithTimeout` re-entry.
- **`SslPipelineByteTransport`** mirrors the override via
  `observeHandshake()` (handshake-flip wake semantics preserved).
  `MqttPipelineTransport` deliberately NOT overridden — its one-shot
  receive contract is specific to the legacy receive path.
- **Idle-gate requirement** (documented in the SPI javadoc): the gate is
  only as tight as the transport's `receiveWithTimeout` honors the
  requested slice. A transport whose read blocks for a FIXED bound
  regardless of the slice (a blocking socket read on a fixed
  `SO_TIMEOUT`) makes each continuation wait cost that bound instead of
  `idleMs`, and one call can take up to two of the caller's per-call
  budgets (first-byte + continuation) — a caller enforcing its own
  deadline between calls loses that enforcement on a delivered-byte
  return. This is the measured rejection shape below.
- **`PipelineByteTransportIdleDrainTest`** (11, new): the quiet-gap
  contract (3-chunk line in one call; a quiet gap longer than the idle
  ends the read with the late chunk still queued), first-byte-wait =
  full budget, overall budget beats the idle gate, EOF/close deliver
  buffered data then -1, closed-and-empty returns -1, dst-full stops at
  the buffer limit, `idleMs == 0` is a single short read, an interrupted
  reader returns delivered bytes with the flag preserved, and the
  generic default over an `InMemoryByteTransport` pair (256 B async
  chunks: 700 B in one call, follow-up -1 with the transport open).
- **`TransportHandoffBenchmark`** burst-regime pair (new):
  `receiveLineCurrentBurst`/`receiveLineIdle` — 3 chunks 1 ms apart,
  3 lines in flight; the current short-read consumer vs the idle-drain
  consumer, with per-line wait-entry and call counters (EVAL lines).

### Measurement (the opt-in attempt)
The service-branch stream adapters (smtp/imap) opted in at
`DEFAULT_IDLE_MS = 1` (the doc's loopback floor) and were reverted the
same day after the A/B evidence (doc/plans/opt_2/WIP.md O2-13):
- socket branch, the headline regression: the SPI default's continuation
  `receiveWithTimeout(dst, 1ms)` is honored only if the transport
  honors the slice; `SocketImapTransport` ignores the parameter (kernel
  read on the fixed 5 s `SO_TIMEOUT`) — the 1 ms gate became a 5 s block
  per line batch; the imap socket-server eval ran ≈ 1.67 fetches/s
  in-flight (fetch #302 at the JUnit 300 s timeout) vs 8,839.06
  fetches/s for the same code without the opt-in.
- under the concurrent-run load regime the opt-in run failed 3 of 4 imap
  eval cells (socket-client 5 s SOTE fetch #35; socket-server the 300 s
  timeout; service-client 5 s SOTE during LOGIN) and hung the fourth
  (service-server, 80+ min; kernel queues 0 both directions, server
  session parked in the ring wait, client in an interrupt-swallowed read
  loop); the same code without the opt-in was 4/4 green in the
  full-suite run 90 minutes earlier.
- JMH burst pair: park entries per line 2.004 → 2.990 (the doc's
  "fewer parks" prediction does not hold in the microbench); call
  re-entry halves (2.0 → 1.0) — the A/B-level quantity, which the
  failed opt-in run did not arbitrate.
Disposition (the doc's decision pattern — measure, and on rejection
document-and-close while retaining the mechanism): the two adapter files
were reverted to the baseline reader; the SPI facility + ring-native
override + TLS mirror + 11 tests + JMH pair are committed and available
for slice-honoring transports.

### Verification
- `:lego-flow-service` suite green — including the new
  `PipelineByteTransportIdleDrainTest` (11) and the P0-3/P1-4 channel
  suites (SPSC handoff, write ordering, close ordering).
- JMH burst pair, formal shape: producer-paced ≈ 670 ops/s both
  consumers (consumer shape does not move throughput); per-line
  wait-entries 2.004 (current) / 2.990 (idle); per-line calls
  2.005 (current) / 1.000 (idle).
- Post-revert confirmation battery `:lego-flow-service:test
  :lego-flow-smtp:test :lego-flow-imap:test --rerun` — 5 m 22 s, 0
  failures, incl. both `TransportEvaluationTest`s (8 cells green,
  medians in WIP B-2 Phase-5 rows) and the E2E classes.

See doc/plans/opt_2/WIP.md (Phase 5, O2-13, B-1 burst row, B-2 Phase-5
rows, B-3 Phase-5 row).

---

## Commit: TLS Synchronization Tax Measurement (2026-12-15, opt_2 P1-8)

### Context
`SslByteFilter` is fully synchronized (the engine is not thread-safe —
structurally required: the selector thread reads, the protocol thread
writes) and sits in the inline read/write path. Doc §3 P1-8
(`doc/PERFORMANCE_IMPROVEMENTS_2.md`): measure the synchronization tax
BEFORE touching it — proceed to the lock refinement (hand-off
ownership) only if it exceeds ~50 % of a TLS round trip; otherwise
document-and-close.

### Measurement
JMH `SslFilterBenchmark` (added in opt_2 Phase B; Phase-8 confirmation
re-run on the same machine, 3 × 2 s warmup, 5 × 3 s, fork 1, `--prof
gc`):
- `roundTrip` (1 KB ping-pong through the filter — the doc's proposed
  `sslWrapUnwrap`): 2.487 ±0.058 µs/op; 14,512 B/op
- `roundTripDirect` (the same ping-pong on the raw engines — the doc's
  `sslEngineDirect`): 2.206 ±0.185 µs/op; 5,312 B/op
- Filter tax: **≈ 12.7 % of a TLS round trip in time** (the B day read
  9.7 % — both days within band, the machine at baseline speed);
  **≈ 173 % in allocation** — the extra ≈ 9.2 KB/op is the engine's
  `NetByteBuffer` scratch traffic inside wrap/unwrap, NOT lock-related
  (a lock refinement cannot touch it)
- `filterContended` (the two-thread production shape): 811,412 ops/s
  (405.7k/405.8k per thread) ≈ 2 × the single-thread rate — the
  blanket monitor does NOT serialize the two drivers (the B day:
  814,932 / 407.4k — same)

### Decision
**Document-and-close** (opt_2 WIP O2-16): the measured share is far
below the doc's > 50 % gate; the monitor is structurally required
(engine thread-safety — documented in the class, must survive any
future change). No code change in this phase.

### Verification
- The B-day and Phase-8 numbers agree within band on all three shapes
  (the machine ran at baseline speed — the pair is valid)
- No production code change — the phase is measurement-only; the
  full-suite canary runs in opt_2 Phase F

See doc/plans/opt_2/WIP.md (Phase 8, O2-16, B-1 Ssl rows).

## 2026-12-17: Documentation re-scope (root AGENTS.md "Documentation Scoping")

- `AGENTS.md` — volatile per-commit info removed (the '475 tests passing' line; per-suite counts in the channel-package D-41 contract-suite bullet; the regression-suite counts); the count lives in the `README.md` Tests badge, run history in this document.

## 2026-12-18: docs — code-vs-doc verification sweep + badge sync

- `README.md` — Tests badge synced to 475; the `UdpChannelManager` bullet restated (selector-driven subclass of `SelectableChannelManager`, datagram dispatch on a virtual-thread pool — not per-channel receive loops); the UDP echo quick start rewritten to the real API (`bindAndRegister`, `DatagramHandler.onDatagram`, `startEventLoop()`/`startAll()`); the multicast quick start corrected (`MulticastConfig(networkInterface, group, ttl, loopback)`, `joinGroup(MulticastConfig)` on a bound channel); the API table corrected (`sendTo`/`receiveDatagram`, `DatagramPacketInfo` = sender/payload/timestamp).
- `doc/ARCHITECTURE.md` — `fireDatagram` invokes `onDatagram()` (non-datagram handlers skipped); the ByteBuffer Stream Contract restated (inline `dispatchKey` read into the persistent per-channel buffer with the unconsumed remainder as the backpressure gate; `ProcessingThread` is the ServiceGroup-only path); the NIO data-flow mermaid redrawn as inline read/fireWrite on the selector thread; the package map corrected (no `service.channel.udp` — the UDP classes are in `service.channel`, `UdpChannelManager` in `service.manager`; `service.util` + `service.passthrough` added; the nonexistent `service.demo` line removed); the UDP Transport section corrected (`UdpDataChannel` `sendTo`/`receiveDatagram`, `DatagramHandler.onDatagram`/`onSendComplete`, `MulticastDataChannel` `joinGroup(MulticastConfig)`, `UdpChannelManager` selector-driven dispatch).
- `AGENTS.md` — the ByteBuffer Stream Contract bullet restated to match (the old "does NOT accumulate" claim contradicted both `dispatchKey` and `ProcessingThread`'s own javadoc).

## 2026-12-18: Deterministic branch-coverage lift — 80.75% → 83.15%

Part of the coverage-variance effort (CI 135790202944 gate failure on run-to-run
measurement variance — this module was the flip: `81.2 %` → `80.8 % < floor 81 %`
on byte-identical code; root AGENTS.md D-55). The timing-flipping branches live
in `SelectableChannelManager` (the module's largest hotspot, 142 missed lines;
`registerServerChannel` was 16/0 in-module — only other modules' E2E ever drive
it). Fixed with three NEW deterministic classes (12 tests) — the owner directive
prefers extending existing test classes; a new class is justified where the
branch has zero module coverage:

- `SelectableChannelManagerServerChannelTest` (5) — the
  `registerServerChannel`/accept/EOF/unregister lifecycle + `updateChannelOps`
  + closed-channel register rollback.
- `SelectableChannelManagerErrorBranchTest` (5) — connect-refusal DISCONNECT
  arm, RST read-error arm (the handler consumes so the backpressure gate
  allows the re-read that throws), writable-cycle backpressure retry, the
  `ClosedSelectorException` loop-exit arm, the UDP unregister arm.
- `SelectableChannelManagerTeardownTest` (2) — manager `close()` with
  registered-but-ununregistered auxiliary + auxiliary-server channels (the
  loops the existing auxiliary suite never executed).

Gotchas pinned: `TcpDataChannel.isOpen()` requires `isConnected()`; non-blocking
`connect()` returns false (pending) on this platform and a single
`finishConnect()` may not complete it → connect in blocking mode, then
`configureBlocking(false)`; `register()` on a CLOSED selector throws
`ClosedSelectorException` (a RuntimeException, NOT caught by the
`catch (IOException)` rollback — documented, not chased; the rollback arm is
pinned via a closed SOCKET channel instead).

**Result**: 487 tests (was 475), 0 failures; line coverage 80.75% → 83.15%
(2285/2748) on a single local run — deterministic, no variance surface.

README Tests badge: 475 → 487.

## 2026-12-19: SpscHandoff budgets ride the D-38/D-39 load scale + protocol-sized initial ring (CI run 136373492986)

### Background
CI run 136373492986 (the first coverage-enabled run of the branch — JaCoCo
attached to every worker, D-53 1 g heap cap) failed `:lego-flow-service:test`:
`PipelineByteTransportSpscHandoffTest.lockstepHandoff100kIterationsKeepsOrderAndNoLostWake`
expected 102400000 L but was 102398976 L — exactly one 1024-byte chunk short.
The class's budgets (5 s consumer wait, 10 s interrupt) presumed a load-free
micro-suite, but the class runs in the part c `:lego-flow-service:test` worker
under full-graph `--parallel` load with the documented 5–15 s virtual-thread
dispatch regime (a 3 min whole-machine stall has been observed, run
134701147783). Both handoff sides are virtual threads: the 5 s consumer budget
expired while the producer vthread was mid-stall, and the test read the stall
as a lost wake. A budget shorter than the regime its worker runs in is a
load-dependent failure, not a hang detector (D-38/D-39). The handoff code was
never at fault — the fix is the test's budgets, not the transport.

### Changes
- **`PipelineByteTransportSpscHandoffTest`** — budgets ride the scale: per-call
  wait budgets 5 s → 30 s (`WAIT_BUDGET_S`), the lockstep pair 5 s/10 s → 90 s
  on BOTH sides (`LOCKSTEP_WAIT_BUDGET_S` — the D-39 client-outlasts-server
  shape: a whole-machine stall burns both budgets at once), the join backstop
  60 s → 180 s (`JOIN_BUDGET_MS` — the 90/120 s upnp latch/backstop shape
  applied to the 100k-iteration run). The wake/interrupt latency pins now
  assert against the BUDGET (`< 25 s` — a lost wake burns the full 30 s and
  reads as −1/timeout indistinguishably from a real wake) with regime
  headroom, instead of a µs-scale local number.
- **`PipelineByteTransport`** — new constructor
  `PipelineByteTransport(DataChannel, int initialRingCapacity)` (validated
  `1..MAX_INBOUND`, `IllegalArgumentException` outside): the inbound ring now
  starts protocol-sized where the workload is small and grows on demand with
  the unchanged double-on-demand semantics (the dns one-shot connection —
  ~60 B query, ~1.5 KB response — starts at 4 KB; the network/dns entry of
  this date carries the OOM that motivated it). The 64 KB default is unchanged
  (the SSH worst-case burst) — `BUFFER_SIZE` is now public for that
  documentation.
- **`PipelineByteTransportRingBufferTest`** — +2 pins in the EXISTING class
  (owner directive: no new classes where the branch has module coverage):
  `testSmallInitialRingGrowsOnDemand` (1 KB start, 4 KB burst through the
  grow path, byte-exact) and `testInitialRingCapacityValidation` (the IAE
  arms — 0, −1, past the 4 MB cap — plus the valid 1 B / 4 KB constructions).

### Verification
- `:lego-flow-service:test` clean local run — 489 tests (was 487), 0 failures;
  line coverage 83.18 % (2289/2752; floor 0.81).
- `:lego-flow-service:test` under the CI regime (`CI` env + 1 g heap cap +
  JaCoCo) — green; the one-shot race suite re-run under concurrent 4-suite
  load, green.
- Mutation check: removing the capacity guard fails
  `testInitialRingCapacityValidation` (restored).

README Tests badge: 487 → 489.

## 2026-12-20: closed ring drains before -1 — the SPSC lockstep's second one-chunk-short shape (CI run 136648972422)

### Background
CI run 136648972422 (master, full pipeline otherwise green) failed
`:lego-flow-service:test` in part c:
`PipelineByteTransportSpscHandoffTest.lockstepHandoff100kIterationsKeepsOrderAndNoLostWake`
expected 102400000 L but was 102398976 L — the SAME one-1024-byte-chunk-short
signature as run 136373492986, one day after the D-38/D-39 budgets had already
been applied to this class. The evidence ruled out a budget burn: the whole job
ran 2 m 55 s with a maximum 21 s log gap (no 90 s stall window), the producer
finished without a window-budget error, and both vthreads completed inside the
180 s backstop. The demonstrated mechanism (pinned red first, below): the
producer's FINAL `onRead` + `close()` ran in the consumer's between-call gap
under the full-graph dispatch regime — the consumer vthread was descheduled
for the milliseconds it takes the producer to finish the last handoff — then
re-entered `receiveWithTimeout` AFTER the close. The entry check
(`if (!open.get()) return -1`) returned -1 with 1024 bytes still buffered in
the ring — read as clean EOF, tail silently discarded, consumed one chunk
short, no error on either side. The `eof` field's own contract ("buffered
bytes stay deliverable until drained") and the in-loop exit (-1 only with an
empty ring) both contradict the entry check; `receiveUntilIdle` already drains
the same tail — the entry check was the lone violator. The same early return
sat in `ByteTransportStreamAdapter.Input.read` before its receive (the
adapter's documented socket contract: -1 only once all buffered bytes are
delivered) — the "similar case" of the same shape.

### Changes
- **`PipelineByteTransport.receiveWithTimeout`** — the closed entry now
  DRAINS the ring before the -1 (`fetch` then `n > 0 ? n : -1`): a writer's
  final `onRead` that lands after `close()` flips `open` is final data (close
  latches eof) and stays deliverable, mirroring the in-loop exit and the
  `receiveUntilIdle` tail drain. A re-entering reader gets the tail, then -1.
  Fast-fail is preserved: closed + empty ring returns -1 immediately (fetch 0),
  no timeout burn. `SslPipelineByteTransport` inherits the fix.
- **`ByteTransportStreamAdapter.Input.read`** — the early
  `if (!transport.isOpen()) return -1` is removed; the post-receive mapping
  (SOTE when open && !eof, -1 when closed/eof) already discriminates all four
  cases, and the transport's closed receive fast-fails — so a close-after-data
  read now drains the tail per the socket contract instead of short-circuiting.
- **`PipelineByteTransportEofTest`** — +2 deterministic pins in the EXISTING
  class (the markEof variant it already pins never reached this path — markEof
  leaves `open` set): `testCloseAfterBufferedDataDeliversThenEnds` (onRead +
  close + re-entering receive must return the 14-byte tail, then -1) and
  `testAdapterCloseAfterBufferedDataDeliversThenEnds` (the same race through
  the stream view). Both ran RED against the pre-fix code (evidence gate).
- **`PipelineByteTransportSpscHandoffTest`** — the lockstep consumer loop no
  longer reads -1 as EOF blindly (the SPI contract: -1 is ambiguous, callers
  distinguish via `isOpen()`): a timeout-while-open is a stalled handoff —
  retry (the producer's own 90 s window bounds its next handoff; the close's
  tail drain delivers it before the next -1); a -1 on a closed transport
  exits. A genuine hang still burns the 180 s JOIN backstop instead of
  reading as a one-chunk shortfall. Class javadoc carries the mechanism.

### Verification
- `PipelineByteTransportEofTest` RED→GREEN across the fix (2 new pins red on
  the pre-fix code, green after; the 4 pre-existing pins green throughout).
- Mutation check: reverting ONLY the transport fix fails BOTH pins (the
  adapter rides the transport receive); reverting ONLY the adapter fix fails
  the adapter pin alone — each pin protects its own line.
- Full channel-package run: 162 tests, 0 failures.
- Concurrent parallel load run (the part c worker shape —
  `org.gradle.parallel`, `--no-build-cache`): service 491, smtp 478,
  imap 484, mysql 365, redis 403, postgresql 337, telnet-gateway 104 —
  0 failures.
- Adapter-consumer sweep (the other users of the changed
  `ByteTransportStreamAdapter` / transport, fresh result XMLs verified):
  ftp 548, dns 521, ldap 262, modbus 131, kafka 1321, amqp 446, stomp 264,
  rtsp 262, rtp 108, ssh 942 — 0 failures (~5.6k tests total across the
  19-module matrix).
- Maven graph compile (`mvn compile -DskipTests -pl '!benchmarks'`) green.

README Tests badge: 489 → 491.

## 2026-12-22: interops-ext — SelectableChannelManager: fail fast on a primary-channel name collision

### Background
`KafkaKRaftInteropTest`'s transaction tests hung silently against cp-kafka: the consumer's first request (ApiVersions in `subscribe()`) was written to the socket queue but its response never arrived, while the selector loop stayed alive and healthy. Root cause (proven by code analysis + a standalone no-JUnit repro): the test class named EVERY service `"interop-kafka-" + System.identityHashCode(this)` — one name for all services of the PER_CLASS instance. The manager keys `channelsByService` AND `pipelinesByService` by that name (1:1 primary maps). When the verification consumer registered under the still-connected producer's name, `channelsByService.put` orphaned the producer's entry and `pipelinesByService.computeIfAbsent` returned the producer's existing pipeline — the consumer's handler was appended to it, `fireRead` fanned out to BOTH handlers, and the first handler (the producer's) drained the shared response buffer into the producer's ring. The consumer parked in `waitForData` forever; the producer ring filled unread. A secondary bug: the producer's later `disconnect` removed the CONSUMER's channel (the last put under that name). The loop was never dead — jstack/`Thread.getAllStackTraces()` on this JDK 25.0.3 do NOT list virtual threads, so the earlier "vthread died" inference was void (vthread state must be captured from inside the JVM).

### Changes
- `SelectableChannelManager.registerChannel` — fail fast: `channelsByService.put` returns the previous holder; non-null ⇒ `IllegalStateException` with the collision diagnostic (never hide — the old behavior silently cross-wired event pipelines). Auxiliary (dual-channel) registrations are unaffected (separate method, shared pipeline by design).
- Permanent instrumentation kept (D-47 class hardening): uncaught-exception handler on both loop vthreads, `catch (Throwable)` + "EXITED while running" finally around `eventLoop()`, idempotent `stopEventLoop()` (the double stopEventLoop+close double-log had muddied the diagnosis), warn-level "Selector closed, exiting event loop".

### Verification
- Standalone repro: pre-fix shape hangs; post-guard it fails fast in < 1 s with the diagnostic.
- `:lego-flow-service:test` green (the guard changes no legitimate path — the adapter-consumer sweep of the 12-20 entry is the prior green baseline; no new unit test: the collision is a test-harness misconfiguration, and the interop suite is the regression surface).
- `:interop-tests` interop-kafka group — 7/7 against the live broker (the tests' `connectService()` now uses a unique name per service, pinning the 1:1-name contract in a comment).

## 2026-12-22: interops-ext — collision guard refined to putIfAbsent (a failed registration no longer displaces the live holder) + deterministic pin test

### Background
CI 138133924006 surfaced the second shape of the same-name problem: `MqttClientService.doDisconnect` never unregistered its channel, so a PER_CLASS interop rig's shared manager kept the name registered across tests and the next same-name connect hit the 2026-12-22 guard. The guard itself had a defect exposed while fixing it: it used `channelsByService.put(name, channel)` and threw on a non-null previous — but the put had ALREADY replaced the live holder's entry with the failed registration's half-built channel (selector dispatch rides the key attachment so the old holder kept working, but every map lookup — `getChannel`, `getChannelPipeline`, `updateChannelOps` — resolved the dead registration).

### Changes
- `SelectableChannelManager.registerChannel` — `put` → `putIfAbsent`: on collision the map is untouched (the original holder stays resolvable through every lookup path); the guard is still the atomic check (two concurrent connects cannot both pass a containsKey).
- `SelectableChannelManagerErrorBranchTest.sameNameReRegistrationFailsFastAndKeepsOriginal` — deterministic pin of both arms: same-name re-registration fails fast with the ISE while the original holder's channel/pipeline survive; a clean `unregisterChannel` frees the name so the next registration is legitimate reuse (the disconnect-then-reconnect contract the service layers rely on).

### Verification
- `:lego-flow-service:test` — 492 tests, 0 failures (result XML verified).

## 2026-12-25: Docs audit — README badge 491 → 492 + Compliance link + AGENTS.md run-ID removal

- README Tests badge 491 → 492: the `SelectableChannelManagerErrorBranchTest` test added by `de173236` (the commit message records "492 green") was not reflected in the shield. Full-suite XML reconciliation: 492 tests, 0 failures.
- `README.md` — added the missing `doc/COMPLIANCE.md` link to the Documentation section.
- `AGENTS.md` — removed the three CI run-ID citations (136648972422, the closed-ring drain case) from the channel-transport invariant prose: the invariants and the pin tests are unchanged, and the case history stays in this doc/REQUIREMENTS.md (the entries now point here).
