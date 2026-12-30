# service — Module-Specific Notes

> **Project-wide conventions**: See [root AGENTS.md](../AGENTS.md) for requirements documentation, architecture practices, git commit rules, coding conventions, testing practices, JDK 25 features, and dual API design.
>
> This file only covers module-specific details not covered by the root guide.


## Module Overview

The **service** module builds on the blocks framework to provide service-oriented lifecycle management, scoped contexts, user/role-based access control, and dual API support (sync/async, procedural/functional).

## Key Interfaces

### Service<I,O>
Extends `DataProcessor<I,O>` with connection lifecycle, descriptor, dependencies, priority. Default `async()` method returns `AsyncService<I,O>` wrapper.

### AsyncService<I,O>
Lightweight async wrapper returning `CompletableFuture<T>`. Delegates to sync implementation on virtual threads via `Executors.newVirtualThreadPerTaskExecutor()`. This sync-primary design is deliberate: the NIO layer (`SelectableChannelManager`) is inherently async, but JDK 25 virtual threads make blocking calls near-zero-cost, so sync APIs give simpler code without throughput penalty. See `doc/ARCHITECTURE.md` § "Wrapper Pattern (Async)" for the full rationale.

### ServiceContext
Extends `Context` with scoped sub-elements (Site/Application/Session/Request), user identity, role-based access control.

### ServicesManager
Manages service lifecycle with dependency-aware start/stop ordering and priority-based parallel startup.

### ServiceGroup
Multi-selector I/O event loop. Distributes channels across N+1 selectors (1 connector + N data selectors) with round-robin assignment. Each selector runs in its own virtual thread. Statistics tracked per-selector via `ServiceGroupStatistics`. Built via `ServiceGroup.builder("name").dataSelectorCount(2).build()`.

## Dual API Convention

- **Procedural sync**: `service.consume(ctx, data)`, `service.connect(ctx)`
- **Procedural async**: `asyncService.consume(ctx, data)` returns `CompletableFuture<Void>`
- **Functional sync**: `ServicePipeline.map().filter().process()`, `ServiceBuilder.of().onConvertToOutput().build()`
- **Functional async**: `AsyncServicePipeline.process()` returns `CompletableFuture<List<T>>`

## ByteBuffer Stream Contract

The service module defines a clear contract between the transport layer and protocol codecs:

- The transport hands chunks to the pipeline and carries only the handler's unconsumed remainder: `SelectableChannelManager.dispatchKey()` reads INLINE on the selector thread into the persistent per-channel buffer and flushes the previous cycle's remainder first (the backpressure gate); `ProcessingThread.processReadable()` (the ServiceGroup-only path) does the same with its per-instance buffer.
- Codecs in the pipeline (`Http2FrameCodec`, `RtspCodec`, `SipCodec`, `LdapCodec`, etc.) maintain internal `ByteBuffer` accumulators. They combine each incoming chunk with buffered partial data, extract complete protocol units, and save the remainder.
- Partial data in a single read is normal, not an error.

This contract is documented in the Javadoc of `ProcessingThread` (class-level) and `SelectableChannelManager.dispatchKey()`.

## Channel Transports (`channel` package)

Protocol cores plug into the service layer through `ByteTransport`:

- `PipelineByteTransport` — the production TCP transport. Owns no sockets; the
  `SelectableChannelManager` selector drives the `DataChannel`. Inbound: ring
  buffer (one writer via `onRead`, one reader via `receiveWithTimeout`)
  signaled by a volatile `ready` flag + `LockSupport` park of the reader
  (SPSC handoff, opt_2 P0-3 — no AQS: unconditional writer wake, consumer-
  side batching by draining the whole ring per wake, 10 ms park slices so
  an interrupted reader exits with the flag preserved; `waitForData`/
  `wakeReader` are the production wait/wake sections the TLS + MQTT
  subclasses drive). The ring starts at `BUFFER_SIZE` (64 KB — the SSH
  worst-case burst) by default, or at a protocol-sized start through
  `PipelineByteTransport(channel, initialRingCapacity)` (validated
  `1..MAX_INBOUND`; the double-on-demand growth is unchanged — one-shot
  connections with a small exchange start at 4 KB so a ~3000-connection
  loop does not pre-allocate two 64 KB rings per connection; the dns
  module uses this, `doc/REQUIREMENTS.md` of this module + network/dns
  carry the OOM the sizing fixed).
  Outbound: `send()` enqueues a pooled copy + re-arms `OP_WRITE`; the
  drain happens in `onWrite` — fired **inline on the selector thread**
  (opt_2 P0-1; the legacy pool-hop shape remains `ProcessingThread.processWritable`).
  The send copy takes its array from `BufferPool` (≤ 64 KiB =
  `MAX_POOLABLE_CAPACITY`; larger copies allocate directly — the shared pool
  must not park large buffers) and is returned once its last byte is
  consumed: `onWrite` after the full write (a partial write keeps it checked
  out — the D-4 head requeue tracks the live buffer), `close()` for whatever
  is still queued, and the drain `IOException` path (opt_2 P1-4).
  Idle-drain receive: `receiveUntilIdle(dst, idleMs, timeout)` (opt_2
  P1-5) — the SPI's quiet-gap read, overridden ring-native here (direct
  `fetch` + the P0-3 wait section): first-byte wait runs the full budget,
  then a quiet gap of `idleMs` ends the read. The facility is for
  slice-honoring transports — a transport whose `receiveWithTimeout`
  blocks for a fixed bound (a socket read on a fixed `SO_TIMEOUT`)
  degrades the gate to that bound (opt_2 WIP O2-13 measured the
  smtp/imap reader opt-in and rejected it).
  A one-shot connection that closes right
  after its final message must call `flush(timeout)` (blocks until the
  queue is fully written to the socket) before `close()`: `close()` clears
  the queue and discards unflushed bytes (WIP.md D-12). The drain resolves
  its transport through the handler's channel→transport map, so the map
  entry must outlive the flush (flush → remove → close).
  A reader that re-enters `receiveWithTimeout` AFTER `close()` drains the
  bytes buffered before the close before the -1: the writer's final
  `onRead` can land in the reader's between-call gap (a vthread
  deschedule of milliseconds under full-graph load), and close latches
  eof, so the tail is final data — the entry -1 read that close as clean
  EOF and silently discarded the tail (the SPSC
  lockstep's final 1024-byte chunk, the second shape of the one-chunk-
  short signature; case history: `doc/REQUIREMENTS.md`). Fast-fail is preserved (closed + empty ring returns
  -1 immediately, no timeout burn); `receiveUntilIdle` drains the same
  tail; `PipelineByteTransportEofTest` pins both arms.
- `InMemoryByteTransport` — connected pair for tests without sockets.
  `createPair()` uses **four distinct queues** (one per direction); do not
  re-share a queue between a transport's outbound and the peer's inbound —
  with async delivery the delivery thread would poll and re-offer the same
  queue and reorder multi-chunk streams (WIP.md D-5), and the `close()`
  drain would spin on it forever (WIP.md D-42). Close contract
  (WIP.md D-41): `close()` delivers **all queued bytes in order before the
  EOF marker** — it stops the delivery thread (letting the in-flight offer
  finish), drains the remaining outbound into the peer's inbound, THEN offers
  the poison pill; an EOF-first ordering truncates the peer's stream. A
  zero-length `send()` enqueues nothing (an empty buffer on the wire is
  indistinguishable from the poison pill). The queues are deques so a
  partial read re-queues its tail at the HEAD — a tail offer delivers the
  remainder behind later chunks. `close()` skips the drain when it detects
  the shared-queue wiring (`outbound == peer.inbound`) — there the queued
  bytes are already in the peer's inbound ahead of the pill, so the drain is
  a no-op, and running it would poll-and-re-offer the same queue forever
  (the D-42 guard; guards against any manual two-queue construction). Every
  protocol module's `InMemory*Transport.createPair()` factory uses the same
  four-deque wiring — the last twelve (mqtt, service, rtp, rtsp, sip, amqp,
  stomp, ssh, grpc, http, http3) were migrated in D-42. Regression:
  `InMemoryByteTransportCloseOrderingTest` (fails wholesale on the pre-D-41
  code) + `InMemoryByteTransportSharedQueueGuardTest` (D-42).
- `InMemoryByteHeadBuffer` — the kafka/nats/xmpp base (plain queues, no
  delivery thread, synchronous `send` → peer inbound). The defining
  property: a partially-read buffer is **held at the head** of the stream
  (`headBuffer`, not re-queued) so its remainder drains before any later
  send — byte-stream order. A zero-length `send()` enqueues nothing —
  an empty buffer is indistinguishable from the close poison marker
  (the same D-41 contract as `InMemoryByteTransport`; the guard landed
  in the D-41 heavy tier, kafka/nats/xmpp audited for deliberate empty
  sends). Like `InMemoryByteTransport` it is a **full-close** stream: a
  side that reads the peer's EOF marker is itself closed (its sends drop)
  — two-direction exchanges must send before either close, the
  `Socket.close()` shape. Regression: `InMemoryByteHeadBufferTest`.
- `ByteTransportStreamAdapter` — `java.io` stream view of any `ByteTransport`
  for stream-oriented protocol cores (e.g. ssh). Contract: `read` throws
  `SocketTimeoutException` on timeout-while-open and returns `-1` only once
  closed — mirrors `SO_TIMEOUT` so stream-based protocol code treats both
  transport branches identically. No early `isOpen()` short-circuit in
  `read`: a close that lands after the writer's final `onRead` leaves the
  tail buffered — the read must drain it before the -1 (socket semantics:
  -1 only once ALL buffered bytes are delivered; the pre-fix early return
  discarded the tail, the caller-side mirror of the transport's entry -1 —
  case history: `doc/REQUIREMENTS.md`).
- `SslByteFilter` — the shared TLS **data filter** (enforce_dpdf R-4):
  a stateful `SSLEngine` wrap/unwrap transform
  between a byte producer and a byte consumer — TLS as a DF, not a
  channel type. `encrypt`/`decrypt`/`drainWrap`; partial records
  accumulate across `decrypt` calls; the handshake is driven by the
  same read/write events (the HandshakeStatus pump runs inside those
  calls); completion latched from the wrap/unwrap result — `FINISHED`
  never appears in `getHandshakeStatus()` on this platform (verified
  against the JDK 25 javadoc); the engine mode is pinned explicitly
  (SunJSSE defaults engines to server mode); scratch is sized from the
  session buffer sizes (16 KiB is too small for TLS 1.3). One instance
  per connection; every public method is synchronized (the engine is
  not thread-safe). Synchronization tax measured (opt_2 P1-8):
  ≈ 10–13 % of a TLS round trip in time, and the two-driver shape does
  not serialize (≈ 2 × the single-thread rate) — below the doc's gate
  for lock refinement, kept as-is. Failures latch; subsequent calls
  throw — do not hide.
- `SslPipelineByteTransport` — `PipelineByteTransport` with the filter
  at the edges: the ring holds **plaintext**, ciphertext crosses the
  socket. `send` wraps before enqueueing and throws pre-handshake
  (application data before the handshake is a programming error);
  `sendHandshakeOutput` carries the client hello (queueable before the
  send gate opens); `onRead` unwraps before the ring and queues the
  engine's handshake output onto the outbound path; `flushHandshake`
  gates connects on handshake COMPLETION only — it does not wait for
  the outbound queue to drain: the queued handshake tail (the client's
  TLS 1.3 `Finished`, queued by `drainWrap` inside `onRead` just before
  the latch) is written in FIFO order ahead of any application data
  (D-4), and the D-12 flush-before-close drains the remainder at
  teardown. The old completion path added a 1 ms drain wait, which
  raced the selector's write-task pickup under full-graph CI load and
  failed healthy connects with "TLS handshake failed" (no engine
  failure) — WIP.md D-37. The handshake flip
  wakes readers parked in `receiveWithTimeout`.

**Outbound write-ordering invariant** (WIP.md D-4): the manager dispatches
one `fireWrite` task per writable event (concurrent drains are possible), so
`PipelineByteTransport.onWrite` drains under a lock and re-inserts a
partially written buffer at the **head** of the queue. The on-the-wire byte
stream is exactly FIFO. Do not "simplify" the lock or re-queue at the tail —
the ssh server-branch E2E flake (peer stream desync,
`Invalid chacha20-poly1305 packet length`) was caused by exactly that.
Regression tests: `PipelineByteTransportWriteOrderingTest`.

`receiveWithTimeout` returns `-1` for **both** timeout and EOF; callers
distinguish via `isOpen()` (documented on `ByteTransport`). It returns a
**short read** as soon as the inbound ring drains after delivering data —
`Socket.read()` + `SO_TIMEOUT` semantics; it does NOT wait for the
requested buffer to fill. Line-based protocols on persistent connections
(FTP replies, SMTP/IMAP) depend on this: a reader must loop on `read()`
and treat a timeout-while-open as `SocketTimeoutException`, never EOF
(a fill-to-full read loop parks 30 s holding a complete reply line;
`PipelineByteTransportShortReadTest` pins the contract). Dual-channel
pipelines (FTP and other dual-channel protocols): control-side handlers
are bound to their channel(s) — the
pipeline fires every event at every handler.

**Channel-package contract suites** (D-41 heavy tier):
`BufferPoolTest` (sizing, reuse, the 100-buffer cap, metrics, a
virtual-thread concurrency smoke), `InMemoryByteHeadBufferTest`,
`PipelineTransportTest` (over a queue-backed `FakeChannel` with no
selector; `registerOps` is a no-op when `getSelectionKey()` is null, so
manual pump rigs need no production selector), `SslPipelineByteTransportTest`
(loopback E2E; drive it with **non-blocking** socket channels and a
read → onRead → onWrite pump: a blocking read parks both pumps before the
client hello ever leaves and `flushHandshake` times out; a garbage record
with an invalid content type latches the filter failure, which then
surfaces from `onRead`/`send`), `TcpServerTest`, `TcpClientTest`,
`TransportStreamAdapterTest`, `WireCaptureInterceptorTest`,
`InMemoryTransportPairTest` (the generic `InMemoryTransport` pair;
deterministic two-direction tests use `TcpSemantics.NONE`, the
data-then-EOF order is pinned on DEFAULT-async),
`PipelineByteTransportSpscHandoffTest` (the P0-3 handoff: 100k
lockstep iterations with per-byte order verification, a burst through
the ring's grow/compact path, paced fires while the reader is parked,
markEof/close/interrupt wakes of a parked reader — the lost-wake window
of the flag/park shape is the regression risk it pins; the consumer's -1
arm distinguishes via `isOpen()` and retries a timeout-while-open — the
SPI's -1 is ambiguous, and a -1 on a between-calls close race read as
clean EOF and discarded the tail — case history: `doc/REQUIREMENTS.md`, doc/AGENTS_test_patterns.md §19).

## Dependencies
- blocks (core DP/DF framework)
- slf4j-api (logging)
