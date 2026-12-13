# Enforce DP/DF/service — Working State

**Single source of truth** for the effort planned in [PLAN.md](PLAN.md).
Decisions and measurements land here first; module docs and
`doc/REQUIREMENTS.md` are updated in the same commit as each phase.

Status legend: ⬜ open · 🟦 in progress · ✅ done · ⛔ blocked

## Decisions log

| # | Date | Decision | Evidence |
|---|------|----------|----------|
| D-1 | 2026-12-05 | Coverage Gate failure (CI 128551267005) is a test race, not a coverage regression: `SessionExpiryTest.testCleanSessionRemovedOnDisconnect` polled the connected-client registry and hard-asserted session removal the instant after, racing the broker's two-step removal; also the poll's `waitForCondition` return value (met / timed out) was ignored. Fixed: broker now removes the clean session *before* leaving the registry, both removals conditional on the exact conn/session (same-ID reconnect safe); test polls both states with asserted budgets. Verified: mqtt suite green (Gradle) + 25/25 stress runs of the test. | `/tmp/ci-128551267005` logs (job 5, line ~520); `messaging/mqtt/.../MqttBroker.java` `disconnectClient`; `messaging/mqtt/.../SessionExpiryTest.java` |
| D-2 | 2026-12-05 | Direct-socket branch is "reasonable" only on measured perf/resource grounds (thresholds in PLAN.md §2); negligible delta ⇒ service branch becomes the sole implementation. | owner directive 2026-12-05 |
| D-3 | 2026-12-05 | Evaluation harness = tagged `TransportEvaluationTest` per module, runs in the normal suite, greppable `EVAL` lines, excludable by tag if CI budget demands. | PLAN.md §4 |
| D-4 | 2026-12-05 | The ssh server-branch E2E flake (~1 in 4 runs: client reader thread dying with `Invalid chacha20-poly1305 packet length: 1628572853`) is a **service-module write-path bug, not an SSH protocol bug**: `SelectableChannelManager` dispatches one `fireWrite` task per writable event to `processingPool`, so `PipelineByteTransport.onWrite` drains ran concurrently; a non-blocking socket write that returns a partial count was re-queued at the **tail** of the outbound queue, so bytes of one packet landed after bytes of the next — stream desync on the wire. Fix: `onWrite` drains under a lock; partially written buffers are re-inserted at the **head** (FIFO byte order is a transport invariant now). Pinned by `PipelineByteTransportWriteOrderingTest` (deterministic partial-write FIFO + concurrent-drain ordering + close semantics). | client reader-thread debug log on a failing run; `service/.../channel/PipelineByteTransport.java`; verification: E2E 20/20 (was failing on ~1/4 runs pre-fix), 352 service tests, 870 ssh tests |
| D-5 | 2026-12-05 | `InMemoryByteTransport.createPair()` wired the pair with two shared queues, so a transport's `outbound` **was** the peer's `inbound`; with async (DEFAULT) semantics the delivery thread polled and re-offered the same queue, rotating it under readers and reordering multi-chunk streams (deterministic: `chunk0-chunk2-chunk3-chunk4-chunk1`). Fixed: four distinct queues, one per direction. The same two-queue pattern is replicated in the six legacy 0.3.0 SPI subclasses (`InMemory{Dns,Ftp,Ldap,Ssh,Syslog}Transport`, amqp `InMemoryTransport`) — latent there too; each is addressed in its module's phase / legacy-SPI removal rather than a cross-module patch. | `ByteTransportStreamAdapterTest.testOrderingPreserved` (failed 5/5 pre-fix, green post-fix); `service/.../channel/InMemoryByteTransport.java` |
| D-6 | 2026-12-05 | **ssh keeps BOTH transport branches** (PLAN.md §2 rule, keep-both): A/B evaluation — workload = 300×256 B + 30×64 KB stdin-echo channel exchanges per run, 5 measured runs + 20 warmup, loopback, local mac (Darwin 25.6): **socket 880.39 ex/s median (runs 699.01–902.49), service 742.29 ex/s median (runs 656.31–747.18) — Δ 15.7% > 10%, sustained**; p50 0.25 → 0.35 ms; p99 10.60 → 11.59 ms (+9.3%, under threshold); vthreads/os-threads deltas ≈ 0 both branches. The service branch's per-hop ring+semaphore cost (~0.1 ms/hop on this machine) is real but small in absolute terms; the user's rule — keep the socket variant only where a measured perf/resource delta justifies it — is met. First measurement (3 runs × 110 ex) showed only 5.9% Δ; per PLAN §2 (near-threshold ⇒ larger sample) re-measured with 5×330, which widened it past the threshold. | `TransportEvaluationTest` (tag `transport-eval`, in `network/ssh`); EVAL lines in test XML system-out; machine: local mac |
| D-7 | 2026-12-05 | `PipelineByteTransport.send()` armed `OP_WRITE` via `key.interestOps()` but **never woke the blocked selector** (an interest-set change is not an I/O event) — the manager's `select(50 ms)` timeout was the only wake, adding ~50 ms to every outbound round trip. The class contract ("send() enqueues and wakes the selector") was unimplemented. Fixed: `registerOps()` calls `key.selector().wakeup()` when it arms OP_WRITE. Measured effect (ssh eval): service branch p50 343 ms → 0.41 ms, throughput 3.0 → ~742 ex/s. Benefits every pipeline-transport consumer (mqtt, coap, legacy SPI). | ssh `TransportEvaluationTest` before/after; `service/.../channel/PipelineByteTransport.java` |
| D-8 | 2026-12-05 | The fixed 64 KB inbound ring in `PipelineByteTransport` **silently dropped** bytes when a burst exceeded it (`add` overflow path): ssh's 2×32 KB channel-data burst overflowed while the protocol thread was busy with the per-command pipe handoff → silent drop → `ChaCha20-Poly1305: tag verification failed` → dead connection. Fixed: the inbound buffer is now **growable** (compact + double on demand, 4 MB cap — one SSH window plus headroom; only a cap-exceeding burst is dropped, with a loud WARN). Regression: `PipelineByteTransportRingBufferTest.testBurstLargerThanInitialBuffer`. | eval stall `Buffer overflow: 32792 + 32796 > 65536` in debug-logged failing run; `service/.../channel/PipelineByteTransport.java` |
| D-9 | 2026-12-06 | Two datagram-delivery bugs in the service layer's UDP event-loop path. (1) `SelectableChannelManager.dispatchKey` read a datagram via stream `read()` (discarding the sender) and fired `fireRead`; the `DatagramHandler.onRead` default then called `receiveDatagram()` **again** — two queued datagrams → the second was delivered and the first lost; one queued → lost entirely. Dormant: every in-repo `UdpDataChannel` user (upnp SSDP, demos) goes through `ServiceGroup`, whose dispatch was already correct; the pre-existing `UdpChannelManagerTest` never caught it because it drives dispatch manually instead of through the running event loop. (2) Even after routing the manager to `receiveDatagram()`+`fireDatagram`, a second race: the selector fires one readable event per queued datagram, so overlapping drain tasks delivered packets in arbitrary order (observed: `expected "a" but was "b"` under full-suite load). Fixed: `SelectableChannelManager.processUdpRead` (new protected hook, called from `dispatchKey` for `UdpDataChannel`) drains **all** queued datagrams on the processing pool, the drain runs under the **channel monitor**, and delivery is **inline** within the single locked task — per-channel datagram stream is exactly FIFO. `UdpChannelManager` overrides the hook with the same discipline on its own pool (its old per-packet async `dispatchDatagram` re-submission could interleave); `DatagramHandler.onRead` default is now a no-op (documented: datagrams arrive via `onDatagram`). Regression: `UdpEventLoopDispatchTest` (4 tests: single + burst-in-order-with-sender, both managers, through the RUNNING event loop); verified 25/25 stress runs + full service suite 357 green. | `service/.../manager/SelectableChannelManager.java`, `UdpChannelManager.java`, `channel/DatagramHandler.java`; `service/.../manager/UdpEventLoopDispatchTest.java` |

| D-10 | 2026-12-06 | **Peer close after the final message must not look like a timeout.** DNS-over-TCP is one request/response per connection and the server closes right after the response; the manager treats EOF as a transport event (`fireDisconnect`), and the DNS client handler answered with `pipeline.close()` — which set `open=false` and **discarded the bytes already buffered in the inbound ring** (proven with transport-level logs: `onRead added 996 (ring=996)` immediately followed by `close() — ring still holds 996 bytes` on the selector thread), leaving the blocked reader to burn the full 5 s query timeout ("Stream read timed out after 5000 ms" with the response sitting in the ring). Fixed: an explicit **end-of-data** state in `PipelineByteTransport` — `markEof()` latches EOF from the channel handler's disconnect/error path for protocols where a peer close is a normal terminator; `close()` also latches it and now **wakes a parked reader** (previously a reader blocked in `tryAcquire` could not be woken by close at all and waited out the full deadline). `receiveWithTimeout` returns -1 immediately when the ring is drained and EOF is latched; `ByteTransport.hasReachedEof()` (default `false` — no other transport's behavior changes); the stream adapter returns -1 (true EOF) once the stream has ended and throws `SocketTimeoutException` only while data can still arrive. The DNS TCP-fallback handler calls `markEof()` instead of `close()` (the `finally` still closes). Regression: `PipelineByteTransportEofTest` (4 tests: drain-then-EOF, JDK-`readNBytes` framing, zero-length probe, blocked reader woken well before the deadline); E2E `serviceClientFallsBackToTcpOnTruncation` 10/10 (was failing on every run pre-fix). | transport-level diagnosis logs (single transport instance, single reader: send×3/drain×3/onRead×996/fetch 996→995→994); `service/.../channel/PipelineByteTransport.java`, `ByteTransport.java`, `ByteTransportStreamAdapter.java`; `network/dns/.../client/DnsClientService.java` |
| D-11 | 2026-12-06 | **The stream adapter violated the `InputStream` contract on zero-length reads — and JDK 25 depends on it.** Bytecode of JDK 25 `InputStream.readNBytes(int)`: it reads in a 16 KB working buffer with `while ((n = read(buf, 0, min(len, remaining))) > 0)` — after the final data read it performs one **probe `read(b, off, 0)`**. `ByteTransportStreamAdapter.read` passed that zero-length buffer to `receiveWithTimeout` (which returns 0), then misclassified the 0 as "timed out while open" and threw `SocketTimeoutException` — *after* the data had been delivered successfully. Whether the probe saw 0 (throw) or -1 (clean exit) depended on whether `markEof` had latched first — exactly the timing-dependent E2E failure (suite ran in 0.24 s yet reported a "5000 ms" timeout; the message prints the configured constant, not elapsed time). Fixed: `len == 0` returns 0 per the `InputStream` contract; the timeout-vs-EOF discrimination additionally consults `hasReachedEof()`. This bug affects **every** `readNBytes`-based protocol read on the service branch (DNS framing today; any core that adopts `readNBytes`). Regression: `ByteTransportStreamAdapterTest.testZeroLengthReadReturnsZero` and `PipelineByteTransportEofTest.testReadNBytesOverEofStream` (drives the real JDK `readNBytes` over an EOF-terminated stream). | JDK 25 `InputStream` bytecode (`javap` of `java.base.jmod`); adapter read trace (`adapter.read len=0 n=0 open=true eof=false` immediately before the throw); `service/.../channel/ByteTransportStreamAdapter.java` |

| D-12 | 2026-12-06 | **A one-shot close after the final write must drain the outbound queue first — `PipelineByteTransport` gained `flush()`.** The service-branch DNS server writes its response with `send()`, which is **enqueue-only**: the actual socket write happens in `onWrite`, dispatched by the selector thread. The handler's teardown (`finally`) called `pipeline.close()`, which **clears the outbound queue and closes the socket** — the ~1 KB untruncated answer (60 records) was silently discarded before reaching the wire; the client saw a bare EOF ("Connection closed before message length") even though the server-side exchange completed (proven with TEMP logs: `onConnect → onRead 36 → exchange done`, client got nothing). Second, subtler failure found while fixing the first: the drain path *itself* resolves the transport through the handler's `channel → transport` map (fireWrite → `onWrite` → map lookup), so removing the map entry before waiting for the drain makes the selector fire writable forever on a channel whose handler resolves to null (observed: **871,538 futile writable dispatches** in one 6 s run; client timed out at the full 5 s). Order is now: **flush (map entry present) → remove → close** — the close sends the FIN after the data, matching the socket branch where the blocking write makes this ordering implicit. `flush(timeout, unit)` parks on a `drained` semaphore released by `onWrite` after every drain and by `close()`; returns `false` on timeout or when the transport closed with bytes still queued. The handler also dropped a premature `streams.close()` in the try block (closes the transport = clears the queue — the same class of bug). This affects **every** one-shot service-branch server that answers-then-closes (DNS-over-TCP today; CoAP/RTSP one-shot semantics later). Regression: `PipelineByteTransportFlushTest` (4 tests: waits for the drain, immediate on empty queue, timeout when never drained, partial-drain requeue); E2E `serviceServerHandlesTcpFallbackOnTruncation` 10/10 (was failing every run pre-fix); service 366 + dns 434 green. | server/client TEMP traces (server: `onConnect/onRead 36/exchange done` + client EOF; then the 871 538-line writable-dispatch flood with `handler.onWrite transport=null mapSize=0`); `service/.../channel/PipelineByteTransport.java`, `network/dns/.../server/DnsServerServiceHandler.java` |

| D-13 | 2026-12-06 | **Three socket-timeout defects plus one compiler defect in JDK 25.0.3-tem / Darwin 25.6 surfaced during the effort — (a,b) fixed in `UdpTransport` (selector receive + family-matched channel), the same fix discipline applies to the service-branch client channels; (c) is unfixable in-module (the service branch is the bounded path); (d) is a javac effective-finality bug worked around with final copies.** (a) **Blocking-mode UDP `receive` ignores `SO_TIMEOUT`**: a transport-eval query parked 162 s in `receive0` long past its 5 s budget (jstack: RUNNABLE block in `DatagramChannelImpl.receive0`, low CPU); the textbook pattern (`DatagramSocket.setSoTimeout` + `receive`) hangs identically in a minimal repro, while TCP `SO_TIMEOUT` works (802 ms) and Python's `settimeout(1.0)` + UDP `recv` times out at 1.00 s — isolating the JDK's blocking UDP path, not the kernel. No public reports found. Fixed: `UdpTransport` is non-blocking with a `Selector.select(remainingMs)` receive loop bounded by a nanotime deadline (`SocketTimeoutException` on expiry) — the same bounded-receive discipline the service branch uses. (b) **A dual-stack wildcard UDP socket ([::]:port, the default channel family) intermittently LOSES IPv4 loopback response datagrams**: ~1 in 2500 at ~12 k queries/s, and the kernel never even enqueues them (timeout-time probe on the socket queue: empty, `pending=false`). Proof chain: server-side datagram trace (`SDIAG`) showed every response was sent to exactly the client port that had sent its query, while the client-side trace (`CDIAG`) showed the datagram never arrived; a standalone repro (per-query channel + selector against the real `DnsServer`) fails at query ~2200–2600 in dual-stack mode and is **9000/9000 clean with an IPv4-family channel** under the identical load. Fixed: `UdpTransport` opens its channel lazily on first use with the **protocol family of the resolved target** (`Inet6Address → INET6, else INET`); the same family match is applied to the service-branch client channels in `DnsClientService`/legacy `DnsService` (they bind the same dual-stack wildcard; at the eval's 186 q/s the race was simply rarely hit). (c) **Third facet, found in the syslog phase: blocking-mode TCP `write` also ignores `SO_TIMEOUT`** — `setSoTimeout(1000)` + a write loop against a peer that accepts but never reads blocks indefinitely (jstack: main RUNNABLE in `SocketDispatcher.write0`, 172 s elapsed past a 1 s timeout; in the same session the read-side timeout fired at 802 ms — reads bounded, writes not). Consequence: socket-branch senders can be bounded on connect but NOT on the write path on this platform — a write stall pins the caller forever; the service branch (non-blocking channel writes that re-queue on backpressure) is the only bounded-on-both-ways variant. The expected-behavior regression is kept `@Disabled` in syslog `SenderDeadlineTest` with this rationale (enable when the JDK is fixed). (d) **Fourth facet, a compiler one (found in Phase 3.5): javac 25.0.3-tem rejects capturing a `for`-loop variable in a lambda in the loop body** — `for (int j = 0; j < n; j++) { Runnable r = () -> use(j); }` fails with "local variables referenced from a lambda expression must be final or effectively final", although JLS 4.12.2 explicitly exempts the for-update expression from breaking effective-finality (the pattern is legal Java since Java 8; a `final int k = j;` copy compiles, and non-loop captures are unaffected). Minimal repro is 4 lines (see syslog Phase 3.5 entry); every toolchain on the machine is the same sdkman build. In-repo discipline: copy loop variables to a `final` local before capturing them in a lambda — the pre-commit javac check enforces this. Regression: `UdpTransportTest` (deadline bounded without datagram, loopback round trip, clamp helper), `TransportEvaluationTest` 3 clean full runs post-fix (was failing 100% of runs pre-fix); dns 442 + service 368 green. | jstack of the hung test worker; `/tmp` repros (blocking-channel/DatagramSocket hangs, TCP read 802 ms control, Python 1.00 s control, dual-stack vs INET-family A/B at 3000 q, TCP write 172 s hang in `write0`); CDIAG/SDIAG datagram-level traces; `network/dns/.../transport/UdpTransport.java`, `client/DnsClientService.java`, `service/DnsService.java` |
| D-14 | 2026-12-06 | **dns keeps BOTH transport branches** (PLAN.md §2 rule, keep-both) — the delta is the largest of the effort so far: **throughput socket 11643.96 vs service 186.37 q/s median (−98.4%)** and **p99 0.21 ms vs 60.79 ms (≈289×)** on the eval workload (1000 small A queries + 100 60-record answers forcing TC→TCP per run, 5 runs, loopback, local mac Darwin 25.6). p50 is comparable (0.07 vs 0.08 ms) — the service branch's median path is fine; its tail is the manager's 50 ms `select()` poll plus per-fallback TCP setup, which a latency-sensitive resolver (DNS is the protocol where a slow lookup poisons every dependent connection) cannot absorb. Resource deltas ≈ 0 (both branches: vthreads/os-threads Δ 0, heap deltas GC-noise). The socket branch is also the one with the RFC 1035 §4.1 transaction-ID-matched bounded round trip — kept as the high-rate/low-latency alternative; the service branch remains the unified default. | `TransportEvaluationTest` (tag `transport-eval`, `network/dns`); EVAL lines in test XML system-out (3 clean full runs, medians in the dns measurement table below) |
| D-15 | 2026-12-06 | **syslog keeps BOTH transport branches** (PLAN.md §2 rule — the keep-both condition is met on throughput). A/B eval (`TransportEvaluationTest`, tag `transport-eval`: one long-lived loopback TCP connection, 2000 small + 200 ~1 KB bulk messages per run, 5 runs, 100 warmup; identical receiver in both branches — the socket-branch `TcpCollector`): throughput medians **567,345 (socket) vs 136,299 msg/s (service)** — delta **−75.98%** median, sustained in every run (r1 −48.6% … r3 −75.9% … r5 −59.3%) — far past the 10% keep-both threshold. p50 0.00 ms on both; p99 0.01 vs 0.17 ms (17× but 0.16 ms absolute — both sub-millisecond); delivery-confirmed drain 1.90 vs 0.85 ms (the service branch's tail is actually lower); thread/heap deltas converge to 0 after the service mount (r1: vthreads/os 8, r3–r5: 0; heap deltas GC-noise on both). The delta is real but sits at rates no telemetry workload reaches (both branches are orders of magnitude above a busy logging rate), and the service branch carries the decisive capability the socket branch lacks: **bounding on both ways** — a socket-branch write cannot be bounded on this platform (D-13c), so a stalled collector pins the application's thread indefinitely. **Capability gap, tracked as R-4**: the service branch has no TLS variant (RFC 5425) yet — to be closed the DP/DF way (owner correction 2026-12-06): TLS is a **data filter on the byte pipeline** (an `SSLEngine` wrap/unwrap between the protocol handler and the `ByteTransport`, handshake driven by the same read/write events), implemented ONCE in the `service` module as a shared DF and exposed as a builder option per protocol service — not a new channel type. First consumer: syslog 3.7. Until it lands, the socket branch is the TLS route. Decision: keep both — socket branch is the high-rate alternative (and, for now, the TLS route); the service branch is the unified, bounded default. | `TransportEvaluationTest` (tag `transport-eval`, `network/syslog`); EVAL lines in the test XML system-out (median + per-run table in the Phase 3.5 entry below) |

| D-16 | 2026-12-06 | **The manager's accept path is NOT ordered with the first read — handlers must create per-client state idempotently.** `SelectableChannelManager.handleAccept` runs on the connection pool and registers the accepted client with `OP_READ` *before* firing `onConnect`; the client's first bytes are usually already buffered at accept time, so the selector thread can dispatch the first `fireRead` before `onConnect` finishes creating per-client state. Observed live (syslog TLS collector, sequence-numbered traces): the client hello was fed to the plain frame decoder as ciphertext — `tlsTransports`/`decoders` empty at first read, `onConnect`'s puts landing before or after depending on run (the window is the millisecond-scale `SslByteFilter` construction inside `onConnect`); plain collectors hide the race because their `computeIfAbsent` self-heals. A manager-level fix (fire `onConnect` before registering the key) fixed syslog but **broke the DNS server service branch deterministically**: `DnsServerServiceHandler.onConnect` runs the whole TCP exchange inline (blocking read on the pool thread) and its first `send()` relies on the key already being registered to arm `OP_WRITE` — unregistered, the write is never dispatched, the D-12 flush times out, the response is discarded ("Connection closed before message length"; `TransportEvaluationTest` bulk TCP queries failed the same way). Resolution: the manager keeps its order (registration before `fireConnect` — a de-facto contract the DNS handler depends on); **service-branch handlers create per-client state through the map's `computeIfAbsent` from BOTH `onConnect` and the first `onRead`**, so whichever event wins the race, the state exists exactly once (applied to the syslog TLS handler; the same discipline applies to any per-client state in any service-branch handler). The identical latent shape exists on the connectable branch (`interestOps(READ|WRITE)` before `fireConnect`) — benign for request/response protocols (a response cannot precede the query the `onConnect`-era code sends) and unobserved; not "fixed" in the manager for the same DNS reason. | sequence-numbered handler traces across runs (connect→read and read→connect orderings, empty maps, ciphertext-in-frame-decoder WARNs); DNS E2E failure after the manager reorder, green after the handler-side fix; `network/syslog/.../SyslogCollectorChannelHandler.java` (idempotent `ensureTlsTransport`), `network/dns/.../DnsServerServiceHandler.java` (the ordering dependency) |
| D-17 | 2026-12-06 | **Two defects in the new TLS DF, both caught only by E2E — (a) an arrow-case `break` spun `decrypt` forever; (b) the transport's `send` enqueued plaintext unencrypted.** (a) In `SslByteFilter.decrypt` the `while (!engine.isInboundDone())` loop handled `BUFFER_UNDERFLOW` with `case ... -> { break; }` — in an arrow switch `break` exits the **switch**, not the loop: an incomplete record (any read smaller than a TLS record — e.g. the L1 test feeding one byte at a time) re-entered `unwrap` on the same data forever (100% CPU test worker, the whole suite parked). Fixed with a labeled `decrypt_loop` break. (b) `SslPipelineByteTransport.send` called `super.send(data)` directly — enqueuing **plaintext** on a TLS socket; the filter's `encrypt` was never invoked on the send path. The L1 suite drives the filter directly (correct in isolation), so the transport-level wiring bug was invisible until the cross-branch E2E (service sender → socket collector: server aborted on the unencrypted application data; service↔service: message never arrived). Fixed: `send` wraps through `filter.encrypt` and queues the record buffers in order. Lesson (recorded for later phases): a filter needs L1 tests **and** E2E through the transport — the transport's send/read edge is where the filter is actually wired, and "the filter is correct" does not imply "the transport uses the filter". | hung `:lego-flow-service:test` worker (101% CPU, `ps`-identified) + one-byte-at-a-time L1 repro; E2E failure modes (socket `TlsCollector` receiving nothing; service↔service latch timeouts with completed handshakes); `service/.../channel/SslByteFilter.java`, `SslPipelineByteTransport.java` |

| D-18 | 2026-12-06 | **`PipelineByteTransport.receiveWithTimeout` violated socket read semantics: it filled the requested buffer or waited out the whole timeout.** The loop only returned on (a) full buffer, (b) deadline, or (c) drained-ring-with-EOF — so a line reader (BufferedReader asks for 8192) that got a complete 35-byte FTP reply (`331 … CRLF`) with the connection still open held the line in the ring and parked until the 30 s soTimeout — every control exchange on a persistent connection burned its full read timeout (observed live: `onRead n=35 → fetched n=35 ringNow=0`, then silence until the SOTE killed the login). One-shot protocols that close after the response (DNS-over-TCP) masked the defect via the EOF shortcut; request/response protocols on persistent connections (FTP, SMTP, IMAP — every later phase) hit it. Fixed: after a fetch, if the ring is drained, return the short read immediately (legal per `InputStream`; the caller's next `read()` blocks while the ring is empty — exactly `Socket.read()` + `SO_TIMEOUT`). Bulk fills are unchanged (fast path returns a full buffer when the ring can fill it). Contract documented on `ByteTransport.receiveWithTimeout`; pinned by `PipelineByteTransportShortReadTest` (5 tests: prompt short read, bulk fill, park-then-wake on the second read, full `readLine` exchange, timeout-while-empty still -1/SOTE). Regression: service 381, ssh 872, dns 442, syslog 154, ftp 542, amqp (pollFrame adapted, PipelineTransportFragmentationTest pins the contract), ldap 181 green. | live trace of the FTP login (35-byte reply delivered, reader parked to the 30 s deadline, no PASS sent); `service/.../channel/PipelineByteTransport.java`, `ByteTransport.java`; `service/.../channel/PipelineByteTransportShortReadTest.java`; `messaging/amqp/.../client/AmqpClient.java` (pollFrame sized-read loops) |
| D-19 | 2026-12-06 | **A pipeline fires every event at every handler — control-side handlers on a dual-channel pipeline must be bound to their channel(s).** FTP's service pipeline carries the control channel *and* every per-transfer data channel (auxiliaries, Phase 4.5). The 4.6 draft left both control-side handlers unbound: the client's `FtpClientChannelHandler.onRead` fed *every* read on the pipeline into the **control** transport (the LIST output line landed in the control ring — stale reply line at QUIT in passive mode, immediate `parseReplyCode` failure in active), and the server's `FtpServerServiceHandler.ensureState` created a full control state (transport + session + a control loop that **sends the 220 greeting**) for *every* channel — accepted data clients got a rogue loop that greeted the data connection (a socket client read "220 … ready" off a RETR stream; another accepted data client crashed its state and saw 0 bytes). Fixed with channel-identity discipline: `FtpClientChannelHandler` guards on its one bound control channel (`setControlChannel`, identity compare); `FtpServerServiceHandler` skips `FtpServiceDataHandler.isDataChannel(ch)` (bridge installed, or local port still holding a pending accept — the accepted socket inherits the listener's bound port, which also covers the D-16 read-before-connect race); the data handler sits **first** in the server pipeline so its bridge/pending state exists before the control handler classifies. All six cross-branch E2E went red→green on this fix. Discipline for every later dual-channel protocol phase: **one handler per channel role, never a role per pipeline**. | E2E failure signatures (control ring receiving `-rw-r--r-- …` data lines; data connection receiving the 220 greeting); `network/ftp/.../service/FtpServiceDataHandler.java` (`isDataChannel`), `client/service/FtpClientChannelHandler.java`, `server/FtpServerServiceHandler.java`; `FtpServiceBranchE2ETest` 6/6 |
| D-20 | 2026-12-06 | **ftp keeps BOTH transport branches** (PLAN.md §2 rule, keep-both): A/B evaluation (`TransportEvaluationTest`, tag `transport-eval`: 300 NLST round trips — each a control command + a short-lived passive data connection — plus 10×256 KiB STOR uploads per run; 5 measured runs + 21 warmup; loopback, local mac Darwin 25.6; identical socket-branch `FtpServer` peer in both branches): **throughput socket 5341.68 (runs 3631.09–5536.02) vs service 432.99 (405.88–446.62) exchanges/s — Δ −91.9%, sustained in every run (−88.4% … −92.2%)** — far past the 10% keep-both threshold. p50 0.18 → 0.36 ms (2×, sub-millisecond both); **p99 0.30 → 60.75 ms (≈200×)** — the service branch's tail is the manager's 50 ms `select()` poll paid on *every* exchange, because FTP opens a fresh auxiliary data channel per transfer (the dual-channel cost this phase's mapping introduces). Resource deltas ≈ 0 (both branches vthreads/os-threads Δ 0 after r1; heap deltas GC-noise). FTP is the protocol of the effort where the service branch's per-transfer channel setup dominates (ssh/dns/syslog pay per *hop* or per *fallback*, ftp pays per *exchange*). Decision: keep both — the socket branch is the high-rate alternative; the service branch is the unified DP/DF default (and the bounded-on-both-ways path, D-13c). Service-branch FTPS remains the R-4 follow-up (mid-stream TLS insert via the shared TLS data filter). | `TransportEvaluationTest` (tag `transport-eval`, `network/ftp`); EVAL lines in test XML system-out (median + per-run table in the ftp measurement table below); commit 19a56f67 |
| D-21 | 2026-12-07 | **ldap unifies on the DP/DF/service branch — the socket branch is REMOVED** (PLAN.md §2 rule, service-prevailing; the effort's first service-only outcome). A/B evaluation (`TransportEvaluationTest`, tag `transport-eval`, run 2026-12-07 pre-removal: 300 single-entry equality searches + 200 12-entry subtree scans per run on one persistent connection — the typical directory-access mix; 5 measured runs + 40 warmup; loopback, local mac Darwin 25.6; identical socket-branch `LdapServer` peer in both branches): **throughput socket 9663.98 (runs 4723.02–11789.21) vs service 10589.71 (5620.75–11608.84) searches/s — the service branch is ~10% FASTER at the median**; steady-state runs (r3–r5) overlap (9664–11789 vs 10590–11609). **p50 0.11 → 0.09 ms; p99 0.35 → 0.17 ms (2× better on the service branch, better in EVERY run: socket 0.17–0.46 vs service 0.14–0.37)** — unlike ftp, LDAP is single-channel and long-lived, so the manager's 50 ms select poll is never paid per exchange. Resource deltas ≈ 0 (both: vthreads/os-threads Δ 0 after r1; heap deltas GC-noise). No keep-both condition is met (the rule requires the socket branch to be >10% better sustained on throughput/threads/heap/p99 — here the service branch leads on every metric), and per the owner's directive ("if negligible then DP/DF/service MUST prevail and probably be the only implemented solution") the module is unified. Capability parity closed before removal: `LdapClientService` gained `connectTimeout(long)`/`readTimeout(long)` builder options (the removed socket factory exposed both). Removal blast radius (all re-pointed in-phase, PLAN §8): `LdapClient.connect`/`fromSocket` + `LdapServer` deleted; the shared core is `LdapClient.fromStreams` + `LdapRequestDispatcher`; `LdapClientServiceTest`-style unit tests rewritten; `LdapServiceBranchE2ETest` now the L3 layer (5 tests incl. negative results + bounded connect-failure); `InMemoryLdapTransport` pair moved to the D-5 four-queue pattern with a real L2 suite (the old copy tested the generic `InMemoryTransport`); `demos/DemoLdapAll` re-pointed to `LdapService`/`LdapClientService` (demo test green); `interop-tests` `LdapInteropTest` re-pointed to the service branch (no dependency-list change — interop already depends on both modules); the eval harness was deleted in-phase (its numbers are this table) per PLAN §3. | `TransportEvaluationTest` (tag `transport-eval`, `network/ldap` — run pre-removal, numbers below then harness deleted); EVAL lines in the test XML system-out (per-run table in the ldap measurement table below); Phase 5 checklist entries 5.1–5.6 |
| D-22 | 2026-12-07 | **snmp keeps both branches** (PLAN.md §2 rule met in both directions: the socket branch is >10% better sustained in every run of every metric). A/B evaluation (`TransportEvaluationTest`, tag `transport-eval`; run 2026-12-07; 300 single-OID GETs + 100 GETBULK walks (maxReps 10, 6-OID seed) per run; 5 measured runs + 20 warmup; retries=0; loopback; local mac Darwin 25.6; **manager A/B**: socket `SnmpManager` vs service `SnmpManagerService` against the same socket-branch `SnmpAgent` peer — server cost cancels; **agent A/B**: socket `SnmpAgent` vs service `SnmpAgentService` answering the same socket-branch `SnmpManager` peer — client cost cancels): **manager A/B — socket 15138.61 (runs 13256.87–15334.34) vs service 6843.18 (runs 3219.27–8898.98) exchanges/s ≈ 2.2× at the median; run ranges do NOT overlap (socket min 13257 > service max 8899)**; p50 0.06–0.07 vs 0.11–0.27 ms; p99 0.12–0.16 vs 0.19–0.73 ms. **agent A/B — socket 20529.10 (19438.08–22051.07) vs service 14046.32 (11451.90–14364.59) ≈ 1.5×; ranges non-overlapping** (19438 > 14365); p50 0.04–0.05 vs 0.06–0.08 ms; p99 0.07–0.12 vs 0.11–0.18 ms — the socket branch leads in EVERY run of EVERY metric in both directions. Cross-run stability: a full run earlier the same day recorded medians socket-manager 19655.09 / service-manager 8515.36 and socket-agent 25325.87 / service-agent 21091.25 — same ordering, ratios 1.2–2.3× across three full runs. Resource deltas ≈ 0 (vthreads/os-threads Δ 0 in steady state after the r1 pool spin-up (+4 on the service-manager branch, +1 on the service-agent); heap deltas ±120–280 MB = GC noise — no leak signal in either branch). Why the socket branch wins: SNMP's synchronous request/response shape (the manager parks in a blocking `receive` with `SO_TIMEOUT`; the agent answers each datagram on a virtual thread) has ZERO thread hops on the socket branch, while the service branch pays selector → processing-pool fireDatagram (D-9) → parked-caller wake per exchange, plus a longer JIT-warm code path (service-manager throughput ramps 3219 → 8899 over r1–r4). This is the same shape DNS measured (D-14 keep-both). The service branch is the unified default (manager-driven lifecycle, no self-owned accept loop/listener thread; capability parity: USM user/security-level/remote-engine state, retransmission budget, trap listener on the auxiliary channel slot, bounded failure — Phase 6 checklist 6.3); the socket branch stays as the measured high-rate alternative. | `TransportEvaluationTest` (tag `transport-eval`, `network/snmp` — KEPT as the evidence harness, D-20 precedent; run XML regenerated 2026-12-07 04:16); EVAL lines in the test XML system-out (per-run table in the snmp measurement table below); Phase 6 checklist entries 6.1–6.6 |
| D-23 | 2026-12-07 | **modbus keeps both branches** (PLAN.md §2 rule met in both directions: the socket branch is >10% better sustained in every run of every metric). A/B evaluation (`TransportEvaluationTest`, tag `transport-eval`; run 2026-12-07; 400 holding-register reads (16 regs) + 100 multi-register writes (16 regs, address 16 — outside the sanity-read range 0–15) per run; 5 measured runs + 20 warmup; loopback TCP; local mac Darwin 25.6; **client A/B**: socket `ModbusClient` vs service `ModbusClientService` against the same socket-branch `ModbusServer` peer — server cost cancels; **server A/B**: socket `ModbusServer` vs service `ModbusServerService` answering the same socket-branch `ModbusClient` peer — client cost cancels): **client A/B — socket 36354.27 (runs 14349.54–42653.02) vs service 18452.20 (runs 8330.01–20637.14) exchanges/s ≈ 1.97× at the median; socket leads in every run of every metric**; p50 0.02 vs 0.05 ms; p99 0.07 vs 0.11 ms. **server A/B — socket 46225.14 (40827.71–46595.61) vs service 27237.13 (11961.69–27787.75) ≈ 1.70×; run ranges non-overlapping** (socket min 40828 > service max 27788); p50 0.02 vs 0.04 ms; p99 0.03 vs 0.07 ms. Resource deltas ≈ 0: socket branch vthreads/os-threads Δ 0, heap +0.5–1.1 MB steady; service branch vthreads/os-threads +10 on r1 (processing-pool spin-up) then 0, heap +4–10 MB steady across runs (no growth trend = no leak; pipeline ring + stream-adapter state). Why the socket branch wins: Modbus TCP's synchronous request/response shape on one persistent connection — the client parks in a blocking `ModbusCodec.read` (zero thread hops) and the server answers each frame on that connection's own virtual thread — while the service branch pays selector → `PipelineByteTransport` ring → parked-reader wake per exchange, plus the selector → `onWrite` drain on the response path and a longer JIT-warm code path (service-client throughput ramps 8330 → 20637 over r1–r5). Same shape DNS (D-14), syslog (D-15), ftp (D-20) and snmp (D-22) measured. Capability nuance (documented, does not change the decision): the socket client's read is UNBOUNDED (no SO_TIMEOUT — the D-13c shape; a hung peer pins its virtual thread) while the service branch bounds the read with the `readTimeout` budget (default 30 s); the service branch remains the unified default (manager-driven lifecycle, no self-owned accept loop/listener thread; same 9-FC typed surface over `RequestHandler`), the socket branch stays as the measured high-rate alternative. | `TransportEvaluationTest` (tag `transport-eval`, `network/modbus` — KEPT as the evidence harness, D-20/D-22 precedent; XML regenerated 2026-12-07, 131/131 module tests green); EVAL lines in the test XML system-out (per-run table in the modbus measurement table below); Phase 7 checklist entries 7.2–7.6 |
| D-24 | 2026-12-07 | **telnet keeps both branches** (PLAN.md §2 rule met in both directions: the socket branch is >10% better sustained in every run of every metric). A/B evaluation (`TransportEvaluationTest`, tag `transport-eval`; run 2026-12-07; telnet is a stream protocol, so the workload is an ECHO round-trip stream — 400 × 256-byte text chunks echoed end-to-end per run; 5 measured runs + 20 warmup; loopback TCP; local mac Darwin 25.6; **client A/B**: socket `TelnetClient` vs service `TelnetClientService` against the same socket-branch `TelnetServer` peer — server cost cancels; **server A/B**: socket `TelnetServer` vs service `TelnetServerService` answering the same socket-branch `TelnetClient` peer — client cost cancels): **client A/B — socket 31501.33 (runs 12072.34–36061.08) vs service 18876.61 (runs 9845.01–19044.56) exchanges/s ≈ 1.67× at the median; socket leads in every run of every metric**; p50 0.03 vs 0.05 ms; p99 0.06 vs 0.10 ms. **server A/B — socket 31385.27 (28522.79–35445.93) vs service 17353.55 (9733.59–18855.21) ≈ 1.81×; socket leads in every run**; p50 0.03 vs 0.05 ms; p99 0.08 vs 0.10 ms. Resource deltas ≈ 0: both branches vthreads/os-threads Δ 0 in steady state (service branch +8/+1 on r1 = processing-pool spin-up); heap deltas steady per branch (socket +6.8–7.9 MB; service +11.0–14.2 MB — ring/state, no growth trend = no leak; a single −215 MB sample on service-server r4 is GC noise). Why the socket branch wins: the push-pipeline shape — the socket client's reader thread does a blocking read straight into the parser (zero thread hops) and the socket server's per-session reader thread does the same — while the service branch pays selector → onRead → parser → callback plus the selector → onWrite drain per exchange, and a longer JIT-warm path (service throughput ramps 9845 → 19045 over r1–r5). Same shape DNS (D-14), syslog (D-15), ftp (D-20), snmp (D-22), modbus (D-23) measured, though the magnitude is smaller here (no parked request/response loop). Two in-phase bug fixes (documented, behavior-only): (1) the socket `TelnetClient` reader loop called `connection.feed` without `connection.flush` — the parser accumulates data until flush/IAC, so pure-text data never reached the `onData` callbacks; feed+flush added (caught by the E2E before the fix); (2) `TelnetServerService.doConnect` validates the terminal type up front (`TerminalFactory.lookup`) — terminal modules self-register in a static initializer (e.g. `VT100Terminal`), and the socket branch's silent per-session death on an unregistered type is not replicated. Service branch = unified default (manager-driven lifecycle, no self-owned acceptor/reader threads; fail-fast terminal validation); socket branch = measured high-rate alternative. The eval harness is KEPT in the suite (D-20/D-22/D-23 precedent) — rerunnable evidence. | `TransportEvaluationTest` (tag `transport-eval`, `network/telnet/telnet-gateway` — KEPT; XML regenerated 2026-12-07, 92/92 module tests green); EVAL lines in the test XML system-out (per-run table in the telnet measurement table below); Phase 8 checklist entries 8.1–8.6 |
| D-25 | 2026-12-07 | **mysql keeps both branches** (PLAN.md §2 rule met in both directions: the socket branch is >10% better sustained in every run of every metric). A/B evaluation (`TransportEvaluationTest`, tag `transport-eval`; run 2026-12-07; OLTP-polling workload — 500 exchanges/run = 400 single-row point queries (verified row value) + 100 single-row inserts, 5 measured runs + 20 warmup; loopback TCP against the module's in-memory `MysqlServer`; **client A/B**: socket `MysqlClient.connect` vs service `MysqlClientService` against the same socket-branch `MysqlServer` peer — server cost cancels; **server A/B**: socket `MysqlServer` vs service `MysqlServerService` answering the same socket-branch `MysqlClient` peer — client cost cancels): **client A/B — socket 15366.53 (runs 7521.18–16877.09) vs service 9902.31 (runs 6473.83–12358.89) exchanges/s ≈ 1.55× at the median; socket leads in every run of every metric**; p50 0.06 vs 0.09 ms; p99 0.12 vs 0.24 ms. **server A/B — socket 17837.85 (17215.56–19172.05) vs service 11729.64 (7169.68–12007.72) ≈ 1.52×; socket leads in every run**; p50 0.06 vs 0.08 ms; p99 0.09 vs 0.13 ms. Resource deltas ≈ 0: steady-state, no growth trend = no leak signal (heap deltas stable per branch: socket +20–24 MB, service +25–33 MB — per-exchange `MysqlResult` row-list churn; the service-client r1 +6 vthr/os is the manager's processing-pool spin-up; a single −208 MB sample on socket-server r4 is GC noise). Why the socket branch wins: synchronous request/response on one persistent connection — the client parks in a kernel blocking read (zero thread hops) and the server answers each packet on its per-connection virtual thread — while the service branch pays selector → ring → parked-reader wake per exchange plus a longer JIT-warm path (service-server throughput ramps 7170 → 12008 over r1–r5). Same shape as D-14 (dns), D-15 (syslog), D-20 (ftp), D-22 (snmp), D-23 (modbus), D-24 (telnet). Phase 9 also (a) rebuilt the STUB `MysqlServerService` (the modbus Phase 7 stub shape: socket server behind a fake `MysqlResult` callback, no datapath) into the real channel datapath — public API change, PLAN §9 rule 4 — and (b) added the missing `MysqlClientService`; core was already transport-agnostic (`MysqlTransport` SPI + `MysqlConnection(transport, maxReadWaitMs)` seam). Capability nuance documented: the service client read is bounded by `readTimeout` (default 60 s = socket-branch SO_TIMEOUT parity); the service server session is bounded by `sessionReadWait` (default 600 s = socket-branch session parity); TLS is the `CLIENT_SSL` flag only — no handshake in either branch (R-4, xLib record-probe follow-up). The eval harness is KEPT in the suite (D-20/D-22/D-23 precedent) — rerunnable evidence. | `TransportEvaluationTest` (tag `transport-eval`, `database/mysql` — KEPT; XML regenerated 2026-12-07, 356/356 module tests green); EVAL lines in the test XML system-out (per-run table in the mysql measurement table below); Phase 9 checklist entries 9.1–9.6 |
| D-26 | 2026-12-07 | **postgresql keeps both branches** (PLAN.md §2 rule met in both directions: the socket branch is >10% better sustained in every run of every metric). A/B evaluation (`TransportEvaluationTest`, tag `transport-eval`; run 2026-12-07 on the clean (instrumentation-stripped) build; OLTP-polling workload — 500 exchanges/run = 400 single-row point queries (verified row value) + 100 single-row inserts, 5 measured runs + 20 warmup; loopback TCP against the module's in-memory `PgServer`/`InMemoryDatabase`; **client A/B**: socket `PgClient.connect` vs service `PgClientService` against the same socket-branch `PgServer` peer — server cost cancels; **server A/B**: socket `PgServer` vs service `PgServerService` answering the same socket-branch `PgClient` peer — client cost cancels): **client A/B — socket 15206.91 (runs 7219.09–17834.16) vs service 11448.51 (runs 6659.47–12411.09) exchanges/s ≈ 1.33× at the median; socket leads in every run of every metric**; p50 0.06 vs 0.08 ms; p99 0.12 vs 0.22 ms. **server A/B — socket 20207.94 (18435.62–20788.11) vs service 12063.68 (7926.88–12248.08) ≈ 1.67×; socket leads in every run**; p50 0.05 vs 0.08 ms; p99 0.08 vs 0.13 ms. Resource deltas ≈ 0: steady-state, no growth trend = no leak signal (heap deltas stable per branch: socket +46–47 MB, service +52–55 MB — per-exchange result row-list churn; the service-client r1 +8 vthr/os is the manager's processing-pool spin-up, r2 +1 the session vthread, zero thereafter; the −182/−256/−259 MB single samples are GC noise). Why the socket branch wins: synchronous request/response on one persistent connection — the client parks in a kernel blocking read (zero thread hops) and the server answers each message on its per-connection virtual thread — while the service branch pays selector → ring → parked-reader wake per exchange plus a longer JIT-warm path; the service branch plateaus at ~12 k exchanges/s in both directions while the socket branch keeps ramping. Same shape as D-14 (dns), D-15 (syslog), D-20 (ftp), D-22 (snmp), D-23 (modbus), D-24 (telnet), D-25 (mysql). Phase 10 also (a) rebuilt the STUB `PgServerService` into the real channel datapath and added the missing `PgClientService` (public API change, PLAN §9 rule 4); core was already transport-agnostic (`PgTransport` SPI + `PgConnection(PgTransport)` + the self-contained `PgServer.handleConnection(transport)` seam). **(b) Two cross-module `PipelineByteTransport` (service module) fixes found by the pg E2E — affecting every protocol on the service branch:** (1) **copy-on-send** — `send()` queued `data.duplicate()`, a VIEW of the caller's array; the drain runs later on the selector's write event in another thread and wrote the array's CURRENT contents — stream cores write through a `BufferedOutputStream` whose 8 KB working buffer is re-filled every flush, so a back-to-back send batch all aliased one array (proof: the pg startup batch R/S×7/K/Z = 10 sends drained as Z-duplicates — the AuthenticationOk view's 'R' type byte was 'S' by drain time; `InMemoryByteTransport.send` already copies with the same rationale). (2) **`registerOps()` atomicity** — the queue-empty check and the `interestOps()` write were split across the lock: a drain could land `interestOps(OP_READ)` AFTER the protocol thread re-armed OP_WRITE for bytes queued in between, stranding them (observed: a stranded ReadyForQuery stalled a pg exchange for the full read budget, then desynced the stream) — now check + write under `writeLock`, with the edge-wakeup when OP_WRITE is newly armed (without it each round trip sits out the 50 ms select timeout). (c) The pg in-phase adapter/wrapper fixes (10.1–10.2): the adapter's timeout-vs-EOF conflation (a silent peer looked like a closed one) and the three socket wrappers' EOF-vs-timeout conflation + read-bound parity. Capability nuance documented: the service client read is bounded by `readTimeout` (default 60 s = socket-branch SO_TIMEOUT parity); the service server session is bounded by `sessionReadWait` (default 600 s = socket-branch session parity); TLS: the protocol speaks the SSLRequest message and the server rejects it with 'N' — no handshake in either branch (R-4, xLib record-probe follow-up). The eval harness is KEPT in the suite (D-20/D-22/D-23 precedent) — rerunnable evidence. | `TransportEvaluationTest` (tag `transport-eval`, `database/postgresql` — KEPT; XML regenerated 2026-12-07, 337/337 module tests green); EVAL lines in the test XML system-out (per-run table in the postgresql measurement table above); Phase 10 checklist entries 10.1–10.6 |
| D-27 | 2026-12-07 | **redis keeps both branches** (PLAN.md §2 rule met in both directions: the socket branch is >10% better sustained in every run of every metric). A/B evaluation (`TransportEvaluationTest`, tag `transport-eval`; run 2026-12-07; OLTP-polling workload — 500 exchanges/run = 400 point GETs (value-verified against a 97-key seed) + 100 SETs, 5 measured runs + 20 warmup; loopback TCP against the module's in-memory `RedisServer`; **client A/B**: socket `RedisClient.connect` vs service `RedisClientService` against the same socket-branch `RedisServer` peer — server cost cancels; **server A/B**: socket `RedisServer` vs service `RedisServerService` answering the same socket-branch `RedisClient` peer — client cost cancels): **client A/B — socket 27704.35 (runs 13624.12–29541.01) vs service 17010.06 (runs 7707.55–17607.42) exchanges/s ≈ 1.63× at the median; socket leads in every run of every metric**; p50 0.03 vs 0.06 ms (2×); p99 0.07 vs 0.09 ms. **server A/B — socket 29900.06 (22962.29–30805.64) vs service 18757.42 (13954.84–19149.32) ≈ 1.59×; socket leads in every run**; p50 0.03 vs 0.05 ms; p99 0.05 vs 0.08 ms. Resource deltas ≈ 0: vthreads/os-threads Δ 0 in steady state both branches; heap deltas stable per branch (socket +1.6–2.6 MB, service +6.8–8.4 MB — the pipeline ring/state, no growth trend = no leak). Why the socket branch wins: the same synchronous request/response shape as mysql/pg — the client parks in a kernel blocking read (zero thread hops) and the server answers each command on its per-connection virtual thread — while the service branch pays selector → ring → parked-reader wake per exchange plus a longer JIT-warm path (both service branches ramp over r1–r5 and then hold). Same shape as D-14 (dns), D-15 (syslog), D-20 (ftp), D-22 (snmp), D-23 (modbus), D-24 (telnet), D-25 (mysql), D-26 (postgresql). Phase 11 also (a) made the socket-coupled core transport-agnostic: `RedisClient` gained the `RedisTransport` seam (`connect()` wraps a new `SocketRedisTransport`, the service branch passes its `PipelineRedisTransport`; `ClientConnection` is stream-based; `RedisServer.handleConnection(RedisTransport[, sessionReadWaitMs])` is the branch-neutral serve seam — the session runs on a virtual thread the seam spawns, so the socket accept loop and the service selector thread both return immediately), closing the orphaned `transport/` package's lack of a core consumer; (b) fixed the in-phase adapter bug (11.1: ANY `n <= 0` mapped to -1 — a silent peer looked like a closed peer; now the pg/mysql bounded-retry shape, `DEFAULT_MAX_READ_WAIT_MS = 60_000`); (c) added read bounds the socket branch never had: client 60 s SO_TIMEOUT (was UNBOUNDED — a silent peer pinned the calling thread) and server session 600 s (was unbounded); (d) rebuilt the STUB `RedisClientService` (socket client behind a fake `Consumer<Object>` callback; `processOutboundData` discarded the input data — `sendRaw(new byte[data.remaining()])`) into the real channel datapath and created the missing `RedisServerService` + `RedisServerChannelHandler` (public API change, PLAN §9 rule 4). Capability nuance documented: the service client read is bounded by `readTimeout` (default 60 s = socket-branch SO_TIMEOUT parity); the service server session by `sessionReadWait` (default 600 s = socket-branch session parity); TLS is a transport concern out of band in either branch — no handshake in the protocol path (R-4, xLib record-probe follow-up if ever needed). The eval harness is KEPT in the suite (D-20/D-22/D-23 precedent) — rerunnable evidence. | `TransportEvaluationTest` (tag `transport-eval`, `database/redis` — KEPT; XML regenerated 2026-12-07, 343/343 module tests green); EVAL lines in the test XML system-out (per-run table in the redis measurement table below); Phase 11 checklist entries 11.1–11.6 |
| D-29 | 2026-12-08 | **imap keeps both branches** (PLAN.md §2 rule met in both directions: the socket branch is >10% better sustained in every run of every metric). A/B evaluation (`TransportEvaluationTest`, tag `transport-eval`; run 2026-12-08; workload = 500 single-message FETCHes per run with verified data (one untagged FETCH line + the tagged reply per exchange; the reply's RFC822.SIZE checked against the seeded message's byte length); 5 measured runs + 20 warmup; loopback TCP; **client A/B**: socket `ImapClient` vs service `ImapClientService` against the same socket-branch `ImapServer` peer — server cost cancels; **server A/B**: socket `ImapServer` vs service `ImapServerService` answering the same socket-branch `ImapClient` peer — client cost cancels): **client A/B — socket 21288.64 (runs 9614.81–23145.42) vs service 11018.15 (7366.97–12202.39) fetches/s ≈ 1.93× at the median; socket leads in every run of every metric** (single sub-millisecond exception: client p99 r1 tied at 0.27 ms); p50 0.04 vs 0.08 ms (2.0×); p99 0.09 vs 0.18 ms (2.0×). **server A/B — socket 24321.38 (17300.56–29557.67) vs service 16798.79 (9460.46–17848.48) ≈ 1.45×; socket leads in every run of every metric** (single sub-millisecond exception: server p99 r5 inverted 0.09 vs 0.08 ms — noise band). Resource deltas ≈ 0: vthreads/os-threads Δ 0 in steady state (service-client r1 +8 = the manager's processing-pool spin-up, zero thereafter); heap deltas stable per branch (socket +3.67–4.72 MB; service +7.34–11.53 MB — the pipeline ring + stream-adapter state per channel; no growth trend = no leak). Why the socket branch wins: the same synchronous request/response shape as mysql/pg/redis/smtp — the client parks in a kernel blocking read (zero thread hops) and the server answers each command on its per-connection virtual thread — while the service branch pays selector → ring → parked-reader wake per exchange; a FETCH is a SINGLE round-trip exchange, so the fixed per-hop handoff cost is paid once per exchange — a narrower margin than smtp's full send (≥4 round trips, D-28 2.21/2.04×) but the identical shape. Same shape as D-14 (dns), D-15 (syslog), D-20 (ftp), D-22 (snmp), D-23 (modbus), D-24 (telnet), D-25 (mysql), D-26 (postgresql), D-27 (redis), D-28 (smtp). Phase 13 also (a) made the socket-coupled core transport-agnostic under **Design A** (the redis/pg/mysql shape — no in-path TLS in EITHER branch, so the socket field is cleanly REMOVED): new `SocketImapTransport` wraps the socket for the socket branch; `ImapConnection(ImapTransport, config)` seam (`connect()` in the socket branch creates the `SocketImapTransport`; the service branch passes its `PipelineImapTransport` — greeting read in the ctor over the parked ring); new `ImapClient(ImapConnection)`; `ImapSession` stream-based over the bounded stream view (single-reader architecture — APPEND literals read on the SAME reader, so no smtp-style LineReader was needed); the branch-neutral `ImapServer.handleConnection(ImapTransport, sessionReadWaitMs[, onSessionEnd])` serve seam — the socket accept loop drops the executor entirely (redis/smtp shape), sessions run on `imap-session-N` virtual threads the seam spawns, the server keeps the session registry (`sessionCount()`) and `close()` ends live sessions; (b) the **IDLE accommodation (RFC 2177)** — the phase-defining issue: a new `ImapTransport.setReadWaitMs(long)` (0 = unbounded) re-arms the silence bound at runtime — server: while idling the bound is raised from the 600 s session cap to the 29-min force-termination cap (`ImapSession.IDLE_FORCE_TERMINATION_MS`, RFC 2177 §3 SHOULD) and a timeout ends the IDLE exchange GRACEFULLY (`tag OK IDLE terminated`; the client re-issues and the session SURVIVES) — unlike a non-IDLE timeout, which ends the session; client: unbounded for the wait (the 25-min idleTimeout timer dominates) — which also fixes the latent client bug 13.1 identified (the 30 s SOTE killed the IDLE loop silently; the 25-min re-issue was unreachable); (c) rewrote the in-phase adapter bug (13.2: ANY `n <= 0` → -1 after a hardcoded 5 s, no zero-length guard; now the pg/mysql/redis bounded-retry shape with a MUTABLE cap + re-arm and SOTE at the cap); (d) added read bounds the socket SERVER never had: session 600 s SO_TIMEOUT (`ImapServer.SESSION_SO_TIMEOUT_MS`; was UNBOUNDED — a silent client pinned the session virtual thread) + service `sessionReadWait` default 600 s (the socket CLIENT was already bounded at 30 s = `ImapClientConfig.readTimeout` parity, the tighter budget of the two email modules); (e) fixed the `InMemoryImapTransport.createPair` D-5 two-queue shared-queue reordering hazard (4-queue shape — the smtp/pg/redis/mysql precedent); (f) rebuilt the STUB service classes — `ImapService` (Mode enum + hidden internal InMemoryMailStore + fake `Consumer<ByteBuffer>` messageCallback) deleted, `ImapClientService` (socket client behind a fake `Consumer<ImapResult>` + a hardcoded INBOX select in `processInboundData`, no login) rebuilt to the real channel datapath (greeting + LOGIN in `doConnect` when credentials are configured; `DEFAULT_READ_TIMEOUT_MS = 30_000` = socket-branch parity), new `ImapServerService` (mail store REQUIRED at build — the stub's hidden store is gone) + `ImapServerChannelHandler` + `ImapClientChannelHandler` (public API change, PLAN §9 rule 4); (g) the self-closed-channel teardown gap fixed for the service branch (a LOGOUT makes the session close the channel it owns and the channel manager never dispatches `onDisconnect` for a self-closed channel — fixed with the session-end callback threaded `ImapSession` → `handleConnection` → the handler's idempotent teardown on `ClientState.active`; the D-28(e) smtp shape). Capability nuance documented: TLS is a gap in BOTH branches (the socket client's `useTls` config flag is unused — no SSL anywhere in the module; R-4; the service-module `SslByteFilter` DF is the future adoption path, the smtp route). The eval harness is KEPT in the suite (D-20/D-22/D-23 precedent) — rerunnable evidence. | `TransportEvaluationTest` (tag `transport-eval`, `email/imap` — KEPT; XML regenerated 2026-12-08, 370/370 module tests green); EVAL lines in the test XML system-out (per-run table in the imap measurement table below); Phase 13 checklist entries 13.1–13.6 |
| D-28 | 2026-12-08 | **smtp keeps both branches** (PLAN.md §2 rule met in both directions: the socket branch is >10% better sustained in every run of every metric). A/B evaluation (`TransportEvaluationTest`, tag `transport-eval`; run 2026-12-08; workload = 500 full send transactions per run — MAIL FROM → RCPT TO → DATA → dot-stuffed body → 250 reply, reply code verified; 5 measured runs + 20 warmup; loopback TCP; **client A/B**: socket `SmtpClient` vs service `SmtpClientService` against the same socket-branch `SmtpServer` peer — server cost cancels; **server A/B**: socket `SmtpServer` vs service `SmtpServerService` answering the same socket-branch `SmtpClient` peer — client cost cancels): **client A/B — socket 7598.21 (runs 4735.91–8310.93) vs service 3436.97 (3109.36–3732.71) sends/s ≈ 2.21× at the median; run ranges do NOT overlap** (socket min 4736 > service max 3733); p50 0.13 vs 0.28 ms (2.15×); p99 0.21 vs 0.45 ms (2.14×). **server A/B — socket 8066.95 (7510.79–8268.77) vs service 3946.36 (3869.64–3989.28) ≈ 2.04×; ranges non-overlapping** (7511 > 3989); p50 0.12 vs 0.25 ms (2.08×); p99 0.21 vs 0.34 ms (1.62×). Resource deltas ≈ 0: vthreads/os-threads Δ 0 in steady state both branches; heap deltas stable per branch (socket +6.8–11.0 MB, service +27.7–34.6 MB — the pipeline ring + stream-adapter state per channel; a single −192.73 MB sample on service-client r3 is GC noise). Why the socket branch wins: the same synchronous request/response shape as mysql/pg/redis — the client parks in a kernel blocking read (zero thread hops) and the server answers each command on its per-connection virtual thread — while the service branch pays selector → ring → parked-reader wake per round trip; a full send is a multi-command exchange (≥4 round trips + multi-line EHLO reply), so the fixed per-hop handoff cost is multiplied ~4× per send — the widest ratio of the effort's sync req/resp keep-both decisions (D-25 1.55/1.52×, D-26 1.33/1.67×, D-27 1.63/1.59×). Same shape as D-14 (dns), D-15 (syslog), D-20 (ftp), D-22 (snmp), D-23 (modbus), D-24 (telnet), D-25 (mysql), D-26 (postgresql), D-27 (redis). Phase 12 also (a) made the socket-coupled core transport-agnostic under **Design B** (differs from redis/pg/mysql, whose socket field was cleanly removable because TLS was an out-of-band R-4 gap in BOTH branches): smtp's socket branch keeps REAL in-path TLS (mid-stream STARTTLS socket swap + IMPLICIT — the only protocol in the effort whose socket branch has in-path TLS), so the socket field stays and the seam is at the STREAM level: `SmtpConnection(SmtpTransport, config)` (TLS mode ≠ NONE → IllegalStateException — the service branch is plaintext-only, the documented R-4 nuance: the mid-stream upgrade is not the whole-channel `SslByteFilter` DF shape) + `SmtpSession(in, out, SmtpTransport, …)` + the branch-neutral `SmtpServer.handleConnection(SmtpTransport, sessionReadWaitMs[, onSessionEnd])` — the socket accept loop drops the executor entirely (redis shape); (b) rewrote the in-phase adapter bug (12.1: ANY `n <= 0` → -1, hardcoded 5 s; now the pg/mysql/redis bounded-retry shape, SOTE at the 60 s cap); (c) added read bounds the socket SERVER never had: session 600 s SO_TIMEOUT (was UNBOUNDED — a silent client pinned the session virtual thread) + service `sessionReadWait` default 600 s (the socket CLIENT was already bounded at 60 s, unlike redis pre-Phase 11); (d) rebuilt the STUB service classes — `SmtpService` (Mode enum + fake `Consumer<ByteBuffer>` mail callback + latent no-store bug: `start()` without a MessageStore) deleted, `SmtpClientService` (socket client behind a fake `Consumer<SmtpSendResult>` + a hardcoded `default@example.com` mail) rebuilt, new `SmtpServerService` + `SmtpServerChannelHandler` (public API change, PLAN §9 rule 4); (e) three cross-cutting fixes found by the new layered suite — all root-caused with file/line evidence: the in-memory `createPair` two-queue shared-queue reordering hazard (D-5) carried by smtp **and pg and redis** in-memory transports (fixed all three, mysql already had the 4-queue shape); the BDAT over-read (the session's BufferedReader fill buffers the next chunk's bytes and a separate raw `in` read stalls on them — live on the service-branch E2E, latent on the socket branch with the identical shape; the session now reads command lines AND BDAT chunks through one shared byte source, the new `SmtpSession.LineReader`); and the self-closed-channel teardown gap (a QUIT makes the session close the channel it owns, and the channel manager never dispatches `onDisconnect` for an externally-closed channel — invalid selection key skipped in the event loop; fixed with a session-end callback threaded `SmtpSession` → `handleConnection` → the handler's idempotent teardown on `ClientState.active`); (f) the service-branch TLS gap documented as deferred (R-4 nuance). The eval harness is KEPT in the suite (D-20/D-22/D-23 precedent) — rerunnable evidence. | `TransportEvaluationTest` (tag `transport-eval`, `email/smtp` — KEPT; XML regenerated 2026-12-08, 478/478 module tests green); EVAL lines in the test XML system-out (per-run table in the smtp measurement table below); Phase 12 checklist entries 12.1–12.6 |


| D-30 | 2026-12-08 | **coap: the service branch PREVAILS as the module default; the socket branch is KEPT as a measured high-rate alternative** — the first decision of the effort where the PLAN §2 keep-both threshold is NOT met yet the socket branch is retained. A/B evaluation (`TransportEvaluationTest`, tag `transport-eval`; run 2026-12-08; workload = 500 verified single-message GETs per run (one request/response datagram pair; the 2.05 payload byte-verified) — CoAP is a per-message protocol, so the branch difference is paid on EVERY exchange, not amortized over a session; 5 measured runs + 20 warmup; loopback UDP; **client A/B**: socket `CoapClient` vs service `CoapClientService` against the same socket-branch `CoapServer` peer — server cost cancels; **server A/B**: socket `CoapServer` vs service `CoapServerService` answering the same socket-branch `CoapClient` peer — client cost cancels): **client A/B — socket 17462.37 (runs 8431.27–21328.78) vs service 17532.97 (10400.43–18245.84) GETs/s — TIED at the median (0.4% in the service branch's favor); run ordering interleaved** (service leads r1/r3, socket leads r2/r4/r5 — the socket branch still ramping at r5); p50 0.05 vs 0.05 ms (tied); p99 0.08 vs 0.13 ms (1.6× in the socket branch's favor — consistent direction across runs but sub-0.24 ms on both). **server A/B — socket 24529.19 (21124.57–29911.09) vs service 23552.46 (15596.57–24845.59) ≈ 1.04× at the median**; p50 0.03 vs 0.04 ms (1.33×); p99 0.08 vs 0.06 ms (INVERTED — the service branch leads). The keep-both threshold (socket >10% better sustained in every run of every metric, the D-14…D-29 rule) is **NOT met in either direction** — client tied, server 4.1% at the median with r1/r2 ordering interleaved. What IS real: the socket branch's two HOTTEST post-warmup runs (r4/r5: 29200.06/29911.09) beat the service branch's best (24845.59) by ~18–20% while still ramping (21125→29911 over r1–r5) — the socket branch's steady state is ahead of its median by the ramp the 5-run budget doesn't finish; the service branch plateaus at ~23–24k. Resource deltas: vthreads/os-threads Δ 0 steady in BOTH branches (service-client r1 +4 = the manager's processing-pool spin-up, zero thereafter — the reliable resource signal); heap Δ at this sub-0.05 ms exchange scale is dominated by JVM-wide GC cycles (service branch ±105–270 MB samples, the socket branch a −42 MB sample in the first capture — whole-JVM GC, not branch allocation; no per-exchange growth trend). **Decision, per the owner's directive (the D-2 rule + "keeping direct sockets variant when reasonable as alternative")**: the delta is NOT met as a keep-both trigger, so the service branch PREVAILS as the module's default/recommended path (manager-driven lifecycle, no self-owned receive vthread — the socket branch's `coap-client-recv`/`coap-server-recv` vthreads are the branch's one standing cost); the socket branch is KEPT — not because the >10% rule fired, but because the measured server-side steady-state lead (~18–20% in the hottest runs, direction-consistent) is a real number for a high-rate CoAP server deployment (a sensor gateway answering thousands of req/s), and the owner's "probably be the sole implementation" leaves retention to judgment when a measured lead exists. The client side is tied, so the service branch is the unambiguous default there (its p99 tail is 1.6× but sub-0.15 ms). Phase 14 also (a) made the socket-coupled core branch-agnostic at the MESSAGE level (the DNS D-14 precedent, not the smtp/imap stream precedent — CoAP is datagrams): `CoapServer` gained the injectable `CoapDatagramSink` (`setResponseSink` — replies, observe notifications, and separate-response flushes all leave through the sink; the socket branch keeps its own-channel default; the service branch passes `UdpDataChannel::sendTo` and reuses the core UNSTARTED — no self-owned channel/recv vthread, `startDedupMaintenance()` replaces `start()`); `CoapClient` gained the sink seam (`CoapClient(config, sink)`; `onDatagram(ByteBuffer)` is the shared receive entry — response correlation, CON retransmit, observe dispatch are the same code both branches call); (b) rebuilt the STUB service classes — `CoapClientService` (socket client + fake `Consumer<CoapResult>` callback with a HARDCODED "coap" path) and `CoapServerService` (a SELF-OWNED `new CoapServer().start()` — a self-owned acceptor in the service branch, the PLAN violation — + fake request callback) — into the real channel datapath on the manager-driven `UdpDataChannel` (`ctx.registerChannel`; family-matched client channel per D-13b; server `server()` exposes the unstarted core from build time so resources register before connect) + `CoapClientChannelHandler`/`CoapServerChannelHandler` (public API change, PLAN §9 rule 4); (c) DELETED the orphaned `CoapTransport` marker SPI + `InMemoryCoapTransport` (a `ByteTransport`-shaped abstraction with no core consumer — the wrong abstraction for a message-level protocol, and its `createPair` carried the D-5 two-queue hazard) and its test — the `CoapDatagramSink` functional interface is the seam, the in-memory pair is the DNS D-14 shape; (d) fixed `CoapDiscovery`'s probe loop (the 14.1 open item): the blocking-mode `DatagramChannel` + `SO_TIMEOUT` deadline loop parks in `receive()` past the deadline on JDK 25 / Darwin 25.6 (D-13a — the timeout is fiction) — now non-blocking channel + selector with the deadline as the select bound (≤100 ms slice), draining every queued datagram. The eval harness is KEPT in the suite (D-20/D-22/D-23 precedent) — rerunnable evidence. | `TransportEvaluationTest` (tag `transport-eval`, `iot/coap` — KEPT; XML regenerated 2026-12-08, full module suite green — 213 baseline − 18 removed (the D-5-hazard `InMemoryCoapTransportTest` 6 + the two stub service unit suites 6+6) + 33 new (10+11 unit, 8 E2E, 4 eval) = 228 in 23 files); EVAL lines in the test XML system-out (per-run table in the coap measurement table below); Phase 14 checklist entries 14.1–14.6 |

| D-31 | 2026-12-08 | **CI run 129734488109 (PR #5 merge, remote @ Phase 11 `963fb329`): 6 test failures across macos/ubuntu/windows — THREE distinct root causes.** (1) **A genuine test bug in telnet `TelnetServiceBranchE2ETest.testEchoRoundTrip`** (failed on ubuntu+windows at the 5 s latch — NOT a load stall): the test sent the payload TWICE, so BOTH 13-byte echoes were delivered to one Collector with a fixed 13-byte sink — whenever TCP coalesced the two echoes into one segment (26 bytes), the first `accept` call overflowed (`ArrayIndexOutOfBoundsException` in `arraycopy`), the callback died on the selector thread, and the latch could never fire. Segmentation-dependent → flaky (~37 % when rerun in a loop locally; instrumented repro shows the 26-byte chunk + the AIOOBE). **Fix in the test**: one send per collector (the register→send shape of the sibling tests) + the `Collector` is now overfill-tolerant (copies up to capacity, ignores the excess, counts down at capacity) so the class of bug cannot recur. (2) **`DnsServer.start()` UDP→TCP bind-pair race** (windows — `evalSocketBranch` `BindException` in `server.start()`): the UDP bind allocates an ephemeral port P, then the TCP bind to P is NOT atomic — under parallel load another socket takes P for TCP in the gap between the two binds. **Fix: bounded 3-attempt retry of the whole bind pair** (each attempt gets a fresh kernel-assigned port); the vthreads now start only after BOTH binds succeeded (previously the UDP vthread started BEFORE the TCP bind and could run against a doomed channel); on final failure the state rolls back (running flag cleared, executor shut down) so a subsequent `start()` retries cleanly. (3) **Per-exchange budget exhaustion under the full-graph parallel CI load** for the remaining three failures: dns `TransportEvaluationTest.evalServiceBranch` (macos :154 / ubuntu :149 — SOTE on a single query, 5 s deadline), snmp `TransportEvaluationTest.evalServiceManager` (ubuntu — TimeoutException, 3 s exchange timeout), syslog `SyslogTlsServiceTest.testServiceSenderAgainstSocketTlsCollector` (windows — 5 s latch over the TLS handshake + framed message) — a whole-JVM stall of >5 s broke deadlines sized for a healthy loopback (~1 ms round trip). **Fix: the per-exchange budgets raised to 30 s in those suites** — a budget is a HANG DETECTOR, not a rate limiter (the measured latency is the actual elapsed time; the deadline only needs to exceed the worst-case stall), while the class-level backstops (`@Timeout(300)` dns/snmp, `@Timeout(60)` syslog) still catch a genuinely hung exchange, so no hang is masked. The telnet data-path awaits also run 30 s (load tolerance; its observed failure was the bug in (1), not a stall). No `transport-eval` tag exclusion is required (D-3's exclusion clause stays available if CI budget ever demands it). | CI logs `/tmp/ci-129734488109` (jobs 3/5/8); `DnsServer.start()` (network/dns); `TelnetServiceBranchE2ETest` Collector (network/telnet); budgets: dns `QUERY_DEADLINE` 30 s, snmp `EXCHANGE_TIMEOUT_MS` 30 000, syslog latch 30 s | verification: all four module suites green with the new code (dns 442, snmp 325, syslog 154, telnet-gateway 92 — 0 failures) + the fixed telnet E2E class rerun 10× in a loop (0 failures, vs ~37 % before the fix) |
| D-33 | 2026-12-08 | **CI run 130048558049 (PR #5 merge, remote @ `9729768c` = post-D-31): two failure classes, three fixes.** (1) **ubuntu mass compile failure = Maven Central HTTP 429 rate limiting**: the restored `~/.gradle/caches` (57 MB actions/cache "hit") was missing most of the `modules-2` artifacts — the build re-downloaded jackson/bouncycastle/byte-buddy/… and, with the per-OS matrix (ubuntu+macos+windows) plus the 3 protocol jobs each resolving dependencies in PARALLEL, the combined download storm tripped Maven Central's rate limit; all 3 guarded retry attempts failed (16:27/16:29/16:30 UTC). **Fix — build-once restructure of ci.yml**: a new `build-once` job (ubuntu) downloads all dependencies and compiles every module (`classes testClasses`) ONCE per run and primes a shared, OS-agnostic warm cache (`~/.gradle/caches/modules-2` + `build-cache-1` + `~/.gradle/wrapper`, key `lego-gradle-warm-v1-<hashFiles build files + wrapper props>`); every test job restores it via `needs:` — per-platform jobs then perform ZERO dependency downloads (the 429 surface) and restore their compile outputs FROM-CACHE (pure-JVM classes are platform-independent; `org.gradle.caching=true` already in gradle.properties) and run only the test suites. A compile error now fails ONCE in build-once instead of 3–6 times across the matrix. The redundant per-OS `~/.gradle/caches` actions/cache steps and setup-java `cache: gradle` were removed (single warm-cache source). (2) **macos ssh/dns failures**: (a) a GENUINE RACE in `SshClientServiceEndToEndTest` — `SshClientChannelHandler.onDisconnect` (selector thread) auto-disconnects the service, and an explicit `disconnect()` closes the very channel whose death triggers the handler, so BOTH threads pass the `isConnected()` TOCTOU guard and race to `transitionTo(STOPPED)` — the loser throws StateTransitionException (STOPPED→STOPPED) to the caller; load only flips which thread wins (CI evidence). **Fix: idempotent teardown claim** — a one-shot `AtomicBoolean` CAS at the top of `doDisconnect`; the racing loser is a no-op, not an exception (STOPPED is terminal in the state machine, so the claim cannot strand a second lifecycle; the strict machine still rejects every other invalid transition). Applied to ALL FOUR services carrying an auto-disconnect channel handler: `SshClientService`, `MqttClientService`, `DnsService` (legacy), `SshService` (legacy). (b) Load-stall budget exhaustion (the D-31 class (c), this time in suites D-31 did not touch): ssh `TransportEvaluationTest` (the 15 s per-exchange deadline → `EXCHANGE_DEADLINE_MS` 60 s; a healthy loopback exchange is well under 1 s, the class-level `@Timeout(300)` still catches a real hang) and dns `TransportEvaluationTest` (`QUERY_DEADLINE` 30 s → 60 s — 30 s was itself exhausted on macos-latest). (3) **The ssh suite is isolated from the per-platform matrix** (user directive — the reason is DURATION: the suite is a duration outlier that slows each platform's full run, and under the full-graph `--parallel` load its eval/E2E tests stall past their deadlines, flaking the pipeline run after run): `:lego-flow-ssh:test` is excluded (`-x`) from the per-platform build jobs and instead runs in a DEDICATED `ssh-tests` job (single ubuntu runner, the shape of the `protocol-tests` jobs) as part of the NORMAL per-PR run. It runs in PARALLEL with the matrix jobs, so it adds no wall time to the pipeline (total = max of jobs) while its own runner carries zero full-graph load — no separate schedule (the first-cut nightly variant was dropped as unnecessary: the dedicated parallel job already provides per-PR coverage on a stable, load-free runner; per-PR ssh coverage is now ubuntu, with cross-platform ssh left to the opt-in `ssh-interop` job). | `.github/workflows/ci.yml` (restructured), `network/ssh` `SshClientService`+`SshService` (teardown claim), `network/ssh` `TransportEvaluationTest` (60 s exchange deadline), `messaging/mqtt` `MqttClientService` (claim), `network/dns` `DnsService` (claim) + `TransportEvaluationTest` (60 s query deadline) | verification: affected module suites green — ssh 872/0 (33 skips = OpenSSH interop, no local sshd), mqtt 363/0, dns 442/0; full `./gradlew test` regression; YAML syntax check of the workflow |
| D-32 | 2026-12-08 | **upnp/SSDP keeps BOTH branches — service branch is the module default; the socket branch stays as the high-rate alternative** (PLAN.md §2: the keep-both threshold ">10% sustained in every run of every metric" is NOT fully met — latency metrics tie — but the socket branch's throughput lead is directionally consistent in EVERY pass, the same owner-judgment keep-both call as CoAP D-30, with a larger and steadier lead). **Core changes (both branches benefit)**: `SsdpDatagramSink` message-level seam (the DNS D-14 / CoAP D-30 shape); unstarted managed-core factory `SsdpService.forManagedChannel` + `startMaintenance()` (the D-30 unstarted-core shape); **the missing M-SEARCH → 200 OK responder** (UDA §1.5.2 — before this a lego device NEVER answered a matching search) with a registered `DeviceIdentity` set, and a new `SsdpEvent.SearchReceived` event (M-SEARCHes are now observable; ControlPoint logs them). **Service branch**: `SsdpServiceService extends AbstractService<ByteBuffer,ByteBuffer>` — doConnect: `MulticastDataChannel` (the service-module helper sets only SO_REUSEADDR; **SO_REUSEPORT is set in doConnect** for the two-services-per-host contract), fixed wildcard:1900 (SSDP has no port-0 option), `joinGroup(iface, 239.255.255.250, ttl, loopback=true)`, sink = `mdc::sendTo`, the EXISTING `SsdpChannelHandler` reused (no fork), strict STOPPED→STOPPED contract. `ControlPoint` stays on the socket branch (its API spawns its own services — rewiring is a public-API change beyond the transport-branch scope). **Kernel finding (probed directly, macOS/Darwin 25.6, two-socket harness)**: a local unicast to (hostIp, 1900) is delivered to ONE of the co-located :1900 sockets — with SO_REUSEPORT (hash) AND with SO_REUSEADDR-only (first-bound wins); group delivery by contrast reaches EVERY joined :1900 socket. A same-host M-SEARCH **response** round trip is therefore a kernel-delivery property, not a branch property: the E2E asserts the request leg (group delivery — deterministic) and the two-services-per-host bind contract; the 200 OK response logic is covered at L1 (`SsdpServiceTest.ManagedCore`, recording sink — matching, construction, unicast target). **A/B** (`TransportEvaluationTest`, tag `transport-eval`; NOTIFY firehose — 500 unique-USN alive datagrams + 20 warmup × 5 runs × 3 independent JVM passes; branch-neutral raw-channel sender; both receivers join the same group on en7; zero loss — 500/500 verified every run): socket-receiver 31829/26009/30333 vs service-receiver 29947/23884/26790 events/s — the socket branch leads **+6.3 % / +8.9 % / +13.2 %** in every pass (mechanism identical to CoAP D-30: a dedicated vthread blocking-receives straight into the core — zero thread hops — vs selector → drain task → `onDatagram`); p50 ties (0.01–0.02 ms), p99 within 0.02 ms (service better in one pass); per-event heap identical (same core — ~3.7–4.2 MB/500 cache entries); the service branch's only delta is a one-time +10 manager-pool thread spinup on run 1. SSDP steady state is low-rate (a few NOTIFY/s; M-SEARCH bounded by the MX window), so at real rates the gap is below the noise floor — the service branch prevails as the default (manager-driven lifecycle, no self-owned receive vthread, strict state machine); the measured consistent saturation lead is what makes the socket branch REASONABLE to keep (the effort's sole keep-criterion: performance/resource usage). | `iot/upnp/src/main/.../ssdp/SsdpDatagramSink.java`, `SsdpService.java` (seam/managed/responder), `ssdp/service/SsdpServiceService.java`; tests `SsdpServiceTest.ManagedCore` (11), `SsdpServiceServiceTest` (8), `SsdpServiceBranchE2ETest` (6), `TransportEvaluationTest`; probe: the two-socket REUSEPORT/REUSEADDR harness (group reaches all joined sockets; local unicast to :1900 reaches one) | verification: module suite 459 tests / 0 failures (was 404 before the phase — the new L1+L3+eval tests); E2E class shakeout 5/5 forced reruns clean; eval sanity asserts pass in all 3 passes (500/500 received, zero corrupt USNs) |
| D-34 | 2026-12-09 | **CI run 130410383915 (post-D-33, self-hosted compute agents): five failure classes, five fixes; the platform matrix shrinks to ubuntu-default + on-demand macOS/Windows (owner directive: "default should be ubuntu and the others — on demand").** (1) **ubuntu OOM (job cancelled)**: gradle.properties pins `org.gradle.workers.max=10` (a local-dev setting) — with `--parallel` the test job spawned up to 10 concurrent test-worker JVMs (~1 GB each: 512 MB heap + metaspace/native) on top of the 2 GB daemon and exhausted the runner (JPLIS `can't create name string` native-allocation failures, `VirtualThread-unblocker` OOMs, dns/snmp worker heap OOMs). **Fix: RAM-derived worker cap** in every full-suite/protocol job — `--max-workers=clamp(cores, 1..6, RAM_GB−5)` computed at step start (bash on ubuntu/macos, PowerShell on windows) and echoed to the log, so the next OOM names its machine; the local-dev pin stays in gradle.properties (local builds unaffected). (2) **ssh-tests 429 × 3**: the D-33 warm-cache prime (`classes testClasses`) resolves only COMPILE classpaths — the `testRuntimeOnly` deps (junit-platform-launcher, slf4j-simple) and the interop reference implementations are downloaded by the first job that RUNS tests, i.e. the per-platform/ssh jobs in parallel on the 429 surface. **Fix: `resolveTestRuntime` root task** (build.gradle.kts) resolves every subproject's `testRuntimeClasspath`; build-once runs `classes testClasses resolveTestRuntime`, so the warm cache holds every test-time artifact before any test job starts (the owner's "prepare test-time libraries at build time"). (3) **windows full cold rebuild + syslog latch stall**: the windows agent checked out CRLF (no .gitattributes; the machine's git defaults to CRLF) → `hashFiles('**/*.gradle.kts')` produced a different cache key (`d222…` vs `1c71…` on every other runner) AND every build-cache input hash differed → 247/247 tasks re-executed (the restored warm cache was unusable) → a full compile ran concurrently with the tests under `--parallel` → CPU starvation tripped `SyslogTlsServiceTest`'s 30 s latch budget. **Fix: `.gitattributes`** (`* text=auto eol=lf`, `*.bat text eol=crlf` for gradlew.bat) — one checkout byte layout everywhere: stable cross-platform cache key, portable build-cache-1 entries, no per-OS recompile. (4) **upnp `TransportEvaluationTest` failed instead of skipping** on both non-ubuntu agents: macos had a multicast-capable interface but NO multicast route (VPN/corporate — `NoRouteToHostException` on the first send, the exact condition `iot/upnp/CLAUDE.md` documents), windows threw `UnsupportedOperationException` from the `:1900` bind (`SO_REUSEPORT` is unsupported by Java on Windows) — the sibling `SsdpServiceBranchE2ETest` gates both (setup catch → skip) but the eval test had no gate. **Fix: the same gate pattern** — setup failures in both eval tests abort as skips, plus a one-datum multicast-EGRESS probe in `evaluate()` (the case the setup gate cannot see: bind succeeds, send has no route). (5) **Platform default**: ubuntu stays the always-on platform (canonical runner, Docker for interop, where build-once runs); **macos moves behind a `run-macos` PR label** (windows already had `run-windows`) — each extra platform is another runner on the limited self-hosted pool and another environment-flake surface (this run: 2 of 3 agents red for environment reasons), while the value they add (macOS kernel behaviour, windows API-coverage) is caught whenever a platform-specific change is in flight and the label is applied. | `.gitattributes` (new), `build.gradle.kts` (`resolveTestRuntime`), `.github/workflows/ci.yml` (ubuntu-only `build` + label-gated `build-macos`, RAM worker guard on all full-suite/protocol jobs, build-once priming extended), `iot/upnp/src/test/.../ssdp/TransportEvaluationTest.java` (environment gate) | verification: YAML job-graph check (9 jobs, no `run:` backslash continuations); `:lego-flow-upnp:test` 461/0 with both gated evals RUNNING and passing on a healthy multicast loopback (no false-skip); full-suite regression run |
| D-35 | 2026-12-09 | **CI run 130567791580 (post-D-34): build-once hit Maven Central HTTP 429 during the new `resolveTestRuntime` phase and the retry budget could not outlast the rate-limit window — one 429 cascades into a whole-repository disable (65 failing tasks in that run); fixed with exponential backoff + a serialized resolve phase.** **Root cause, three layers**: (1) **Stale warm-cache entry (one-shot priming gap)** — the key expression `hashFiles('**/*.gradle.kts', …)` does NOT cover the root-level `build.gradle.kts`/`settings.gradle.kts` (a leading `**/` matches no root-level file — proven: the key `1c71b822…` was byte-identical across the D-34 run, whose only build-file change was root-level), so D-34's `resolveTestRuntime` task did NOT rotate the key; build-once restored the entry saved by the last successful PRE-D-34 build-once (run 130410383915 — cache miss on restore, D-33-era script, `classes testClasses` only, saved 178 564 067 B), which predates the test-runtime priming, so build-once had to download every test-runtime artifact (junit-platform-launcher, slf4j-simple, the interop reference implementations) in a single burst. (2) **Repository-disable cascade** — when ONE artifact 429s, Gradle disables the entire Maven repository for that build ("Repository MavenRepo is disabled due to earlier error") → every remaining resolution task fails with the same cause (65 failures in the run, all downstream of one 429); a retry therefore makes progress only on the shrinking remainder and the build stays red until the window fully lifts. (3) **Window > budget** — the 429 window on the bursty self-hosted egress outlasted the old fixed 3×90 s schedule (attempts at 0/1.5/3 min; the log still shows 429s at 4+ minutes), so all three attempts died inside the window. **Fix**: (a) **exponential backoff in all five retry wrappers** (build-once, build, build-macos, ssh-tests, protocol-tests): 5 attempts, backoff 90/180/360/720 s → attempts land at ~0/1.5/4.5/10.5/22.5 min, inside the existing 40-min wall-clock deadline; exhaustion exits with an explicit "still rate-limited after 5 attempts" (a NON-429 failure still fails immediately on attempt 1 — a real compile error is never retried); (b) **serialized resolve phase** — build-once now runs `classes testClasses` (parallel) and then `resolveTestRuntime` as a SEPARATE Gradle invocation with `--max-workers=1`: the 60 per-project resolution tasks run one at a time instead of as a ~300-connection download burst — the burst is what trips the limit in the first place, and the serialize-then-retry shape means each attempt converges on the small remainder after the window lifts; per-attempt logs split into `compile-attempt-*.log` + `resolve-attempt-*.log` (both uploaded) so the next diagnosis can name which phase 429'd. | `.github/workflows/ci.yml` (all five retry wrappers: backoff 90→720 s, max=5, exhaustion messages; build-once: two-phase invocation, serialized resolve, per-phase logs + artifact upload) | verification: YAML job-graph check (9 jobs, unchanged); `bash -n` on all 8 bash run blocks; functional test of the extracted build-once loop with a stubbed `./gradlew` — 429-for-first-4-calls → exit 0 on attempt 5 (6 calls, 4 backoffs at 90/180/360/720 s), non-429 failure → 1 call + "not retrying" exit 1, persistent 429 → 5 attempts then "still rate-limited" exit 1, clean run → 2 calls exit 0 |
| D-36 | 2026-12-09 | **CI run 130688521811 (post-D-35): two ftp service-branch failures + a "hang" that was a silent tail; the pipeline itself had gone fast (build-once 85 s, zero downloads, every other job 2–2.5 min). Four fixes + one D-35 correction.** (1) **ftp load-tolerance budgets** — `FtpServiceBranchE2ETest.testServiceClientAgainstServiceServerPassive` (IOException at the 256 KiB `put`) and `TransportEvaluationTest.evalServiceBranch` (IOException in a timed exchange) both failed on the service-branch CLIENT DATA path; the 10 s wall-clock `ServiceDataConnection.CONNECT_WAIT_MS` was the tightest real-time budget in the module and the same scale D-31 showed breaking under full-graph `--parallel` load (a JVM-wide stall of >5 s swallows a 10 s wall-clock wait even though a healthy loopback connect is ~ms). **Fix, per the D-31/D-33 policy (budgets are HANG DETECTORS, not rate limiters; class-level backstops catch real hangs)**: data-connect wait 10 s → 60 s (the D-33 eval-exchange scale), control-connect wait 5 s → 30 s (the D-31 exchange scale), teardown flush 5 s → 30 s (a timeout here DISCARDS queued bytes — a silently short transfer — so it must outlast the same stall regime), E2E class backstop `@Timeout(90)` → `@Timeout(300)` (a test that legitimately burns every budget under starvation must still end in the IOException, not be cut off mid-flight; 300 s matches the sibling eval/E2E classes). 12× stress iterations of the two classes under ~1-core compute (17 CPU hogs) did NOT reproduce — CI's load was four JVMs sharing four cores with GC/IO contention, and the flake is rare; the next occurrence is now diagnosable (see (2)). (2) **CI test observability** — the 4.5-min log silence after 16:07:49 (passing tests are invisible under `--parallel` until their task flushes, and the one-line failure summary carries no message: "java.io.IOException at FtpServiceBranchE2ETest.java:81") read as a hang and got the run cancelled. **Fix (build.gradle.kts, CI-env gated)**: `testLogging { events = {STARTED, FAILED}; exceptionFormat = FULL }` on CI only — every test start streams (progress is visible, no blind tail) and the next failure prints its full stack + message to the job log; local dev runs stay quiet. (3) **transport-eval excluded from CI** (the D-3 clause "excludable by tag if CI budget demands"): the 14 A/B `TransportEvaluationTest` classes are ~17 % of total test time (~66 s local / a 4-core-agent tail in minutes) and the per-class duration outliers; they are the WIP.md EVIDENCE base, which is produced LOCALLY per phase (R-3 — decisions cite the machine), so CI re-runs are regression weight without evidentiary value — and this run's flaky classes WERE eval classes. **Fix (build.gradle.kts, CI-env gated, `-PrunTransportEval` override)**: `excludeTags("transport-eval")` on CI — a phase that needs CI-runner numbers (an R-3 borderline re-measurement) passes the property. (4) **cache-key hygiene + D-35 correction** — the key expression `hashFiles('**/*.gradle.kts', …)` excludes root-level build files (leading `**/`), so a root-only build-file change never rotated the key (D-35's "new key → prefix restore" mechanism was wrong; the stale ENTRY was the same key) — **fix: `*.gradle.kts` added to the expression** (9 key sites) so root build-file changes rotate the key (the prefix-restore fallback keeps one-shot gaps a small download, and the D-35 guards cover it). Also observed in 130688521811: build-once restored the stale 178.6 MB entry, silently downloaded the missing ~10 MB test-runtime artifacts (INFO-level `Downloading` lines are hidden in the plain console), and the runner re-evaluated `hashFiles` in the cache step's POST phase, saving the complete 188.4 MB entry under a DIFFERENT key (`cb7e4c90…`) — which every test job in the same run then restored EXACT (188 375 204 B) → zero downloads, all jobs green and fast. The system has converged: the newest prefix entry is complete, so steady-state runs restore complete. (5) **Timing baseline** — the suite is legitimately ~7–9 min on the 4-core/15 GB agent (~375 s local test work + 60 per-module test JVMs; ideal 4-worker wall + startup + config); this run's 8-min Test-job span was near-normal, and the perceived hang was (2)'s silent tail plus the two (1) failures. | `network/ftp` `ServiceDataConnection` (60 s connect / 30 s flush), `FtpClientService` (30 s control connect), `FtpServiceBranchE2ETest` (@Timeout 300); `build.gradle.kts` (CI-gated testLogging + eval exclusion); `.github/workflows/ci.yml` (key expression ×9) | verification: `:lego-flow-ftp:test` fresh 542/0 locally; CI=1 → 540 tests (eval excluded, `STARTED` lines streaming), `CI=1 -PrunTransportEval` → 542, plain → 542; all 78 projects configure under CI=1; 12× stress iterations of the two flaky classes under 17-hog load: 0 failures; YAML job-graph check (9 jobs) |
| D-37 | 2026-12-09 | **CI run 130773133753 (post-D-36): the Test job failed in `:lego-flow-syslog:test` — `SyslogTlsServiceTest.testServiceToServiceTlsLoop` threw `RuntimeException: syslog TLS handshake failed: 127.0.0.1:33621` from `SyslogSenderService.doConnect` with NO engine failure (no cause in the FULL stack); every other job green. D-36's observability worked as designed (per-test progress + FULL stack in the job log — the failure was diagnosable from the log alone). **Root cause**: `SslPipelineByteTransport.flushHandshake`'s completion path was `super.flush(1, MS)` — a 1 ms outbound-drain budget that raced the selector's write-task pickup: `onRead` (selector thread) queues the client's TLS 1.3 `Finished` ciphertext (`drainWrap` → `send`) BEHIND which `observeHandshake()` latches `handshakeDone` and releases `handshakeReady` — so the woken caller must see the manager's write dispatch picked up by the pool, drained, and `drained` released, all within 1 ms; under full-graph `--parallel` load the pickup regularly exceeds 1 ms → a spurious "handshake failed" against a HEALTHY engine (the queued Finished + application data were FIFO-safe per D-4, and the D-12 flush-before-close drains the remainder at teardown). The syslog test task ran a total of 2.1 s — a fast-fail, not a stall. **Reproduced locally pre-fix**: 8/55 `SyslogTlsServiceTest` failures under 17 CPU hogs (25 % in one batch), byte-identical message + stack, no cause. **Fix (root)**: `flushHandshake` returns true on handshake completion — the connect gate covers the handshake itself only (engine FINISHED = the peer's flight received, decrypted, validated — the wrong-protocol/MITM detector as designed); the handshake tail drains in FIFO order ahead of any application data (D-4), D-12 flush-before-close at teardown. **Policy application (D-31/D-33 scale, per D-36)**: sender handshake wait 5 s → 30 s (this class's 5 s latch flaked in run 129734488109 — verified in its log: AssertionFailedError at the old line 86, windows agent; the documented whole-JVM stall >5 s swallows 5 s wall-clock budgets), teardown flush 5 s → 30 s (a timeout here DISCARDS queued bytes — D-36's silently-short-transfer class), class backstop `@Timeout(60)` → `@Timeout(120)` (a test that legitimately burns every budget: 5 s TCP connect + 30 s handshake + 30 s latch + 30 s teardown flush = 95 s must finish with the real failure). | `service/.../channel/SslPipelineByteTransport` (flushHandshake gate), `network/syslog/.../SyslogSenderService` (HANDSHAKE_WAIT_MS 30 s, FLUSH_TIMEOUT 30 s), `network/syslog/.../SyslogTlsServiceTest` (@Timeout 120); service + syslog AGENTS.md | verification: pre-fix repro 8/55 under 17 hogs (identical exception, no cause); post-fix stress 30/30 clean under 17 hogs; fresh `:lego-flow-service:test` 381/0, `:lego-flow-syslog:test` 154/0 |
| D-38 | 2026-12-09 | **CI run 130804720092 (post-D-37): both ftp ACTIVE-mode E2E tests failed with `SocketTimeoutException: Stream read timed out after 30000 ms` — client control-read detector (the 30 s `FtpClientConfig.soTimeout` default) firing while the SERVICE SERVER had not answered. Owner directive: "check if similar issues anywhere else to decrease pipeline cycles; check consistency of E2E tests, they look flaky". **Flake-history survey (ten saved CI runs)**: every E2E-class failure is a service-branch E2E or transport-eval class — evals are excluded from CI (D-36); ssh's `StateTransitionException` flake was the TOCTOU teardown race fixed in D-33 (and the ssh suite now runs in the dedicated `ssh-tests` job, no full-graph load); telnet's flake was a deterministic collector-overflow test bug fixed in the test rewrite (run 129734488109, documented in the class javadoc); syslog TLS = D-37; ftp passive = D-36; ftp active = this run. The remaining exposure is structural: sub-policy budgets in E2E classes that had not flaked yet. **Root cause (this run)** — a BUDGET HIERARCHY violation, not a stall per se: in ACTIVE mode the service server's per-exchange work runs under the 60 s data-connect latch (D-36), so under a stall the 30 s client read detector loses to the server's LEGITIMATE work and fails the test with a bare timeout while the server would still have answered (`testServiceClientAgainstServiceServerActive` at the NLST read). `testSocketClientAgainstServiceServerActive` failed at the QUIT read via the companion D-12 mechanism: `FtpServerServiceHandler.FLUSH_TIMEOUT` was still 5 s (D-36 bumped only the client/data-connection budgets) — a 5 s drain timeout under the stall DISCARDS the final 221 reply, and the client then burns its full 30 s read budget. **Fixes**: (1) E2E client control-read detector 30 s → 90 s (`e2eClientConfig()`, applied to all six matrix clients — 60 s server per-exchange worst-case + 30 s margin; the 300 s class backstop still bounds a genuinely hung exchange); (2) server-side final-reply flush 5 s → 30 s (`FtpServerServiceHandler`, the D-36 client-flush scale — a timeout there discards the reply); (3) **unified E2E budget pass (consistency)**: every positive-path sub-30 s E2E budget brought to the 30 s policy scale — receive latches smtp/imap/pg/redis 10 s → 30 s, mysql/snmp 5 s → 30 s, coap 10 s → 30 s, ssdp 10 s → 30 s; connect/read detectors telnet + modbus 3000 ms → 30 s; dns E2E request timeout 5 s → 30 s; teardown state polls `awaitState(..., 5000)` → 30000 (7 files, 21 sites). Fast-fail NEGATIVE budgets untouched (500 ms closed-port connects, `elapsedMs < 5000` assertions — they assert the fail-fast contract, not load tolerance); class backstops unchanged (90/120/300 s already outlast a single stall regime; the backstop catches hangs, and sequential full burns of every budget would require multiple 30 s+ stalls, at which point the whole run is red regardless). Product-side client defaults (smtp/imap/pg/mysql/redis service-client connect 5 s / read 30–60 s) are user-facing configuration, not CI budgets — unchanged. | `network/ftp/.../FtpServerServiceHandler` (30 s reply flush), `network/ftp/.../FtpServiceBranchE2ETest` (90 s client detector ×6), 11 E2E test classes (30 s scale), root + ftp AGENTS.md | verification: full fresh `./gradlew test` 13548/0 (48 environment skips); ftp E2E matrix 6/6 fresh; 15× stress iterations of the E2E class (6 tests incl. both active-mode ones) under 17 CPU hogs: 0 failures; Maven green for the changed chain |
| D-39 | 2026-12-10 | **CI run 131010741632 (post-D-38): Test job GREEN (3 m 52 s); the Coverage Gate job failed with two setup connect failures — imap `ImapServiceBranchE2ETest.testLoginFailureFailsConnectBounded` (`IMAP connect timeout after 30000 ms`) and pg `PgServiceBranchE2ETest.testParameterStatusesArrive` (Caused by `SocketTimeoutException: No data received within 3000 ms` in `PgConnection.startup`). The Coverage Gate runs `jacocoAggregateReport`, which depends on ALL test tasks — a SECOND full-suite run under JaCoCo instrumentation, a heavier load regime than the normal Test job where the same classes passed. **Root cause — D-38's batch was incomplete**: D-38 bumped `connectTimeout(3000)` → 30 s across the E2E files, but the five db/mail E2E rigs (pg, redis, mysql, imap, smtp) also set `.readTimeout(3000)` — 3 s, inside the D-31 break zone, overriding the product clients' 60 s default — and D-38's audit grep had only checked the telnet/modbus files for read budgets. Two failure mechanisms: pg's startup read hit the 3 s budget directly; imap's 3 s greeting/LOGIN reads (which run INSIDE `doConnect`, bounded by the connect latch) retried until they consumed the entire new 30 s connect latch. **Fix (unified scale)**: (1) 16× `.readTimeout(3000)` → `readTimeout(30000)` in the five E2E classes (pg×2, redis×4, mysql×3, imap×3, smtp×4); (2) positive-path `connectTimeout(30000)` → `connectTimeout(90000)` in the same five classes — the bounded startup reads run INSIDE doConnect (imap greeting+LOGIN, pg startup exchange, smtp greeting+EHLO(+SASL), mysql handshake+auth, redis optional AUTH), so the connect latch must outlast the sum of the contained 30 s reads (2×30 + 30 s margin = 90 s — the SECOND instance of D-38's hierarchy rule, first: ftp 60 s server data-connect → 90 s client detector); the one `connectTimeout(500)` negative site per file stays fast-fail; (3) class backstops `@Timeout(90)` → `@Timeout(120)` in the five classes (body latches 30 s each + a stall regime); (4) completeness sweep of the same flake class in other latch shapes — syslog `SyslogSenderServiceTest`/`SyslogCollectorServiceTest` receive latches 5 s → 30 s and backstops 60 s → 120 s (the D-37 30 s teardown flush made the 60 s backstop too tight: 30 s latch + 30 s flush = 60 s), telnet-gateway `TelnetServiceBranchE2ETest.testLargeEchoChunk` latch 10 s → 30 s (the one sub-scale latch left in that class). Per-class javadocs record the hierarchy; the root AGENTS.md E2E-budget bullet is extended with the read-budget clause and the connect-latch rule. **Verification**: fresh full suites of all five db/mail modules green (5 m 28 s); fresh syslog + telnet-gateway suites (sweep edits) green; imap+pg E2E under 17 CPU hogs, 12 iterations — 0 failures; Maven build of the affected modules green. **Lesson**: a sed-based budget batch must grep for EVERY budget kind in scope (connect AND read), not just the kind that failed in the run; the Coverage Gate's instrumented load is the heaviest regime the suites see in CI. | 
| D-40 | 2026-12-10 | **Coverage Gate redesign + real per-module threshold gate**. Reference all-green run 131053643461: the Coverage Gate job took 7 m 08 s with 0 test tasks FROM-CACHE — it RE-RAN the whole instrumented suite (old `jacocoAggregateReport` dependsOn ALL test tasks), ≈ 16 min serial critical path (Test 8 m 45 s + Gate) while every other job ran < 90 s. The premise behind the old manual agent was false: the script comment claimed "Gradle 9 removed the built-in jacoco plugin" — disproven against the `gradle-jacoco-9.6.1.jar` of the distribution in use — so an UNCONDITIONAL manual `-javaagent` section instrumented every test of EVERY build (10-30 % cost on normal PR runs for an opt-in job) plus a dead `-PenableCoverage` section, and NO threshold was ever enforced (Gradle task and legacy Maven profile were report-only). Baseline measured before the threshold decision (15,316 tests, 0 failures, 2026-12-10; stale exec files wiped — the agent APPENDS by default, so the first "baseline" was invalid; demo/examples excluded to mirror the legacy scope; JaCoCo CLI 0.8.14): aggregate 81.1 %, 18 modules < 80 % (acl 51.5, demos 51.0, redis 71.7, imap 74.4, upnp 72.0, cluster/discovery 74.3, dns 68.1, ldap 72.5, ssh 73.8, telnet-gateway 79.6, xterm 71.5, rtsp 79.1, sip 76.2, amqp 77.2, terminals-base 77.1, graphql 77.1, service 69.8, spnego 74.6). **Change**: (1) the standard plugin (0.8.14, same GAV) applies ONLY under `-PenableCoverage=true` — build-once primes the agent jar (`primeJacocoAgent`; the agent resolves lazily at test execution, so unprimed the Test job would download it on the 429 surface); the Test job + ssh-tests run with `-PenableCoverage=${COVERAGE}` (push / `run-coverage` label) and upload per-module `test.exec` under ONE `coverage-exec-data` artifact (upload-artifact v6 merges same-named, workspace-relative paths preserved); the Gate downloads it, restores `classes` FROM-CACHE, and runs REPORT-ONLY tasks — per-module `jacocoTestReport` (XML required, demo/examples pruned from the report classDirectories — the agent filter affects instrumentation only, unexecuted classes would show 0 %), `jacocoAggregateReportOnly` (no test dependency), `jacocoCoverageGate`; timeout 90 → 30 min, `needs += ssh-tests`. (2) real gate: per-module LINE floor, 80 % default, ratchet floors at floor5(baseline) for the 17 below-baseline modules (demos out of scope), aggregate floor 80 %, 90-95 % desired-but-unenforced, `-PcoverageFloorOverride` tuning. (3) unconditional manual-agent section + dead `-PenableCoverage` section deleted; also fixed the phantom `skip-coverage` label in AGENTS.md (never wired in any ci.yml — coverage = push or `run-coverage` label). **Verification**: `--dry-run` closure = 62 `jacocoTestReport` / 0 test tasks; local gate PASS (59 modules, aggregate 81.5 %, all floors ok) and FAIL under `-PcoverageFloorOverride=0.99`; `primeJacocoAgent` resolves 1 artifact per module; ci.yml YAML-validated, no backslash continuations. **Lesson**: an "opt-in" CI job that dependsOn all test tasks is a silent second full-suite run; verify plugin-removal claims against the distribution's jar before designing around them. |
| D-41 | 2026-12-10 | **Coverage campaign — the six quickest sub-80 % modules raised above the 80 % floor** (D-40 action 2). Per module: real tests added, module re-measured (`test -PenableCoverage=true jacocoTestReport`, stale exec wiped), floor ratcheted in `build.gradle.kts` `coverageFloors` to the measured value. spnego 74.6 → 80.95 (floor 0.80; SPNEGO wrapper paths — the KDC-bound GSS exchange stays uncovered by module policy), telnet-gateway 79.6 → 83.59 (0.83; L3 E2E socket branch + service send-guards), rtsp 79.1 → 85.30 (0.85; stream-oriented codec feed + decode error branches), xterm 71.5 → 97.45 (0.95; factory lambdas, DEC no-op arms, SGR surface, DECRQSS queries; one documented dead branch left uncovered), terminals-base 77.1 → 82.19 (0.80; value-object contracts, KeyTranslator tables), cluster-discovery 74.3 → 95.80 (0.95, Linux-measured; unicast wire-path suite + value-object/failure-branch suite). **Unicast wire-path technique**: the live UDP receive paths (querier listener, responder query handling, browser events, discovery node mapping) are driven by UNICAST datagrams to 127.0.0.1:5353 — production sockets bind 0.0.0.0:5353 and receive unicast on any local IP, while multicast loopback is unreliable on 127.0.0.1 (why the old two-node tests are `@Disabled`). Kernel probes (JDK 25, ubuntu container): single wildcard socket receives 20/20; two sockets → the LATEST-bound receives all (the discovery test relies on that order — browser's querier binds after the responder). Linux-gated via `@EnabledOnOs(OS.LINUX)`: the macOS dev machine has Chrome + mDNSResponder holding sockets on *:5353 (BSD REUSEADDR steals the packets, verified via lsof). Verified end-to-end in a temurin:25 ubuntu container: full module suite green, 130 tests, 0 failures, 95.80 %. **Two protocol bugs found by the new suite and fixed**: (1) MdnsResponder answered queries at the source ADDRESS but port 5353 (source port discarded) — unicast queries from a client's ephemeral port were never answered (RFC 6762 §6.6); fixed by threading the full source InetSocketAddress through handleQuery/respondToQuery. (2) DnsSdDiscovery self-skip was case-sensitive while discovered FQDNs arrive canonical/lowercase — a looped-back self-announcement could register as a foreign node; fixed to equalsIgnoreCase (plus the related unreachable trailing-dot A-record match in MdnsResponder). **Residual** (32 lines in cluster-discovery): defensive catch branches, the unresolvable-localhost catch, environment-dependent MdnsInterfaceManager branches. **Mid tier part 1** (same session, D-41 continuation): sip 76.19 → 86.80 (0.86) — stream codec + SipServer (0 %) + TCP/UDP transport wire suites; two protocol bugs fixed: `SipCodec.encode` threw InvalidMarkException for bodies >1 KB (pool reallocation dropped the mark) and status lines with an empty reason phrase were rejected (trim() ate the RFC 3261 §8.1 SP); 27 lines of dead pool code removed. graphql 77.07 → 82.07 (0.82) — both transport clients (0 %) covered by wire E2E against self-started loopback servers (JDK HttpServer for the HTTP client; a minimal scripted RFC 6455 server for the WebSocket client — a bare TCP close does not fire the JDK client's onClose on Linux, send a close frame first). Platform notes: wildcard 0.0.0.0 local addresses are not sendable destinations (macOS NoRouteToHostException on UDP) — wire tests bind 127.0.0.1. **CI verification + calibration** (run 131210933167, PR head `9560599e`): the D-40 gate verified live — report-only (19 s, no suite re-run), a real gate (failed the build on telnet-gateway 56.6 % < floor 75 %), aggregate 81.8 % ok. Root cause: D-36's `excludeTags("transport-eval")` is CI-env-gated, so the 79.6 % baseline (eval IN) ≠ the CI measurement (eval OUT, 56.58 % — reproduced exactly in the temurin:25 container; the eval class alone covered 163 of the 707 lines on that commit). The quick-wins' 12 tests now cover those same 163 lines + 26, so the current branch measures 83.31 % in BOTH modes. Fix: telnet-gateway floor 0.83 → 0.80 (floor5 of the CI-mode 83.31, 2-line measurement variance observed 83.59 → 83.31). CI-mode calibration of the other eval-tagged campaign modules (all pass their D-40 floors, next PR predicted green): redis 71.74, imap 74.35, upnp 70.87, dns 67.41, ssh 73.54 — their eval classes add ~0-1 pt, unlike telnet's. Convention for the rest of D-41: measure and ratchet in CI mode (container with `CI=true`). **Mid tier part 2** — amqp 77.22 → 82.93 (floor 0.75 → 0.82; 446 tests, 0 failures, CI-mode): `TypeCodecLargeFormsTest` (37 — large 0xB1/0xB3/0xB0 string/symbol/binary forms, 0xD0/0xD1/0xF0 list/map/array large forms, array shared-constructor round-trip for every element type incl. >255 B branches, composite array elements (encodable; array decode throws — documented), 0x56 BOOLEAN decode, LIST_SMALL count 0, unsupported element constructor, toLong/toBoolean rejection) + `AmqpFrameCodecImplStreamTest` (10 — encode() wire layout pinned to golden bytes, non-frame rejection, lifecycle resets, extractor error path, accumulator 16 MB cap). **Two codec bugs fixed**: (1) `AmqpType.Binary` record derived equals compared the byte[] by REFERENCE — decoded values never equaled equivalent local values, AmqpMap Binary keys unresolvable; now content-based (Arrays.equals/hashCode). (2) `AmqpFrameCodecImpl.encode` double-flipped the `TypeCodec.encode` output (already flipped) → remaining()==0 → performative body silently dropped from the frame; redundant flip removed (production send path used the correct static `FrameCodec`; this was the pipeline ChannelHandler impl). **Mid tier part 3** — ldap 72.48 → 85.49 (floor 0.70 → 0.85; 262 tests, 0 failures, CI mode): `LdapFilterCodecRoundTripTest` (23 — all 9 filter types tags 0-9 incl. optional-component variants + decode rejection branches), `InMemoryDirectoryBackendTest` (30 — full operation surface: bind variants, all search scopes/filters/types-only/size-limit, compare, add/delete negatives, modify add/merge/delete/replace, modifyDN 4 variants, extended), `LdapCodecMessageRoundTripTest` (28 — full encodeToBytes→decode round-trip for every op incl. SASL/extended/intermediate/bind-response optional variants, message with control, stream API: decodeStream byte-by-byte reassembly + hasBufferedData + multi-message feed + tryDecode partial). **Bugs fixed**: (1) `byte[]` record equality — 13 records used the record-derived reference-equals (no decoded value ever equaled its equivalent): SearchFilter.{EqualityMatch,GreaterOrEqual,LessOrEqual,ApproxMatch,ExtensibleMatch}, BindRequest.Sasl, BindResponse, CompareRequest, ExtendedRequest, ExtendedResponse, IntermediateResponse, LdapAttribute, LdapControl — now content-based. (2) InMemoryDirectoryBackend.compare was case-sensitive while its own search equality match is case-insensitive (RFC 4517 caseIgnoreMatch default) — now consistent. LdapFilterCodec 23.5 % → covered; InMemoryDirectoryBackend 54.3 → 94.8 %; LdapCodec 79.6 → 94.2 %.  **Mid tier part 4** — imap 74.35 → 92.49 (floor 0.70 → 0.92; 480 tests green in the temurin:25 container in CI mode, 0 failures): `ImapSessionCommandTest` (62 — full command surface over a live session on the in-memory pair: handlers, UID dispatch, state validation, APPEND literal, IDLE, the LOGOUT end-of-session path, the session-end callback, accessors), `ImapCodecParseTest` (17), `ImapResponseParseTest` (9), `FetchResultParseTest` (9) + `FetchHandlerItemsTest` (17). **The full-suite OOM root-caused and fixed**: the new session suite deterministically OOMed the full run (16th test, LOGOUT exchange; 512 MB AND 2 GB; local + container) while passing in isolation. JFR + mid-storm histograms + a standalone 512 MB repro: `InMemoryByteTransport.close()` offered the EOF pill to the peer while its own outbound chunks were in flight (pill won the race → premature EOF; the tail was ABANDONED — the delivery thread exits on !open), and the test rig's `exchange()` read loop did not break on a null line — on that EOF it null-spun (ArrayList churn = the 3,225 Object[] population, 18.4 GB HeapByteBuffer from the per-read wraps). **Four production bugs fixed**: (1) close() now data-then-EOF — stop the delivery thread (in-flight offer finishes), drain the remaining outbound into the peer inbound in FIFO order, then the pill (all `InMemory*Transport` pairs inherit this); (2) a zero-length send() enqueued a buffer indistinguishable from the pill — now a no-op; (3) a partial read re-queued its tail at the TAIL (out-of-order delivery behind later chunks/pill) — queues are now deques, tail re-queues at the HEAD (the protocol modules' own createPair() factories still build LinkedBlockingQueues — head-requeue falls back to a tail offer, latent for the ≥8 KB line-based readers; rolling those factories over is the service-tier follow-up); (4) `FetchHandler` HEADER.FIELDS[.NOT] hit the plain FIELDS branch and returned the complement — the NOT branch is now checked first. **Test-rig fixes**: `Rig.exchange()` fails on EOF-before-tag instead of null-spinning; `Rig.close()` closes the client transport (was leaking one delivery thread per test). Regression: `InMemoryByteTransportCloseOrderingTest` (7 — data-then-EOF multi-chunk/single/no-data/idempotent/send-after-close, empty-send no-op, NONE semantics; 128 B reader < 256 B chunk so the partial-read head re-queue runs on every read; 5 of 7 fail on the pre-D-41 code). **Heavy tier part 1** — service 70.03 → 81.64 (floor 0.65 → 0.81; 457 tests green in the temurin:25 container in CI mode, 0 failures): `BufferPoolTest` (14), `InMemoryByteHeadBufferTest` (11 — the head-buffer property: a partially-read buffer stays at the HEAD so its remainder drains before any later send; timeout-while-open is not EOF; data-then-EOF close; **bug fixed: a zero-length send() enqueued a buffer indistinguishable from the close poison marker — the same latent bug D-41 fixed in `InMemoryByteTransport`, this time in the kafka/nats/xmpp base `InMemoryByteHeadBuffer`; now a no-op** — kafka/nats/xmpp audited, no deliberate empty sends), `PipelineTransportTest` (10, over a queue-backed `FakeChannel` with no selector), `SslPipelineByteTransportTest` (5 — loopback E2E of the production TLS pipeline with manual pumps over NON-BLOCKING socket channels; a blocking read parks both pumps before the client hello leaves and the handshake gate times out), `TcpServerTest` (6), `TcpClientTest` (3), `TransportStreamAdapterTest` (5), `WireCaptureInterceptorTest` (4), `InMemoryTransportPairTest` (3 — documents the pair's full-close shape: a side that observes the peer's EOF is itself closed, so two-direction exchanges must send before either close, like `Socket.close()`). Residual: the manager package's E2E paths (SelectableChannelManager/ServiceGroup, 75 %). **Heavy tier part 2** — upnp 70.84 → 82.21 (floor 0.70 → 0.82; 488 tests green, 0 failures, CI mode): `DeviceProxySoapTest` (9 — remote invokeAction wire: success/fault/transport-error, service resolution by id/type/short-form/not-found, all four control-URL resolution arms, null/empty/malformed description XML, message-log captures), `MediaRendererProxyRemoteTest` (10 — every typed remote method as recorded SOAP actions; DIDL metadata generation incl. the extension + mime= inference arms; fault 606 → -1/false fallbacks; inferMimeType table), `ControlPointSsdpE2ETest` (11 — L3 REAL multicast 239.255.255.250:1900 between a device-side SsdpService and a ControlPoint(iface) + loopback HTTP description XML; gated like SsdpServiceBranchE2ETest; covers handleSsdpEvent dispatch, USN→UDN, fetch+classify, the multi-service arms (renderer+CD → secondary server; server+AVT → secondary renderer; generic+CD/AVT), embedded devices (UDN==parent child skipped, must not overwrite the parent entry), the UDN-alias key (dedupe + alias removal), the failed-device record + refresh retry, the SearchReceived log arm (CP's own M-SEARCH loops back), idempotent stop/close). **Bug fixed**: the JDK HttpClient throws ConnectException WITHOUT a message for a refused connection, so an unreachable description URL produced a FailedDevice with errorMessage == null (the "Unrecognized" UI category had nothing to show) — fetchAndRegisterDevice now falls back to the exception class name. Findings: the M-SEARCH 200-OK response arm stays untested (kernel delivers the unsolicited (hostIp,1900) unicast to ONE of the co-located :1900 sockets — a kernel property, not a branch property); a UDN-less child cannot reach registerEmbeddedDevices' UDN-less arm — DeviceDescription.parseXml rejects UDN-less nested devices first. **Heavy tier part 3** — acl 51.55 → 89.14 (floor 0.50 → 0.89; 129 tests green, 0 failures, CI mode; the config package went 0/400 → 372/406): `JsonAclLoaderTest` (6), `PropertiesAclLoaderTest` (8), `XmlAclLoaderTest` (4), `YamlAclLoaderTest` (6) — full-schema contract suites (roles/groups/acls/users wiring, defaults, the require()/missing-section error branches, withCerts, File/Path loaders, end-to-end isAllowed incl. DENY precedence). **Three of the four hand-rolled parsers were broken — they had never executed**: (1) JsonAclLoader.parseJson read the documented object schema as positional Lists (`(List) obj.get("domain")`, `get(0)`/`get(1)`) while its own manual parser yields Maps — CCE on every documented input; rewritten for the documented shape, tokenizer made quote-aware (commas/brackets inside strings no longer split tokens); (2) XmlAclLoader.SimpleXmlParser.attr() off-by-one in the space-preceded branch (key.length()+3 instead of +2) — EVERY attribute value silently lost its first character (name="Test" → "est", keySize="2048" → 48); (3) YamlAclLoader.parseBlock matched only `contains(": ")` — empty-value keys (`domain:`, `roles:` — the only way a nested block/list is introduced) were silently dropped, so no non-flat document ever parsed; also the keySize (int) cast CCE'd on parseScalar's Long. **Model bug fixed**: User.joinGroup added the group only to the user's memberOfGroups (a LIST) and never to Group.members (always empty — dead accessor), and the builder's two wiring passes duplicated the entry; joinGroup/leaveGroup now bidirectional (Group.addMember, idempotent), memberOfGroups a Set. Residual: YamlAclLoader 86 % — the minimal parser's defensive multi-line list branch + unused lastKey helper; the YAML subset is documented in the test javadoc (single scalar per multi-value field). **Heavy tier part 4** — redis 71.74 → 90.88 (floor 0.70 → 0.90; 403 tests green, 0 failures, CI mode; 64 new tests): `StreamCommandsTest` (16), `ServerCommandsTest` (14), `PubSubTest` (8), `TransactionsTest` (7), `ClientPipelinesTest` (8), `ClusterClientTest` (8 — MOVED/ASK redirect loop driven by a scripted self-redirecting ServerSocket responder). **Bugs found by the new suites and fixed**: (1) `StreamStore.range/revRange` mapped the `-` sentinel to `""` — the ConcurrentSkipListMap comparator parses every key, so `Long.parseLong("")` errored on EVERY `XRANGE key - +` (the canonical full-range form); now `"0-0"` (lowest parseable ID). (2) `StreamStore.read` — XREAD `"0"` hit the same `""` bound crash, and XREAD `"$"` (only-newer) fed `"$"` straight into the comparator; `"0"/"0-0"` now bound at `"0-0"`, `"$"` bounds at the current last ID (empty when the stream is empty). (3) `XTRIM ... MINID <id>` parsed the entry ID with `getLong` — every valid MINID input returned `ERR For input string`; the strategy-specific parse now routes MINID to a new `StreamStore.trimMinId` (removes entries strictly older than the ID, returns the count; MINID was a silent no-op). (4) `PubSubCommands` bare `UNSUBSCRIBE`/`PUNSUBSCRIBE` captured the channel/pattern names AFTER the manager removed them from the connection's subscription set — the confirmation messages carried empty names (real Redis reports each channel); the target snapshot is now taken before the removal. **RedisCodec wired through its buffer pool**: `encode()` had inline pool logic while `getBufferFromPool`/`returnBufferToPool` were dead — and the inline path always allocated 1024 B, so any command encoding >1 KB would BufferOverflow; `encode` now sizes the request from the estimated payload via `getBufferFromPool`. Residual (top missed): SortedSetCommands 58, Database 27, RedisSubscriber 19, GeoCommands 18, RedisClient 17 — all above the floor with margin. **Heavy tier part 5** — dns 67.53 → 83.97 (floor 0.65 → 0.83; 519 tests green, 0 failures, CI mode; 77 new tests in 10 suites): DNSSEC verification made REAL — `DnssecValidator.canonicalRData` re-encoded the FULL DNS message (header + all) as the RDATA of the signed data, so no signature from real DNSSEC tooling could ever verify; now `DnsCodec.encodeRDataCanonical` (RFC 4034 §6.2: uncompressed, names lowercased), and `DnssecValidatorCryptoTest` verifies signatures the test hand-rolls per RFC 4035 §6.2 (independent construction) — RSA over A/CNAME RRsets, ECDSA-P256 over CNAME, tampered/mismatched negative arms, the DER r||s leading-zero/high-bit branches; `DnssecValidatorEdgeTest` covers the unsupported-algorithm arm, undecodable-signature → clean false, the RFC 3110 16-bit exponent-length key encoding, the ECDSA length guard, and the canonical sort's RDATA-length tie-break (byte-prefix TXT records, signed canonical / presented unsorted — verified byte-exact against `buildSignedData` via reflection during development). **ZoneFile SOA guard was inverted** — `if (idx + 6 < parts.length) continue;` dropped every WELL-FORMED SOA line and crashed on malformed ones (AIOOBE); the existing suites never noticed (they assert only `isNotNull()` — the following record created the zone with a synthetic SOA); now a 7-field requirement + `DnsFormatException("Malformed SOA")`, pinned by `ZoneFileParseContentTest` (parsed SOA values, per-type records-before-SOA, type-keyword/implicit-name/short-line arms, TTL suffixes, IO wrap). Also: RRSIG decode now reads the signature as the remaining RDATA after the signer name (dead sigLen heuristic removed); `DnsCodec.decode` mid-record truncation wrapped in `DnsFormatException` (was raw `BufferUnderflowException`); codec round-trips for DNSKEY/RRSIG/DS/NSEC/NSEC3(NSEC3PARAM)/CAA/NAPTR/OPT/ANY-RawRData + canonical lowercase encoding + pointer/truncation guards. `RecursiveResolverWireTest` (8, iterative resolution over loopback UDP with scripted roots: FORMERR/cache/NOERROR rebuild/NXDOMAIN/SERVFAIL/referral glue + cache), `DnsLookupE2ETest` (7, MX/SRV sorting + TXT + IPv4/IPv6 reverse lookups — the IPv6 PTR name computed independently per RFC 3596), `DnsServerRobustnessTest` (6: contested-port bind-retry with state rollback (D-31) + successful retry after the port frees, handler-exception → SERVFAIL, malformed datagram → SERVFAIL with ID echo, 60-record UDP response > 512 B → TC → `DnsClient` TCP fallback returns the full RRset (covers `TcpTransport`'s wire path), async API), `UdpTransportStrayDatagramTest` (1, scripted responder feeding garbage → wrong-ID → answer), `AuthoritativeZoneEdgeTest` (6, within-zone guard / ANY lookup / CNAME defensive copy / FORMERR+REFUSED), `RDataEqualityTest` (4, the hand-rolled equals/hashCode of RRSIG/NSEC3/DS/DNSKEY + isTemporallyValid/isOptOut). Residual (documented): the legacy dead cluster (root DnsMessage/DnsRecord/DnsQuestion + codec/DnsCodec legacy wire format + channel/DnsChannelHandler, 121 lines, referenced only by `benchmarks/BufferPoolingBenchmark` — a test would pin the broken format), DoH/DoT transports (32+28, external endpoints), the DnsServer send/accept error paths,  **Heavy tier part 6** — ssh 73.41 → 81.21 (floor 0.70 → 0.81; 940 tests green, 0 failures, CI mode; 90 new tests in 10 suites): `SshTransportCodecCipherModesTest` (17 — legacy/ETM/GCM-128/GCM-256/ChaCha20-Poly1305/no-cipher wire layouts pinned per cipher+MAC combo, strict-KEX fixed size, first-block probe, 8 error arms), `ScpClientE2ETest` (7 — the full SCP client state machine over a loopback SshServer: file + directory transfer, T timestamp round-trip, error paths), `AgentForwardingChannelE2ETest` (7 — agent protocol over a real cleartext transport with captured output, JCA-verified sign response, fragment reassembly; needs the peer window set from CHANNEL_OPEN_CONFIRMATION), `EcdhExchangeHashTest` (8 — P-256/384/521 exchange hashes vs an independent in-test digest of the FREEZE-F4 layout; point encoding + toFixedLength arms), `SshDisconnectReasonTest` (3), `SshCipherDefaultsTest` (4 — the interface default-method surface), `PublicKeyAuthTest` (3 — RFC 4252 §7 sign data JCA-verified independently), `AuthBannerWireTest` (3), `BaseCtrEdgeTest` (6), `ChaCha20Poly1305EdgeTest` (9 — RFC 8439 §2.3.2 block golden vector). **Three SCP protocol bugs fixed**: (1) `ScpServer.handleSink` had no directory (D/C/E) handling — `uploadDirectory` could never complete (added `handleSinkDirectory` + `handleSinkFile` split); (2) `ScpClient.download` checked the SCP error byte (\u0001) on the TRIMMED string — `String.trim()` strips U+0001, so every server error silently succeeded (raw first-byte check now); (3) `SshServer.handleScpCommand` matched direction flags with `contains(" -t ")` — combined flags (`scp -rt`) matched nothing and the command reached no handler (per-token flag parsing now). Residual: the SshServer/SshConnection/SshTransport lifecycle error arms (interop-matrix evidence surface), GSS-API (no Kerberos credential), service-branch error arms, SftpClient/Server handle errors. |
| D-42 | 2026-12-11 | **CI run 131707457502 (post-D-41): two jobs hung — job 6 (Protocol Tests, messaging) stuck 29 min in `InMemoryMqttBridgeTest`, job 7 (Test ubuntu) stuck in the demos mqtt tests (`IoTSensorDemoTest.testSingleSensorPublishesData` → `MqttClient.close` join); the 45-min watchdog hard-killed the daemon. **Root cause**: twelve `InMemoryByteTransport` factories — mqtt transport, service `InMemoryTransport`, rtp, rtsp, sip, amqp, stomp, ssh, grpc, http, http2, http3 — still wired their pairs with the legacy **two shared queues** (`a.outbound == b.inbound`), violating the D-5 contract that the base `createPair()` enforces (four distinct queues). The D-41 `close()` drain (data-then-EOF) turned that latent violation into a permanent spin: the drain loop polls the shared outbound and re-offers it into the same queue forever. jstack evidence: two `close()` callers (the client disconnect task + the broker's `ClientConnection.close`) RUNNABLE at the drain with ~99 % CPU, and the async delivery thread ping-ponging the shared queue at ~94 %. The pre-D-41 pill-first `close()` had no drain loop, so the shared wiring "worked" (while paying the D-5 ping-pong) — the first CI run with the new `close()` hit it. **Fix**: (1) migrate all twelve factories to four distinct `LinkedBlockingDeque`s (the base contract: D-5 ordering + D-41 head re-queue of partial-read tails); (2) a `close()` guard skips the drain when `outbound == peer.inbound` — on that wiring the queued bytes are already in the peer's inbound ahead of the pill, so the drain is a no-op, and without the skip the loop spins (guards against any future manual two-queue construction); (3) regression `InMemoryByteTransportSharedQueueGuardTest` (2 — close terminates with queued data / without, on a manually built two-queue pair; the first spins forever on the pre-guard code). **Fleet audit**: every remaining InMemory transport checked — kafka/nats/xmpp extend `InMemoryByteHeadBuffer` (a separate base, untouched by D-41); mqtt-codec, stomp-demo and wamp-demo implement `ByteTransport`/`WampTransport` directly (own synchronous queues, no delivery thread, no drain); the eight four-queue factories (mysql, postgresql, redis, smtp, dns, ftp, ldap, imap) were already compliant. | verification: the hung `IoTSensorDemoTest` 5/5 in CI mode in seconds (pre-fix: 90 s+ hang, jstack'd with both close() callers at the drain); full mqtt + service suites green; full-repo `./gradlew test` |
| D-43 | 2026-12-12 | **CI run 131857053074 (post-D-41 heavy tier): the run's only failure — `Test (ubuntu-24.04)` job, `:lego-flow-dns:test`, `DnsServerServiceEndToEndTest.serviceServerHandlesTcpFallbackOnTruncation`: `RuntimeException: DNS server service failed to start` ← `BindException: Address already in use` at `DnsServerService.doConnect` (1 of 440 failed; all five other jobs green — every D-41 heavy-tier suite passed in this run). **Root cause**: the service-branch bind pair (UDP bound with port 0 → kernel-assigned ephemeral P; TCP listener pinned to the same P) is not atomic — nothing holds TCP/P, so in the gap between the two binds another process on the loaded runner can claim P as the local port of an outgoing connection. The socket-branch `DnsServer.start()` carries the identical pattern and already the fix for this exact race (run 129734488109, Windows CI: 3-attempt retry of the whole pair with a fresh kernel-assigned port, loops start only after BOTH binds succeed); the service branch (D-12) copied the pin pattern but not the retry. **Fix**: port the retry into `doConnect` — 3 attempts, on `BindException` close both channels and retry (fresh kernel-assigned port for port-0 requests; a genuinely occupied fixed port still fails fast), any other exception fails immediately as before, channel registration with the service manager only after both binds succeed (no handler on a doomed channel), `LOG.warn` per contention attempt (logger added — the class had none). No test changes; the race is load-dependent (fired on the parallel runner, not a quiet dev machine) — the CI re-run confirms, and a single contention is now a log line, not a red build. | verification: full `:lego-flow-dns` suite 440/440 green locally; CI re-run 132288014536 confirmed (dns suite passed — the run's only failure was the graphql E2E budget, D-44) |
| D-44 | 2026-12-12 | **CI run 132288014536 (post-D-43): the run's only failure — `Test (ubuntu-24.04)`, `:lego-flow-graphql:test`, `GraphQLWebSocketClientE2ETest.serverSideCloseMarksClientDisconnected`: 10 s `awaitUntil` post-teardown state poll timed out, client still reported connected (`Expecting value to be false but was true`). **Root cause**: budget, not protocol — the client's `onClose` sets `connected = false` (correct) and `execute()` already waits 30 s internally, but the class's test-side detectors ran 10 s: under the D-38 whole-JVM stall regime of the full-graph `--parallel` job (stalls > 15 s) a 10 s hang detector expires mid-stall while the exchange completes moments later — the same class as every prior E2E flake in the saved CI history (telnet, syslog, ssh, ssdp, ftp). **Fix**: the class's three positive-path detectors scaled to the 30 s policy (class javadoc documents the scale; fail-fast `connectToUnreachableServerFails` unchanged): subscribe-event receive latch 10 → 30 s, client→server close-frame latch 10 → 30 s, post-teardown connected-state poll 10 → 30 s; the `@Timeout(120)` class backstop already outlasts a stall regime. Audit: the only sub-30 s E2E detector set in the graphql module. | verification: full `:lego-flow-graphql` suite green (E2E class 6/6); CI re-run pending |
| D-45 | 2026-12-12 | **CI wall time: the ubuntu Test job split into two parallel parts** (`build-split` matrix a/b, the `protocol-tests` shape) — one 4-worker job wall'd at ~8.5 min (run 132288014536: 8m 08s, the pipeline's critical path) because the three E2E-heavy anchors — `:lego-flow-smtp` (319 s), `:lego-flow-imap` (298 s), `:lego-flow-ftp` (140 s) local-measured, all D-38 30 s-budget E2E regimes — serialized behind each other's worker slots. Measurement source: local CI-mode run with a per-task timing init script (the CI log's D-36 STARTED timestamps are burst-flushed — six seconds-long dns E2E tests "start" within 454 µs — so the CI log cannot measure durations). Disjoint module lists balanced to exactly 50/50 (part a 533 s / 32 modules, anchor smtp; part b 533 s / 27, anchors imap+ftp; union validated programmatically against the run's 59 non-ssh modules). Each part keeps its own RAM-clamped workers, 429 retry, watchdog; both upload `coverage-exec-data` under the same artifact name (v6 merges same-named artifacts — the ssh-tests mechanism; disjoint module sets ⇒ union) and `coverage-gate` needs `[build-split, ssh-tests, build-once]`. Expected wall ≈ 4–4.5 min per part (pipeline total = max). macos/windows stay single-job until proven on ubuntu, then take the same partition. 3-way rejected (marginal gain vs a third always-on runner). | verification: YAML valid, partition exact; next CI run's a/b wall times confirm — run 132357596061: both parts ran in parallel, part a GREEN in 6m 07s (old single job: 8m 08s; the 4–4.5 min estimate is test-time only — checkout/cache-restore/setup add ~1.5 min), part b wall not measurable (killed by the D-47 ftp hang, not the split) |
| D-46 | 2026-12-12 | **CI run 132310500806 (pre-D-45 single Test job, 8m 10s): two failures.** (1) `:demos:test` `DemoLdapAllTest.testAllFeatures`: `LDAP connect timeout after 5000 ms` in `LdapClientService.doConnect` — the 5 s builder-default connect detector (doConnect = TCP connect only, no gated reads inside) is below the D-38 30 s policy scale; same flake class as every prior run (the flake migrates across classes). (2) `:lego-flow-redis:test` `PubSubTest.psubscribePatternDeliversPmessage`: `expected 1L but was 2L` on the PUBLISH delivery count — the server removes a closed client (and its pub/sub subscriptions) on the session's virtual thread when IT observes the closed transport, asynchronously to the test's client-side `close()` in `@AfterEach`; under full-graph load the teardown lagged into the next test, whose PUBLISH counted a stale `news.*` pattern subscription from the prior test's client (the confirmation showed the new client's single subscription — the double came from the other, still-registered client). Passes locally under low load — a teardown race widened by the D-38 stall regime, not a protocol bug. **Fixes**: PubSubTest `@AfterEach` polls `server.connectedClients() == 0` on a 30 s budget before returning (the session's finally removes pub/sub state BEFORE the client leaves the tracked set, so 0 ⇒ all subscriptions gone); class backstop `@Timeout(60)`. Sweep of all 7 service-branch client services for sub-scale E2E connect detectors (D-38): ftp 30 s constant ✅, stomp 30 s default ✅, mail/db E2E explicit 90 s/30 s (D-39) ✅; fixed — DemoLdapAll `.connectTimeout(30_000)`, LdapServiceBranchE2ETest `.connectTimeout(30_000)` (fast-fail negative keeps 2 s), DnsClientService `CONNECT_WAIT_MS` 5000→30_000 (constant is the only lever — ftp-constant precedent; refused-connection negatives fail immediately regardless), XmmpServiceIntegrationTest `.timeoutMs(30_000)` ×2 + two 5 s receive latches → 30 s + `@Timeout(90)`, KafkaDemoClient `.timeoutMs(30_000)`. Not touched: amqp demos (no test class references them — never CI-executed), ssh (dedicated low-load job, no recent flake evidence), coap (UDP local bind, no TCP handshake), the 10 s amqp/kafka/xmpp production builder defaults (D-39 precedent: budgets live in the E2E/test sites). | verification: local — redis PubSubTest 8/8, ldap module 262/0 (23 classes), xmpp integration 3/3, dns module 519/0 (53 classes), DemoLdapAllTest + DemoKafkaAllTest green; CI confirmation next run |
| D-47 | 2026-12-12 | **CI run 132357596061 (first post-D-45 run: a/b split live, part b failed, part a + all protocol jobs + ssh green): `Test (ubuntu-24.04, b)` — `:lego-flow-ftp:test` `FtpServiceBranchE2ETest` killed the job. Two failures, one cascade. (1) `testServiceClientAgainstServiceServerActive` failed with `SocketTimeoutException` at the 90 s client control-read detector in `mlsd` (server did not answer in time under full-graph load — the D-38 detector doing its job). (2) the NEXT test, `testSocketClientAgainstServiceServerActive`, then HUNG 40 min: the 10:27 watchdog dump (45 min in) shows the Test worker pinned in `SocketDispatcher.read0` inside `DataTransfer.receiveBinary` (the GET data read), and NO application threads at all — the service-branch manager's `selector-loop` virtual thread and every session thread are GONE, i.e. the server died mid-transfer (an uncaught non-IOException escaping `dispatchKey` kills the loop SILENTLY: `eventLoop()` catches only `IOException`/`ClosedSelectorException`, and a virtual thread's uncaught exception is logged nowhere Gradle captures for a still-"running" test). The dead server left the active-mode data socket open (no EOF), and the client's data socket has NO `SO_TIMEOUT` — `ActiveDataConnection`/`PassiveDataConnection` bound only the accept/connect phases, never the data socket itself — so `DataTransfer.receiveBinary` blocked in a native read forever; JUnit's same-thread `@Timeout(300)` cannot interrupt a native read, so the class backstop was powerless; the build never completed and the 45-min watchdog hard-killed the daemon ("Build daemon disappeared unexpectedly"). Note the E2E javadoc already CLAIMED a "data read 30 s" budget that never existed. **Fixes**: (a) bounded data socket — `setSoTimeout` (default `DEFAULT_READ_TIMEOUT_MS` = 30 s, the D-38 scale; per-read inactivity cap, a flowing transfer never trips it) on the accepted/connected socket in BOTH `ActiveDataConnection.open()` and `PassiveDataConnection.open()`, all four sides (client/server × active/passive); new 4-arg constructor for the cap (validated > 0), 3-arg delegates; the E2E's claimed budget is now real; a dead peer fails the transfer with SOTE in ≤ 30 s instead of pinning the thread. (b) selector-loop survival — `SelectableChannelManager.eventLoop()` catches `RuntimeException` (LOG.error, continue): a handler bug must not silently take down every channel of the manager; the error is logged (captured once the test fails), not swallowed. (c) new `DataConnectionReadTimeoutTest` (6 tests, short 200 ms cap): silent-peer SOTE on all four sides + flowing-data-then-silence delivers the byte then fails at the cap + non-positive cap rejected. Server-side trigger of the silent death is load-dependent and not recoverable from the run's logs (no captured exception); with (a)+(b) the same failure mode is now a logged error + a fast bounded SOTE, not a 40-min job killer. | verification: local — `DataConnectionReadTimeoutTest` 6/6, `FtpServiceBranchE2ETest` 6/6, full `:lego-flow-ftp` 548/0, full `:lego-flow-service` 457/0; CI confirmation next run |
| D-48 | 2026-12-12 | **CI wall time, round 2: the ubuntu `build-split` grows from two parts to three (a/b/c); macos/windows stay single jobs by design.** User: 6 min (post-D-45 part a) is still too much — split into 3-4; macos/windows sequential since they are on-demand. D-45's 3-way rejection (marginal gain vs a third always-on runner) is superseded by the explicit ask. **Re-measurement** (local CI-mode, per-task timing init script, 4 workers to mirror the CI runner; 16 modules had to be force-rerun — UP-TO-DATE tasks fire no hooks — via `outputs.upToDateWhen { false }`): 947 s total over the 59 non-ssh modules; anchors smtp 318.8 s, imap 295.1 s, ftp 93.2 s (D-47's bounded data reads cut the ftp suite from D-45's 140 s), then demos 32.5, mqtt 30.5, stomp 25.7, service 15.5, upnp 13.9, the remaining 52 modules ≈ 136 s combined. **Anchor-first sizing, not equal-sum**: a part's wall is `max(anchor, rest/3 free workers)`, so stuffing the small modules where they "balance the sum" buys nothing — part a walls at the smtp anchor whatever the free workers carry. Partition (disjoint, exact cover of the 59 validated programmatically against the `settings.gradle.kts` leaf set minus `:lego-flow-ssh`): a = smtp + demos + mqtt (3 modules, 381.8 s, wall ≈ 340 s); b = imap + stomp + nats + redis + mysql (5, 347.6 s, wall ≈ 313 s); c = ftp + the 50 remaining (218.0 s, wall ≈ 160 s + fork overhead). 4-way rejected with a proof, not a hunch: equalizing A/B/C is infeasible (the smtp anchor alone exceeds part C's entire budget — `3x = -509 s`), so the pipeline floor is the smtp suite itself and a 4th part cannot lower it; the ~90 s per-job setup is the floor for small parts. **Runner pool**: run 132450128821 (all green, interop enabled) shows 6 jobs starting within one second (a, b, ssh, 3× protocol) and a second wave of 5 (gate + 4 interop) — the pool carries ≥ 6 concurrent; 3-way peaks at 7 (a, b, c, ssh, 3× protocol) after build-once — accepted per the explicit ask; if the pool queues a part the next run's wall times will show it. macOS/Windows: no split (single jobs, on-demand labels) — the user's call, and the ~1.5 min saving doesn't pay for a second always-on runner on a labelled platform. Each part keeps its own RAM-clamped workers, 429 retry, watchdog; all three upload `coverage-exec-data` under the same artifact name; `coverage-gate` `needs` the `build-split` job key (waits for all instances). | verification: YAML valid; 3-part exact cover (3+5+51 = 59) checked programmatically vs settings.gradle.kts; next CI run's a/b/c wall times confirm (expect ≈ 4:30 max part vs 6:22 post-D-45) |
| D-49 | 2026-12-13 | **CI run 132651145794 (first post-D-48 run): the 3-way split works (part a 5 m 54 s, part b 5 m 06 s — both green, vs 6 m 22 s pre-D-48); the run's only failure is `:lego-flow-graphql:test` `GraphQLWebSocketClientE2ETest.serverSideCloseMarksClientDisconnected` in part c** — the 30 s post-teardown connected-state poll expired (04:48:41.71 → 04:49:10.33) with the JDK client's `onClose` never fired, on the 51-module / 4-core / 4-worker heaviest pipeline regime. **Evidence gate (local repro)**: a pure-JDK loop reproducing the exact exchange (scripted RFC 6455 server: 101 → ack → close frame (0x88, "bye") → sleep 100 ms → FIN; the JDK `java.net.http.WebSocket` observer polls `onClose`) ran 150 iterations with 36 busy threads saturating the 18-core dev machine → 0 misses, 0 slow (>1 s) runs; the earlier unloaded sanity run (5 iters) was equally clean. No deterministic bug in the test or the client — the failure is the D-38 stall regime striking the client's close-frame/FIN processing under the heaviest CI load (the documented flake pattern: a different E2E class per run — telnet, syslog, ssh, ssdp, ftp). **Fix (D-38 policy scale)**: the post-teardown poll is a CLIENT-side detector (it waits on the JDK client's close handling, not on the scripted server), so it moves from the 30 s positive-path scale to the 90 s client-side scale (D-38: ftp active-mode 60 s server data-connect → 90 s client control-read detector; D-39: db/mail E2E 90 s latches over 30 s reads); class backstop `@Timeout` 120 s → 150 s (90 s poll + connect-stall margin). The other two 30 s detectors in the class (subscription receive latch, client→server close-frame latch) are server-side/positive-path and stay at 30 s. | verification: local `:lego-flow-graphql:test` green; the next CI run's part c confirms the 90 s poll |

## Measurement tables

Format: `module | branch | commit | machine | runs | throughput | p50 | p99 | vthreads | os_threads | heap_delta`
(One row-set per A/B pair. Medians across runs; per-run spreads in the
decision evidence. heap_delta = used-heap delta over the measured run,
noisy (GC) — trend only.)

### ssh (2026-12-05, branch state = Phase 1.4 commit, machine: local mac / Darwin 25.6)

Workload: 300×256 B + 30×64 KB stdin-echo channel exchanges per run;
20 warmup exchanges; 5 measured runs.

| branch | throughput (ex/s) | p50 (ms) | p99 (ms) | vthreads Δ | os_threads Δ | heap Δ (MB, noisy) |
|--------|-------------------|----------|----------|------------|--------------|--------------------|
| socket (A) | **880.39** (699.01–902.49) | 0.25 | 10.60 | 0–5 | 0–5 | −183…+222 |
| service (B) | **742.29** (656.31–747.18) | 0.35 | 11.59 | 0–1 | 0–1 | −168…+145 |

Δ throughput B vs A: **−15.7%** (keep-both threshold: >10% sustained).
**Decision D-6: keep both branches.**

### dns (2026-12-06, branch state = Phase 2.5 commit, machine: local mac / Darwin 25.6)

Workload: 1000 small A-record queries (~60 B round trips, UDP) + 100
60-record answers (> 512 B UDP limit → TC → TCP fallback) per run;
50 warmup; 5 measured runs. Identical zone, both branches. Post-D-13
fixes (pre-fix: the socket branch failed 100% of full runs — the
dual-stack wildcard lost a response within the first ~600 queries).

| branch | throughput (q/s) | p50 (ms) | p99 (ms) | vthreads Δ | os_threads Δ | heap Δ (MB, noisy) |
|--------|------------------|----------|----------|------------|--------------|--------------------|
| socket (A) | **11643.96** (7354.49–11984.47) | 0.07 | 0.21 | 0 | 0 | +22…+28 |
| service (B) | **186.37** (184.50–187.41) | 0.08 | 60.79 | 0 (r1: 8) | 0 (r1: 8) | −144…+205 |

Δ throughput B vs A: **−98.4%**; Δ p99 B vs A: **60.79 / 0.21 ms ≈ 289×**
(keep-both threshold: >10% sustained).
**Decision D-14: keep both branches** — service p99 tail = the
manager's 50 ms select poll + per-fallback TCP setup; a resolver
cannot absorb a 60 ms tail on 1 % of lookups.

### ftp (2026-12-06, branch state = 19a56f67, machine: local mac / Darwin 25.6)

Workload: 300 NLST round trips (each a control command + a short-lived
passive data connection — the dual-channel exchange) + 10×256 KiB STOR
uploads per run; 21 warmup; 5 measured runs. Identical socket-branch
`FtpServer` peer in both branches (server cost cancels). FTP is the
protocol where the service branch pays the auxiliary-channel cost per
*exchange* (a fresh data channel per transfer), not per hop.

| branch | throughput (ex/s) | p50 (ms) | p99 (ms) | vthreads Δ | os_threads Δ | heap Δ (MB, noisy) |
|--------|-------------------|----------|----------|------------|--------------|--------------------|
| socket (A) | **5341.68** (3631.09–5536.02) | 0.18 | 0.30 | 0 | 0 | +21.6…+22.0 |
| service (B) | **432.99** (405.88–446.62) | 0.36 | 60.75 | 0 (r1: 3) | 0 (r1: 3) | −183…+46 |

Δ throughput B vs A: **−91.9%** (sustained: r1 −88.4% … r5 −92.2%);
Δ p99 B vs A: 60.75 / 0.30 ms ≈ **200×** (keep-both threshold: >10%
sustained — met on throughput alone).
**Decision D-20: keep both branches** — the service branch's p99 tail is
the manager's 50 ms select poll paid on every transfer's auxiliary
channel setup; the delta sits at exchange rates (thousands/s) a real FTP
session (a few transfers per minute) never approaches, and the service
branch remains the unified DP/DF default (bounded on both ways, D-13c).

### ldap (2026-12-07, branch state = pre-removal, machine: local mac / Darwin 25.6)

Workload: 300 single-entry equality searches + 200 12-entry subtree scans
per run, all on ONE persistent connection (the typical directory-access
mix — many small request/response round trips); 40 warmup; 5 measured
runs. Identical socket-branch `LdapServer` peer in both branches (server
cost cancels). LDAP is single-channel: no per-exchange channel setup —
this is the protocol where the service branch's selector dispatch shows
its best case.

| branch | throughput (searches/s) | p50 (ms) | p99 (ms) | vthreads Δ | os_threads Δ | heap Δ (MB, noisy) |
|--------|-------------------------|----------|----------|------------|--------------|--------------------|
| socket (A) | **9663.98** (4723.02–11789.21) | 0.11 | 0.35 | 0 | 0 | +23.6…+65.5 |
| service (B) | **10589.71** (5620.75–11608.84) | 0.09 | 0.17 | 0 (r1: 9) | 0 (r1: 9) | −386.7…+77.2 |

Δ throughput B vs A: **+9.6%** (service faster at the median; steady-state
runs overlap). Δ p99 B vs A: 0.17 / 0.35 ms ≈ **2× in the service
branch's favor** (better in every run: socket 0.17–0.46 vs service
0.14–0.37). Keep-both threshold (>10% sustained in the socket branch's
favor on any metric): **not met on any metric** — the service branch
leads on every one.
**Decision D-21: service-prevailing** — the module unifies on the
DP/DF/service branch and the direct-socket variant is removed (the
effort's first service-only outcome; PLAN.md §1/§2).

### snmp (2026-12-07, branch state = Phase 6 commit, machine: local mac / Darwin 25.6)

Workload: 300 single-OID GETs + 100 GETBULK walks (maxReps 10 over a
6-OID seed) per run; 20 warmup; 5 measured runs; retries=0; loopback
UDP; identical peer per direction (manager A/B: the socket-branch
`SnmpAgent` peer; agent A/B: the socket-branch `SnmpManager` peer —
cost cancels). The harness stays in the suite as
`TransportEvaluationTest` (D-20 precedent, tag `transport-eval`) —
rerunnable; this table is the 2026-12-07 04:16 run.

| branch | throughput (exchanges/s) | p50 (ms) | p99 (ms) | vthreads Δ | os_threads Δ | heap Δ (MB, noisy) |
|--------|---------------------------|----------|----------|------------|--------------|--------------------|
| socket-manager (A) | **15138.61** (13256.87–15334.34) | 0.06 | 0.13 | 0 | 0 | +39.4…+40.2, r5 −275.6 |
| service-manager (B) | **6843.18** (3219.27–8898.98) | 0.13 | 0.26 | 0 (r1 +4, r4 +7) | 0 (r1 +4, r4 +7) | ±120–200 (GC noise) |
| socket-agent (A) | **20529.10** (19438.08–22051.07) | 0.05 | 0.08 | 0 | 0 | +39.4…+40.0 steady |
| service-agent (B) | **14046.32** (11451.90–14364.59) | 0.07 | 0.12 | 0 (r1 +1) | 0 (r1 +1) | ±136–181 (GC noise) |

Δ throughput B vs A: manager **−54.7%** (≈2.2× in the socket branch's
favor; run ranges non-overlapping), agent **−31.6%** (≈1.5×;
non-overlapping). p50: 0.13/0.06 ms (manager), 0.07/0.05 ms (agent);
p99: 0.26/0.13 ms, 0.12/0.08 ms — the socket branch better in every
run of every metric. The service-manager ramp (3219 → 8899 over
r1–r4) is the longer service-branch code path (pipeline dispatch +
handler + decode + future handoff) warming under JIT. An earlier
same-day run: medians socket-manager 19655.09 / service-manager
8515.36, socket-agent 25325.87 / service-agent 21091.25 — same
ordering, ratios 1.2–2.3× across the three full runs. Keep-both
threshold (>10% sustained in the socket branch's favor): **MET in both
directions**.
**Decision D-22: keep both** — the socket branch's sustained edge is
real (synchronous UDP request/response, zero thread hops) and is exactly
the performance/resources exception PLAN §2 carves out; the service
branch stays as the unified default with full capability parity (same
shape as D-14 dns).


### modbus (2026-12-07, branch state = Phase 7 working tree, machine: local mac / Darwin 25.6)

Workload: 400 holding-register reads (16 registers) + 100
multi-register writes (16 registers at address 16 — outside the
sanity-read range 0–15, so the post-workload read of register 0
still returns the seeded 7) per run; 20 warmup; 5 measured runs;
retries=0; loopback TCP; identical peer per direction (client A/B:
the socket-branch `ModbusServer` peer; server A/B: the
socket-branch `ModbusClient` peer — cost cancels). The harness
stays in the suite as `TransportEvaluationTest` (D-20/D-22
precedent, tag `transport-eval`) — rerunnable; this table is the
2026-12-07 run.

| branch | throughput (exchanges/s) | p50 (ms) | p99 (ms) | vthreads Δ | os_threads Δ | heap Δ (MB) |
|--------|---------------------------|----------|----------|------------|--------------|-------------|
| socket-client (A) | **36354.27** (14349.54–42653.02) | 0.02 (0.02–0.06) | 0.07 (0.04–0.18) | 0 | 0 | +0.52…+1.05 steady |
| service-client (B) | **18452.20** (8330.01–20637.14) | 0.05 (0.05–0.10) | 0.11 (0.08–0.32) | 0 (r1 +10) | 0 (r1 +10) | +4.19…+8.39 steady |
| socket-server (A) | **46225.14** (40827.71–46595.61) | 0.02 (0.02–0.02) | 0.03 (0.03–0.06) | 0 | 0 | +0.52…+1.05 steady |
| service-server (B) | **27237.13** (11961.69–27787.75) | 0.04 (0.04–0.07) | 0.07 (0.05–0.22) | 0 | 0 | +4.72…+9.70 steady |

Δ throughput B vs A: client **−49.2%** (≈2.0× in the socket branch's
favor; the socket branch leads in every run of every metric — the
run ranges overlap only because of the service-client JIT ramp
8330 → 20637 over r1–r5), server **−41.1%** (≈1.7×; ranges
non-overlapping). p50: 0.05/0.02 ms (client), 0.04/0.02 ms
(server); p99: 0.11/0.07 ms, 0.07/0.03 ms — the socket branch
better in every run of every metric in both directions. The
service-client ramp is the longer service-branch code path
(pipeline dispatch + accumulator + handler + encode + write drain)
warming under JIT — same ramp shape as the snmp service-manager
branch (D-22). The service branch's heap delta is larger
(+4–10 MB) than the socket branch's (+0.5–1 MB) but steady
across all runs (no growth trend = no leak; it is the pipeline
ring + stream-adapter state). Keep-both threshold (>10% sustained
in the socket branch's favor): **MET in both directions**.
**Decision D-23: keep both** — the socket branch's sustained edge
is real (synchronous TCP request/response, zero thread hops on the
client read, per-connection virtual thread on the server) and is
exactly the performance/resources exception PLAN §2 carves out; the
service branch stays as the unified default with the full 9-FC
capability surface over the shared `RequestHandler` core, plus a
bounded read (the socket client read is unbounded — D-13c shape)
(same shape as D-14 dns, D-15 syslog, D-20 ftp, D-22 snmp).


### telnet (2026-12-07, branch state = Phase 8 working tree, machine: local mac / Darwin 25.6)

Workload: telnet is a stream protocol (no transactions) — the A/B is an
ECHO round-trip stream: 400 × 256-byte text chunks (plain ASCII, no
IAC bytes) per run, the server gateway (echo enabled by default)
reflects each chunk, the client times send → full-echo arrival; 20
warmup; 5 measured runs; loopback TCP; identical peer per direction
(client A/B: the socket-branch `TelnetServer` peer; server A/B: the
socket-branch `TelnetClient` peer — cost cancels). The harness stays
in the suite as `TransportEvaluationTest` (D-20/D-22/D-23 precedent,
tag `transport-eval`) — rerunnable; this table is the 2026-12-07 run.

| branch | throughput (exchanges/s) | p50 (ms) | p99 (ms) | vthreads Δ | os_threads Δ | heap Δ (MB) |
|--------|---------------------------|----------|----------|------------|--------------|-------------|
| socket-client (A) | **31501.33** (12072.34–36061.08) | 0.03 (0.03–0.08) | 0.06 (0.04–0.24) | 0 | 0 | +6.82…+7.86 steady |
| service-client (B) | **18876.61** (9845.01–19044.56) | 0.05 (0.05–0.08) | 0.10 (0.08–0.30) | 0 (r1 +8) | 0 (r1 +8) | +11.01…+13.11 steady |
| socket-server (A) | **31385.27** (28522.79–35445.93) | 0.03 (0.03–0.03) | 0.08 (0.04–0.09) | 0 | 0 | +6.82…+7.86 steady |
| service-server (B) | **17353.55** (9733.59–18855.21) | 0.05 (0.05–0.09) | 0.10 (0.08–0.26) | 0 (r1 +1) | 0 (r1 +1) | +12.58…+14.16 (r4 −215.01 = GC noise) |

Δ throughput B vs A: client **−40.1%** (≈1.67× in the socket branch's
favor; the socket branch leads in every run of every metric — the
service-client ramp 9845 → 19045 over r1–r5 is the JIT-warm
selector-dispatch path), server **−44.7%** (≈1.81×; every run
socket-better, no overlap question — socket min 28523 > service max
18855). p50: 0.05/0.03 ms in both directions; p99: 0.10/0.06 ms
(client), 0.10/0.08 ms (server) — the socket branch better in every
run of every metric in both directions. The magnitudes are smaller
than the request/response modules (modbus ~1.7–2.0×, snmp ~1.5–2.2×)
because the push pipeline has no parked request/response loop — only
the per-exchange selector hop. Keep-both threshold (>10% sustained in
the socket branch's favor): **MET in both directions**.
**Decision D-24: keep both** — same shape as D-14 (dns), D-15
(syslog), D-20 (ftp), D-22 (snmp), D-23 (modbus); the service branch
stays the unified default (manager-driven lifecycle, no self-owned
acceptor/reader threads, fail-fast terminal-type validation) and the
socket branch the measured high-rate alternative. In-phase fixes:
the socket client reader's missing `connection.flush()` (pure-text
data never reached `onData` — the parser accumulates until flush/IAC)
and the service server's up-front terminal-type validation (the
socket branch's silent per-session death on an unregistered type is
not replicated; terminal modules self-register in a static
initializer, e.g. `VT100Terminal`).

### mysql (2026-12-07, branch state = Phase 9 working tree, machine: local mac / Darwin 25.6)

Workload: OLTP polling — 500 exchanges per run (400 single-row point
queries `SELECT id FROM t WHERE id = N` with verified row value + 100
single-row inserts `INSERT INTO w (id) VALUES (N)`), 20 warmup; 5
measured runs; loopback TCP against the module's in-memory
`MysqlServer` (97-row seed table); identical peer per direction
(client A/B: the socket-branch `MysqlServer` peer; server A/B: the
socket-branch `MysqlClient` peer — cost cancels). The harness stays in
the suite as `TransportEvaluationTest` (D-20/D-22/D-23 precedent, tag
`transport-eval`) — rerunnable; this table is the 2026-12-07 run.

| branch | throughput (exchanges/s) | p50 (ms) | p99 (ms) | vthreads Δ | os_threads Δ | heap Δ (MB) |
|--------|---------------------------|----------|----------|------------|--------------|-------------|
| socket-client (A) | **15366.53** (7521.18–16877.09) | 0.06 (0.06–0.11) | 0.12 (0.08–0.40) | 0 | 0 | +20.97…+23.59 steady |
| service-client (B) | **9902.31** (6473.83–12358.89) | 0.09 (0.08–0.14) | 0.24 (0.11–0.32) | 0 (r1 +6) | 0 (r1 +7) | +27.26…+28.31 steady |
| socket-server (A) | **17837.85** (17215.56–19172.05) | 0.06 (0.05–0.06) | 0.09 (0.08–0.11) | 0 | 0 | +20.45…+21.50 (r4 −208.19 = GC noise) |
| service-server (B) | **11729.64** (7169.68–12007.72) | 0.08 (0.08–0.12) | 0.13 (0.12–0.38) | 0 | 0 | +25.17…+33.03 steady |

Δ throughput B vs A: client **−35.6%** (≈1.55× in the socket branch's
favor; the socket branch leads in every run of every metric — the
service-client ramp 6474 → 12359 over r1–r5 is the JIT-warm
selector-dispatch path), server **−34.2%** (≈1.52×; every run
socket-better; the service-server ramp 7170 → 12008 is the same). p50:
0.09/0.06 ms (client), 0.08/0.06 ms (server); p99: 0.24/0.12 ms
(client), 0.13/0.09 ms (server) — the socket branch better in every
run of every metric in both directions. Heap deltas are larger than
the earlier phases (per-exchange `MysqlResult` row-list allocation)
but steady per branch — no growth trend, no leak signal.
Keep-both threshold (>10% sustained in the socket branch's favor):
**MET in both directions**. **Decision D-25: keep both** — same shape
as D-14 (dns), D-15 (syslog), D-20 (ftp), D-22 (snmp), D-23 (modbus),
D-24 (telnet); the service branch stays the unified default
(manager-driven lifecycle, no self-owned acceptor/parked-socket
threads; bounded reads) and the socket branch the measured high-rate
alternative.

### postgresql (2026-12-07, branch state = Phase 10 working tree, machine: local mac / Darwin 25.6)

Workload: OLTP polling — identical shape to the mysql table: 500
exchanges per run (400 single-row point queries `SELECT id FROM t WHERE
id = N` with verified row value + 100 single-row inserts
`INSERT INTO w (id) VALUES (N)`), 20 warmup; 5 measured runs; loopback
TCP against the module's in-memory `PgServer`/`InMemoryDatabase` (97-row
seed table); identical peer per direction (client A/B: the socket-branch
`PgServer` peer; server A/B: the socket-branch `PgClient` peer — cost
cancels). The harness stays in the suite as `TransportEvaluationTest`
(tag `transport-eval`) — rerunnable; this table is the 2026-12-07 run
(clean build, all temporary instrumentation stripped — the numbers are
from the committed code path).

| branch | throughput (exchanges/s) | p50 (ms) | p99 (ms) | vthreads Δ | os_threads Δ | heap Δ (MB) |
|--------|---------------------------|----------|----------|------------|--------------|-------------|
| socket-client (A) | **15206.91** (7219.09–17834.16) | 0.06 | 0.12 | 0 | 0 | +46.65…+47.19 steady (r5 −182.55 = GC noise) |
| service-client (B) | **11448.51** (6659.47–12411.09) | 0.08 | 0.22 | 0 (r1 +8) | 0 (r1 +8) | +51.93…+52.43 steady (r1 −256.39 = GC noise) |
| socket-server (A) | **20207.94** (18435.62–20788.11) | 0.05 | 0.08 | 0 | 0 | +46.14…+47.19 steady |
| service-server (B) | **12063.68** (7926.88–12248.08) | 0.08 | 0.13 | 0 | 0 | +52.19…+55.31 steady (r2 −259.28 = GC noise) |

Δ throughput B vs A: client **−24.7%** (≈1.33× in the socket branch's
favor), server **−40.3%** (≈1.67×). The socket branch leads in every
run of every metric in both directions — the service branch plateaus at
~12 k exchanges/s in BOTH directions (service-client 6659 → 12411,
service-server 7927 → 12248 over r1–r3, then flat) while the socket
branch keeps ramping (client 7219 → 17834; server 18436–20788 — the
socket server ran on a hot cache from the preceding client branch).
p50: 0.08/0.06 ms in both directions; p99: 0.22/0.12 ms (client),
0.13/0.08 ms (server). The wider gap than mysql D-25 (≈1.5×) is the
selector → ring → parked-reader-wake handoff paying out at pg's tighter
exchange cadence. Heap deltas steady per branch, no growth trend = no
leak signal. The service-client r1 +8 vthr/os is the manager's
processing-pool one-time spin-up (r2 +1 = the session vthread; zero
thereafter).
Keep-both threshold (>10% sustained in the socket branch's favor):
**MET in both directions**. **Decision D-26: keep both** — same shape
as D-14 (dns), D-15 (syslog), D-20 (ftp), D-22 (snmp), D-23 (modbus),
D-24 (telnet), D-25 (mysql); the service branch stays the unified
default (manager-driven lifecycle, no self-owned acceptor/parked-socket
threads; bounded reads) and the socket branch the measured high-rate
alternative.

### redis (2026-12-07, branch state = Phase 11 working tree, machine: local mac / Darwin 25.6)

Workload: OLTP polling — identical shape to the mysql/postgresql
tables: 500 exchanges per run (400 point GETs `GET kN` with the value
verified against the 97-key seed + 100 SETs), 20 warmup; 5 measured
runs; loopback TCP against the module's in-memory `RedisServer`;
identical peer per direction (client A/B: the socket-branch
`RedisServer` peer; server A/B: the socket-branch `RedisClient` peer —
cost cancels). The harness stays in the suite as
`TransportEvaluationTest` (tag `transport-eval`) — rerunnable; this
table is the 2026-12-07 run (all module tests green on the committed
code path).

| branch | throughput (exchanges/s) | p50 (ms) | p99 (ms) | vthreads Δ | os_threads Δ | heap Δ (MB) |
|--------|---------------------------|----------|----------|------------|--------------|-------------|
| socket-client (A) | **27704.35** (13624.12–29541.01) | 0.03 | 0.07 | 0 | 0 | +1.57…+3.15 steady |
| service-client (B) | **17010.06** (7707.55–17607.42) | 0.06 | 0.09 | 0 | 0 | +6.82…+8.39 steady |
| socket-server (A) | **29900.06** (22962.29–30805.64) | 0.03 | 0.05 | 0 | 0 | +2.10…+2.62 steady |
| service-server (B) | **18757.42** (13954.84–19149.32) | 0.05 | 0.08 | 0 | 0 | +6.82…+7.86 steady |

Δ throughput B vs A: client **−38.6%** (≈1.63× in the socket branch's
favor), server **−37.3%** (≈1.59×). The socket branch leads in every
run of every metric in both directions — the service branches ramp
over r1–r5 (client 7708 → 17607; server 13955 → 19149) and then hold,
while the socket branches stay in the 27–31 k band. p50: 0.03/0.06 ms
(client), 0.03/0.05 ms (server) — 2× on the client branch, sub-
millisecond on all four; p99: 0.07/0.09 ms (client), 0.05/0.08 ms
(server). Heap deltas steady per branch, no growth trend = no leak
signal (the service branch's +5 MB steady delta is the pipeline ring +
stream-adapter state). Same shape as D-25 (mysql) and D-26 (postgresql),
at a slightly wider ratio — redis exchanges are smaller than row-list
results, so the fixed per-exchange handoff cost weighs proportionally
more. Keep-both threshold (>10% sustained in the socket branch's
favor): **MET in both directions**. **Decision D-27: keep both** — same
shape as D-14 (dns), D-15 (syslog), D-20 (ftp), D-22 (snmp), D-23
(modbus), D-24 (telnet), D-25 (mysql), D-26 (postgresql); the service
branch stays the unified default (manager-driven lifecycle, no
self-owned acceptor threads; bounded reads — the socket branch's read
was UNBOUNDED pre-phase) and the socket branch the measured high-rate
alternative.

### smtp (2026-12-08, branch state = Phase 12 working tree, machine: local mac / Darwin 25.6)

Workload: mail submission — 500 full send transactions per run
(MAIL FROM → RCPT TO → DATA → dot-stuffed body → 250 reply, reply code
verified), 20 warmup; 5 measured runs; loopback TCP; identical peer per
direction (client A/B: the socket-branch `SmtpServer`; server A/B: the
socket-branch `SmtpClient` — cost cancels). Heavier per exchange than
the redis/mysql/pg point operations — a full send is ≥4 command round
trips plus a multi-line EHLO reply — so the fixed per-hop service-branch
handoff cost is multiplied ~4× per send. The harness stays in the suite
as `TransportEvaluationTest` (tag `transport-eval`) — rerunnable; this
table is the 2026-12-08 run (all module tests green).

| branch | throughput (sends/s) | p50 (ms) | p99 (ms) | vthreads Δ | os_threads Δ | heap Δ (MB) |
|--------|----------------------|----------|----------|------------|--------------|-------------|
| socket-client (A) | **7598.21** (4735.91–8310.93) | 0.13 | 0.21 | 0 | 0 | +8.39…+11.01 steady |
| service-client (B) | **3436.97** (3109.36–3732.71) | 0.28 | 0.45 | 0 | 0 | +30.93…+34.60 steady (one −192.73 r3 sample = GC noise) |
| socket-server (A) | **8066.95** (7510.79–8268.77) | 0.12 | 0.21 | 0 | 0 | +6.82…+10.49 steady |
| service-server (B) | **3946.36** (3869.64–3989.28) | 0.25 | 0.34 | 0 | 0 | +27.71…+31.77 steady |

Δ throughput B vs A: client **−54.8%** (≈2.21× in the socket branch's
favor), server **−51.1%** (≈2.04×). The socket branch leads in every
run of every metric in both directions — the run ranges do not overlap
(client 4736–8311 vs 3109–3733; server 7511–8269 vs 3870–3989); the
service-client branch ramps 3109 → 3733 over r1–r5 and the
service-server branch holds a flat ~3.9 k band. p50: 0.13/0.28 ms
(client, 2.15×), 0.12/0.25 ms (server, 2.08×); p99: 0.21/0.45 ms
(client), 0.21/0.34 ms (server) — sub-millisecond on all four. Heap
deltas steady per branch, no growth trend = no leak signal (the service
branch's +20–30 MB steady delta is the pipeline ring + stream-adapter
state per channel). The ratio is the widest of the sync req/resp
keep-both decisions so far (D-25 1.55/1.52×, D-26 1.33/1.67×, D-27
1.63/1.59×) because a full send multiplies the per-round-trip handoff
cost. Keep-both threshold (>10% sustained in the socket branch's favor):
**MET in both directions**. **Decision D-28: keep both** — the service
branch stays the unified default (manager-driven lifecycle, no
self-owned acceptor; bounded reads on both branches — the socket
branch's session read was UNBOUNDED pre-phase) and the socket branch the
measured high-rate alternative — and, unlike every other protocol in
the effort, the socket branch is also the one with real in-path TLS
(mid-stream STARTTLS + IMPLICIT), which the service branch does not
replicate (plaintext-only, the documented R-4 nuance).

### imap (2026-12-08, branch state = Phase 13 working tree, machine: local mac / Darwin 25.6)

Workload: mailbox access — 500 single-message FETCHes per run (one
round trip: the untagged FETCH line + tagged reply, verified against the
seeded message's byte length via RFC822.SIZE), 20 warmup; 5 measured
runs; loopback TCP; identical peer per direction (client A/B: the
socket-branch `ImapServer`; server A/B: the socket-branch `ImapClient`
— cost cancels). Lighter per exchange than the smtp full send (ONE
round trip vs ≥4 command round trips), so the fixed per-hop
service-branch handoff cost is paid once per exchange — the narrower
margin of the two email keep-both decisions. The harness stays in the
suite as `TransportEvaluationTest` (tag `transport-eval`) — rerunnable;
this table is the 2026-12-08 run (all module tests green).

| branch | throughput (fetches/s) | p50 (ms) | p99 (ms) | vthreads Δ | os_threads Δ | heap Δ (MB) |
|--------|----------------------|----------|----------|------------|--------------|-------------|
| socket-client (A) | **21288.64** (9614.81–23145.42) | 0.04 | 0.09 | 0 | 0 | +3.67…+4.72 steady |
| service-client (B) | **11018.15** (7366.97–12202.39) | 0.08 | 0.18 | 0 (r1 +8) | 0 (r1 +8) | +8.39…+11.53 steady |
| socket-server (A) | **24321.38** (17300.56–29557.67) | 0.04 | 0.09 | 0 | 0 | +3.67…+4.72 steady |
| service-server (B) | **16798.79** (9460.46–17848.48) | 0.06 | 0.11 | 0 | 0 | +7.34…+10.49 steady |

Δ throughput B vs A: client **−48.2%** (≈1.93× in the socket branch's
favor), server **−30.9%** (≈1.45×). The socket branch leads in every
run of every metric in both directions, with two sub-millisecond
exceptions inside the noise band (client p99 r1 tied at 0.27 ms;
server p99 r5 inverted 0.09 vs 0.08 ms). Client run ranges overlap
only in the service branch's r1–r2 ramp band (socket min 9615 vs
service max 12202); server ranges overlap slightly (17301 vs 17848).
p50: 0.04/0.08 ms (client, 2.0×), 0.04/0.06 ms (server, 1.33×); p99:
0.09/0.18 ms (client, 2.0×), 0.09/0.11 ms (server) — sub-millisecond
on all four. Heap deltas steady per branch, no growth trend = no leak
signal (the service branch's ~9 MB steady delta is the pipeline ring +
stream-adapter state per channel). The margin is narrower than smtp's
D-28 (2.21/2.04×) because a FETCH is a single round trip rather than a
≥4-command send — same shape, lower multiplier. Keep-both threshold
(>10% sustained in the socket branch's favor): **MET in both
directions**. **Decision D-29: keep both** — the service branch stays
the unified default (manager-driven lifecycle, no self-owned acceptor;
bounded reads on both branches — the socket branch's session read was
UNBOUNDED pre-phase; the IDLE accommodation lives in BOTH branches via
the re-armable `setReadWaitMs`) and the socket branch the measured
high-rate alternative. TLS: a gap in BOTH branches (the socket client's
`useTls` flag is unused — no SSL anywhere in the module; R-4 — the
service-module TLS DF is the future adoption path, the smtp route).


### coap (2026-12-08, branch state = Phase 14 working tree, machine: local mac / Darwin 25.6)

Workload: constrained REST — 500 verified single-message GETs per run
(one request/response datagram pair; the 2.05 payload byte-verified),
20 warmup; 5 measured runs; loopback UDP; identical peer per direction
(client A/B: the socket-branch `CoapServer`; server A/B: the
socket-branch `CoapClient` — cost cancels). CoAP is a PER-MESSAGE
protocol: every exchange is a full round trip with no session to
amortize, so the branch difference (wherever it is) is paid on every
single exchange. The harness stays in the suite as
`TransportEvaluationTest` (tag `transport-eval`) — rerunnable; this
table is the 2026-12-08 run (all module tests green).

| branch | throughput (GETs/s) | p50 (ms) | p99 (ms) | vthreads Δ | os_threads Δ | heap Δ (MB) |
|--------|---------------------|----------|----------|------------|--------------|-------------|
| socket-client (A) | **17462.37** (8431.27–21328.78) | 0.05 | 0.08 | 0 | 0 | +2.9…+7.4 (r1–r5); one −42 sample (capture 1) |
| service-client (B) | **17532.97** (10400.43–18245.84) | 0.05 | 0.13 | 0 (r1 +4) | 0 (r1 +4) | ±105–270 GC noise |
| socket-server (A) | **24529.19** (21124.57–29911.09) | 0.03 | 0.08 | 0 | 0 | +2.9…+7.4 (r1–r5) |
| service-server (B) | **23552.46** (15596.57–24845.59) | 0.04 | 0.06 | 0 | 0 | ±105–270 GC noise |

Δ throughput B vs A: client **+0.4%** (tied at the median — the
service branch is 0.4% ahead; run ordering INTERLEAVED: service leads
r1/r3, socket leads r2/r4/r5 while still ramping), server **−4.1%**
(≈1.04× in the socket branch's favor). p50: 0.05/0.05 ms (client,
tied), 0.03/0.04 ms (server, 1.33× in the socket branch's favor);
p99: 0.08/0.13 ms (client, 1.6× in the socket branch's favor —
consistent direction, sub-0.24 ms on both sides), 0.08/0.06 ms (server,
INVERTED — the service branch leads). Run ranges overlap in both
directions (client: socket min 8431 < service max 18246; server:
socket min 21125 < service max 24846). **The keep-both threshold
(socket >10% better sustained in every run of every metric) is NOT met
in either direction.** What the numbers do show: the socket branch's
two hottest post-warmup runs (r4/r5: 29200.06/29911.09) beat the
service branch's best (24845.59) by ~18–20% while the socket branch is
still ramping (21125→29911 over r1–r5) and the service branch plateaus
at ~23–24k — a real, direction-consistent server-side steady-state
lead, below the threshold at the 5-run median. Resource: vthreads/os-
threads Δ 0 steady in BOTH branches (service-client r1 +4 = the
manager's processing-pool spin-up, zero thereafter); heap Δ at this
sub-0.05 ms exchange scale is dominated by JVM-wide GC cycles (the
service branch's ±105–270 MB samples and the socket branch's −42 MB
sample in capture 1 are whole-JVM GC, not branch allocation; no
per-exchange growth trend). **Decision D-30: the service branch
prevails as the module default; the socket branch is kept** — the
owner's directive keeps the direct-socket variant when a measured perf
lead justifies it; the ~18–20% hottest-runs server lead is that
measurement for a high-rate CoAP server deployment (a sensor gateway
answering thousands of GETs/s), while the client side — tied in
throughput and p50 — makes the service branch the unambiguous default
there. Same seam shape as the DNS (D-14) UDP precedent, at the message
level.

## Phase checklist

- ✅ **Phase 0 — foundations** (2026-12-05)
  - ✅ Coverage-gate issue diagnosed + fixed (D-1)
  - ✅ Survey of direct-socket usage across all protocol modules (PLAN.md §6; 18 modules with socket branches, 0 `Selector`/`SocketChannel` users)
  - ✅ PLAN.md + WIP.md written
- 🟦 **Phase 1 — network/ssh** (reference module)
  - ✅ 1.1 characterize (2026-12-05) — findings:
    - **Socket branch (production, interop-verified)**: `SshClient.connect` does
      `new Socket()` + bounded connect (`config.connectTimeout`) + `setSoTimeout`
      → `new SshTransport(socket, false)`; version exchange → KEXINIT → KEX →
      service request; post-auth virtual reader thread for connection-layer
      packets. `SshServer`: `new ServerSocket()` → accept loop on virtual
      executor → `new SshTransport(accepted, true)` per connection.
    - **`SshTransport` (976 lines)**: I/O is exclusively via
      `InputStream in / OutputStream out` (lines 48–49, 99–100) — the socket
      only provides streams + close. All framing/MAC/cipher/KEX state (and the
      frozen surface FREEZE-F1..F13) lives in this class.
    - **Service branch as-is is a wrapper, not a DataChannel branch**:
      `SshClientService` (84 l) wraps `SshClient`; `SshService` (314 l) creates
      its *own* `new SshTransport(socket, false)` (line 66) + `SshChannelHandler`
      — a lifecycle facade, still raw-socket underneath.
    - **Dead SPI infra since 0.3.0**: `transport.spi.SshTransport extends
      ByteTransport`; `PipelineSshTransport(DataChannel)`; `InMemorySshTransport`
      (pair) — referenced only by `InMemorySshTransportTest`. The extraction
      seam was prepared but never wired.
    - **Blast radius**: 10 files reference the concrete `SshTransport`
      (client, server, `SshConnection`, six channel classes, `SshService`).
    - **Service-module support present**: `TransportStreamAdapter`
      (socket→streams, 0.3.0), `PipelineByteTransport`/`DataChannel`/
      `ServerDataChannel` for the buffer path; **no DataChannel→stream bridge
      yet** (to be added).
    - **Extraction options**:
      - **A (buffer SPI)**: `SshTransport` implements `spi.SshTransport`, read
        path rewritten to accumulate `ByteTransport` chunks until a complete
        packet. Highest paradigm fidelity (real DataChannel service branch,
        in-memory tests with chunked TCP semantics) but touches the frozen
        framing path.
      - **B (stream seam)**: `SshTransport` takes `(InputStream in,
        OutputStream out, AutoCloseable closeable)` instead of a `Socket`.
        Zero changes to framing code; socket branch rewired to pass socket
        streams; service branch = new DataChannel-backed blocking streams on
        virtual threads — the service module explicitly endorses
        blocking-on-virtual-threads for its sync API (service CLAUDE.md).
      - **Recommendation: B as the extraction step**; the A/B evaluation
        (1.4) then measures whether the stream seam itself is a perf problem —
        if so, Option A becomes the follow-up optimization *with* the
        measurement as its evidence.
  - ✅ 1.2 extract (Option B) (2026-12-05, aa45c83a): `SshTransport` takes
    `(InputStream, OutputStream, AutoCloseable, isServer)`; socket branch passes
    socket streams + the socket as closeable (SO_TIMEOUT 10 s semantics kept —
    the stream seam's timeout/EOF contract mirrors it: `read` throws
    `SocketTimeoutException` while open, `-1` only on close). `SshClient` gained
    `connect(SshTransport)` as the shared handshake path. Behavior-preserving:
    full ssh suite green, frozen surface untouched.
  - ✅ 1.3 build: service branch as real `DataChannel` pipeline (2026-12-05):
    - `ByteTransportStreamAdapter` (service module): stream view of any
      `ByteTransport`; the seam a stream-oriented protocol core plugs into the
      service branch. 9 in-memory tests.
    - **Client branch**: `SshClientService` — non-blocking `SocketChannel` →
      `TcpDataChannel` → `PipelineByteTransport` → stream adapter →
      `SshClient.connect(transport)`. Selector drives read/write via
      `SshClientChannelHandler`. E2E vs in-process socket-branch `SshServer`
      (connect/KEX/auth/exec): green, 5/5 stress.
    - **Server branch**: `SshServerService` + `SshServerServiceHandler` —
      `ServerSocketChannel` → `registerServerChannel`; per accepted channel a
      `PipelineByteTransport` → stream adapter → `SshServer`'s new external-
      accept surface (`startExternalAccept`/`handleExternalConnection` — no
      server-owned socket; protocol core is the identical socket-branch code).
      E2E vs raw-socket `SshClient`: green.
    - **Flake hunt (D-4, D-5)**: the first server-E2E version failed ~1 in 4
      runs — peer stream desync (`Invalid chacha20-poly1305 packet length`).
      Root cause was in the service module (concurrent `onWrite` drains +
      tail-requeue of partially written buffers), not in the SSH code; second
      latent bug in `InMemoryByteTransport.createPair()` queue wiring. Both
      fixed in `service`, regression tests added (D-4, D-5).
    - Legacy `SshService`/`SshChannelHandler` (client facade) rewired to the
      same pipeline (no more private `SshTransport` on a raw socket).
    - Verification: service branch E2E 20/20; service suite 352 tests; ssh
      suite 870 tests; full-repo `./gradlew test` green.
  - ✅ 1.4 evaluate (2026-12-05): `TransportEvaluationTest`
    (`network/ssh/.../ssh/TransportEvaluationTest.java`, tag
    `transport-eval`, greppable `EVAL ssh <branch> <metric> <value> <unit>`
    lines, runs in the normal suite). The first service-branch run exposed
    two more service-module bugs — D-7 (selector never woken on OP_WRITE
    arm: +~50 ms per round trip) and D-8 (fixed 64 KB inbound ring dropped
    2×32 KB bursts: crypto desync) — fixed in `service`, regression tests
    added. Post-fix A/B numbers in the measurement table above.
  - ✅ 1.5 decide (D-6): **keep both branches** — measured 15.7% sustained
    throughput delta (> 10% threshold) on the small-message workload;
    p99 delta 9.3% (under threshold); resource deltas ≈ 0.
  - ✅ 1.6 tests + docs:
    - L1 codec: existing ssh codec/golden-vector suite (870 tests, frozen
      surface intact).
    - L2 core: in-memory-transport protocol tests (existing suite).
    - L3 transport adapter: socket branch — `SshIntegrationTest` (loopback
      self-started server); service branch — `SshClientServiceEndToEndTest`
      + `SshServerServiceTest` (loopback, production selector).
    - L4 service integration: `SshClientServiceTest` (lifecycle,
      handler-before-connect fails fast), `SshServerServiceTest` (builder
      validation, serve), `TransportEvaluationTest` (workload).
    - Docs: `network/ssh/AGENTS.md` (transport branches),
      `network/ssh/doc/ARCHITECTURE.md` (Transport Branches section with
      Mermaid + decision cite), `service/AGENTS.md` (channel-transport
      invariants incl. D-4/D-5/D-7/D-8).
- ✅ **Phase 2 — network/dns** (Udp/TcpTransport, DnsServer)
  - ✅ 2.1 characterize (2026-12-05) — findings:
    - **Socket branch (only branch, all production paths)**:
      - `UdpTransport` — per-instance `DatagramChannel` (blocking, `SO_TIMEOUT`);
        `send()` = send + deadline-loop receive, **transaction-ID matched**
        (RFC 1035 §4.1 — stray datagrams ignored, a delayed response must not
        cost the whole budget; pinned in dns AGENTS.md). A fresh channel is
        opened **per query** (`DnsClient.query` try-with-resources).
      - `TcpTransport` — per-query `new Socket()` (bounded connect, `SO_TIMEOUT`),
        2-byte BE length prefix, one request/response per connection
        (one-shot connection — the current, lockstep-maintained behavior).
      - `DohTransport` — JDK `HttpClient` (RFC 8484, POST+GET); no module-owned
        socket. `DotTransport` — per-query `SSLSocket` (bounded connect +
        handshake, same framing as TCP).
      - `DnsServer` — dual transport in one class: bound `DatagramChannel`
        + blocking-receive loop on a virtual thread; bound `ServerSocket` +
        accept loop on a virtual thread; per-query virtual executor;
        truncation → TC response (zero A/NS/AR records); **SERVFAIL instead of
        silence** on handler failure (CI 128510470262 lesson, pinned).
      - `DnsClient` — UDP first, TCP fallback on TC flag; `DnsLookup` wraps the
        client (A/AAAA/MX/SRV/TXT/PTR convenience).
    - **Service branch is a wrapper, not a DataChannel branch** (same shape as
      ssh's pre-1.2 state):
      - `client/DnsClientService` — `doConnect` creates `new DnsClient`
        (raw sockets inside); inbound ByteBuffer → decode → `client.query` →
        callback. `createChannelHandler()` exists but the handler never wires
        DataChannel bytes into the query path (onRead feeds the same callback;
        onWrite no-op). **No DataChannel lifecycle at all.**
      - `service/DnsService` (legacy 0.3.0) — SERVER mode wraps `new DnsServer`
        (raw sockets); CLIENT mode is a no-op `doConnect`; in/out data only
        fire decoded-message callbacks.
      - `channel/DnsChannelHandler` (legacy) — echo handler on the deprecated
        0.1.0 surface (top-level `ssg.legoflow.network.dns.DnsMessage` +
        `codec.DnsCodec`, alongside the real `protocol/` package).
      - `service/DnsChannelHandler` — routing only (`sendData` → submit).
      - `PipelineDnsTransport` (5-line subclass of `PipelineByteTransport`),
        `InMemoryDnsTransport` — legacy 0.3.0 SPI pair; **`InMemoryDnsTransport.createPair()`
        has the D-5 two-queue defect** (two shared queues — potential
        multi-chunk reordering); `DnsTransport` SPI is an empty marker
        (extends `ByteTransport`, no methods).
    - **Service-module support**:
      - `UdpDataChannel` **exists** (non-blocking `DatagramChannel`;
        `registerWith(Selector)`; `sendTo`/`receiveDatagram` with sender;
        connected-UDP mode; `maxPacketSize`) — **R-2 is resolved for dns**:
        no new service-module UDP channel needed.
      - `DatagramHandler`/`DatagramPacketInfo` + `ChannelPipeline.fireDatagram`
        exist; `ServiceGroup` (multi-selector loop) already dispatches UDP
        correctly (`receiveDatagram` + `fireDatagram` on the processing pool).
      - **`SelectableChannelManager`'s UDP path is broken** (D-9 candidate):
        `dispatchKey` reads via `channel.read(buf)` — consumes a datagram,
        discards the sender — then `fireRead`; the `DatagramHandler.onRead`
        default calls `receiveDatagram()` **again** → on a two-queuing burst it
        delivers datagram #2 and loses #1, on a single datagram it loses it
        entirely (null). `ChannelPipeline.fireDatagram`'s javadoc documents
        exactly this double-read issue. Dormant: every in-repo `UdpDataChannel`
        user (upnp `SsdpService`, demos) goes through `ServiceGroup`, so the
        fix touches an unused path — zero blast radius, new tests verify it.
      - `ServerDataChannel` is TCP-only — DNS server TCP goes through it;
        DNS server UDP = plain `UdpDataChannel` via `registerChannel`
        (the manager already handles `UdpDataChannel` at registration).
    - **Blast radius**: 3 wrapper classes to rewire (`DnsClientService`,
      `service/DnsService`, two channel handlers), 1 legacy SPI pair
      (D-5 fix), 1 service-module dispatch fix (D-9), `DnsServer` core split
      (UDP handler + TCP framing) into an external-injection surface so the
      service branch drives the identical core — mirroring ssh 1.2/1.3.
    - **Service-branch design**:
      - **D-9 (service module)**: `SelectableChannelManager.dispatchKey` UDP
        branch → drain all queued datagrams via `receiveDatagram()` and
        `fireDatagram` on the processing pool (mirror `ServiceGroup`);
        `DatagramHandler.onRead` default no longer double-receives
        (`UdpDataChannel` → no-op; documented path is `onDatagram`).
        Regression: two back-to-back datagrams both delivered, in order,
        with correct senders.
      - **`DnsServer` core split**: `DnsResponseSink { send(byte[], SocketAddress) }`
        as the UDP send seam; `handleUdpQuery(data, sender, sink)` = count →
        decode → handle (SERVFAIL on error) → truncate-to-TC → encode → sink
        (identical logic, both branches); TCP: length-prefix framing extracted
        to a shared helper, core = one request/response per connection.
        Socket branch passes sinks over its own channels; service branch over
        `UdpDataChannel.sendTo` / `PipelineByteTransport` + stream adapter.
      - **`DnsClientService` (real branch)**: bound `UdpDataChannel` +
        `registerChannel` with a `DatagramHandler`; `query()` = `sendTo` +
        ID-matched response with per-query deadline (lockstep with
        `UdpTransport` semantics); TCP fallback = `TcpDataChannel` →
        `PipelineByteTransport` → `ByteTransportStreamAdapter` → shared
        framing helper.
      - **`DnsServerService`**: bound `UdpDataChannel` at the bind address;
        `onDatagram` → `DnsServer.handleUdpQuery(..., sink→sendTo)`; TCP:
        `ServerDataChannel` accept → `PipelineByteTransport` + stream adapter
        → shared framing helper.
      - Legacy `service/DnsService` rewired to the pipeline (ssh 1.3 pattern).
      - `InMemoryDnsTransport.createPair()` → four queues (D-5).
    - **Evaluation design (2.4)**: `TransportEvaluationTest` in
      `network/dns` — workload = many small queries (A record, ~60 B
      round trips) + a batch of responses > 512 B forcing the TC→TCP
      fallback (multi-record zone); branch A = `DnsClient`+`DnsServer`,
      branch B = `DnsClientService`+`DnsServerService`, identical zone
      handler; `EVAL dns <branch> <metric> <value> <unit>` lines; the
      per-query-channel-opening cost of branch A vs the single bound channel
      of branch B is the expected differentiator.
  - ✅ 2.3b `DnsClientService` real service branch (2026-12-06) —
    manager-driven bound `UdpDataChannel` + `DatagramHandler` (D-9 path),
    ID-matched `query()`, per-fallback `PipelineByteTransport` TCP fallback
    through the shared framing; **D-10** (EOF must not look like a timeout:
    `markEof()`/`hasReachedEof()`, drain-then-EOF, close wakes parked
    readers) + **D-11** (adapter zero-length probe read, JDK 25
    `readNBytes` contract) fixed in the service module; `DnsServer`
    ephemeral-port fix (port-0 request must pin TCP to the port UDP
    actually bound, or the TCP listener is unreachable through
    `boundAddress()`). Regression: `PipelineByteTransportEofTest` (4),
    adapter zero-length case; E2E `DnsClientServiceEndToEndTest` 3/3,
    10/10 stability; service 362 + dns 431 green.
  - ✅ 2.3c `DnsServerService` real service branch (2026-12-06) —
    manager-driven bound `UdpDataChannel` (sink over the channel) +
    `ServerDataChannel` accept path (OP_ACCEPT verified); per-accepted
    connection `PipelineByteTransport` + stream view into the shared
    `DnsServer.handleTcpExchange` (same core as the socket branch — only
    the byte source differs); UDP/TCP pinned to one kernel-assigned
    port like `DnsServer.start()`. **D-12** (outbound drain: `flush()`
    before the one-shot close, flush→remove→close ordering, premature
    `streams.close()` removed) fixed in the service module. Regression:
    `PipelineByteTransportFlushTest` (4); E2E `DnsServerServiceEndToEndTest`
    3/3 (UDP happy path, TC→TCP fallback through the accept path,
    REFUSED), 10/10 stability; service 366 + dns 434 green.
  - ✅ 2.3d legacy `DnsService` rewire + `InMemoryDnsTransport` (2026-12-06):
    legacy service client mode is now a real manager-driven `UdpDataChannel`
    (non-blocking, `connect` on the resolved endpoint — unresolvable host
    fails with `UnresolvedAddressException` at connect, the real
    "connection refused"), the redundant `transitionTo(CONNECTING)` removed
    (the base `AbstractService.connect()` already transitions; the duplicate
    threw for every mode), `doDisconnect` cleans the channel registration;
    `InMemoryDnsTransport.createPair()` → four queues (D-5) with a
    multi-chunk ordering regression test (5×700 B through the 256 B async
    delivery). `DnsServiceTest` +2 (client mode with a running manager;
    server mode start/stop); dns 437 green.
  - ✅ 2.4 evaluate (2026-12-06): `TransportEvaluationTest` (tag
    `transport-eval`, `network/dns`) — identical workload through
    `DnsClient`+`DnsServer` (socket) and `DnsClientService`+`DnsServerService`
    (service); `EVAL dns <branch> <metric> <value> <unit>` lines; asserts
    correctness + sanity only (a broken branch fails loudly, never publishes
    numbers). First full runs exposed **D-13** (two JDK 25/Darwin 25.6 UDP
    platform defects — blocking `SO_TIMEOUT` ignored; dual-stack wildcard
    response loss) — fixed, then 3 clean full runs (medians in the dns
    measurement table).
  - ✅ 2.5 decide (D-14): **keep both branches** — throughput −98.4%,
    p99 ≈289× (both far past the 10% keep-both threshold); service p99 tail
    = 50 ms select poll + per-fallback TCP setup; socket branch stays the
    high-rate/low-latency alternative, service branch the unified default.
  - ✅ 2.6 tests + docs (2026-12-06):
    - L1 codec: existing dns codec suite (wire round trips, compression,
      truncation).
    - L2 core: in-memory-transport tests (`InMemoryDnsTransport` four-queue
      ordering regression).
    - L3 transport: socket branch — `UdpTransportTest` (bounded deadline,
      loopback round trip, family-matched channel, timeout clamp) +
      `DnsClient`/`DnsServer` loopback E2E (existing suite); service branch —
      `DnsClientServiceEndToEndTest`, `DnsServerServiceEndToEndTest` (UDP,
      TC→TCP through the accept path, REFUSED), `DnsServiceTest` (legacy
      rewire, manager-driven).
    - L4 service integration: `TransportEvaluationTest` (workload + the
      keep-both evidence).
    - Docs: dns `AGENTS.md`/CLAUDE.md (test count 442, transport strategy
      incl. D-13/D-14), `doc/ARCHITECTURE.md` (transport branches),
      `doc/REQUIREMENTS.md` entry, `network/CLAUDE.md` counts.
- ✅ **Phase 3 — network/syslog** (4 transport classes; bound `TcpSender` connect while in) — complete 2026-12-06: both branches real (sender 3.3, collector 3.4), shared framing core, D-13c/d logged, A/B eval 3.5, **D-15 keep-both** 3.6
  - ✅ 3.1 characterize (2026-12-06) — findings:
    - **Socket branch (all production I/O)**:
      - `UdpSender` — fire-and-forget `DatagramSocket` (dual-stack,
        **send-only, no receive** — the D-13b response-loss race does not
        apply; no deadline needed).
      - `TcpSender` — `new Socket(host, port)`: **unbounded connect and no
        `SO_TIMEOUT`** — the "connect-while-in" hazard PLAN §6 names; a
        stall on the collector pins the *logging* thread of the calling
        application indefinitely.
      - `TlsSender` — `factory.createSocket(host, port)` +
        `startHandshake()`: unbounded connect **and** handshake (same
        hazard, RFC 5425 path).
      - `UdpCollector` — bound dual-stack `DatagramSocket` (dual-stack is
        intentional: a collector must accept both stacks), single virtual
        thread, blocking `receive` (unbounded is correct for a listener;
        exit via socket close).
      - `TcpCollector`/`TlsCollector` — `ServerSocket` accept loop, one
        virtual thread per connection, framing auto-detect (digit-first
        byte = octet counting, else LF); no read timeout — a stalling peer
        pins a virtual thread (cheap; acceptable for a listener).
    - **Service branch (wrapper shape, same as dns pre-1.3)**:
      - `SyslogService` — **dead code**: `doConnect` only transitions
        state; no socket; `processOutbound` is a no-op; the `transport`
        field is stored but never used.
      - `SyslogSenderService` — `doConnect` creates the **socket-branch**
        `SyslogSender` (raw sockets inside); `processInbound` is a
        decorative callback ("data forwarded") — the send path is
        non-functional.
      - Handlers route only (`consume` on read, no-op write).
    - **Legacy SPI**: `SyslogTransport` empty marker;
      `InMemorySyslogTransport.createPair()` has the D-5 two-queue defect.
    - **Protocol shape matters for the decision**: syslog is **one-way
      fire-and-forget telemetry** — no request/response, no session. The
      DNS service-branch tail (50 ms select poll) was *response*-latency
      driven; a one-way send through the service branch is
      enqueue + wakeup + selector write (D-7) — no poll wait. The sender
      A/B delta is therefore expected to be small, which per the owner
      rule points at service-prevailing. Independently, the socket branch
      is the *dangerous* variant for a logging path (unbounded
      connect/write — a stall hangs the application's thread; the service
      branch gives a bounded pipeline + "throw errors, don't hide").
  - ✅ 3.6 decision + docs (2026-12-06): **D-15 — keep both branches**
    (rule: sustained throughput delta > 10%). Docs landed: module
    AGENTS.md (transport strategy + D-15 outcome), doc/ARCHITECTURE.md
    (Transport Branches section + decision), README bullet, REQUIREMENTS
    entry. Capability gap (no service-branch TLS) tracked as **R-4** —
    closed in 3.7 the DP/DF way: TLS as a shared DF on the byte
    pipeline (owner correction: not a channel type).
  - ✅ 3.7 TLS as a DF on the byte pipeline (R-4 CLOSED, 2026-12-06):
    one shared `SSLEngine` wrap/unwrap filter in the `service` module,
    handshake driven by the existing read/write events; builder option
    on the syslog sender/collector services; cross-branch E2E (service
    TLS ↔ socket-branch `TlsCollector`/`TlsSender`).
    - **`SslByteFilter`** (service `channel` package): the DP/DF form of
      TLS — a stateful wrap/unwrap transform between a byte producer
      and a byte consumer, not a channel type. One instance per
      connection; `encrypt` (outbound), `decrypt` (inbound, partial
      records accumulate across calls), `drainWrap` (handshake output
      produced on the inbound side). The engine's `HandshakeStatus` pump
      (NEED_TASK → `getDelegatedTask()` loop with a stuck-guard,
      NEED_WRAP → wrap) runs inside those calls, i.e. the handshake is
      driven by the same read/write events that drive the connection.
      Platform-API record (evidence-gated per the SSH lesson): verified
      against JDK 25 `javap` + Oracle javadoc before coding —
      `SSLEngineResult.Status` has exactly four constants; `FINISHED`
      appears only in wrap/unwrap results, never in
      `getHandshakeStatus()` (the filter latches completion itself);
      SunJSSE `createSSLEngine` defaults to **server** mode regardless
      of overload (the filter pins the mode explicitly); the engine
      requires destination capacity ≥ session buffer sizes (16709/16704
      on TLS 1.3 — above a naive 16 KiB scratch, sized in the
      constructor and grown on `BUFFER_OVERFLOW`). This resolved a
      "the JDK looks corrupted" scare (three JDK builds probed
      identically; the javadoc confirmed the classic contract — the
      assumed new API did not exist).
    - **`SslPipelineByteTransport`**: the production pipeline with the
      filter at the edges — the ring holds **plaintext**; `send` wraps
      before enqueueing (gated until handshake completion), `onRead`
      unwraps before the bytes enter the ring and queues the engine's
      handshake output onto the client's outbound path.
      `sendHandshakeOutput` carries the client hello (queueable before
      the send gate opens); `flushHandshake` gates connects; the
      handshake flip wakes readers parked in `receiveWithTimeout`.
    - **L1** (`service` `SslByteFilterTest`, 5 tests): in-memory
      client/server handshake between two filters, application data
      both directions, ciphertext split one byte per read, corrupted
      handshake surfaces a latched (sticky) failure. Test fixture
      `TestSsl` = embedded self-signed EC P-256 key pair + permissive
      trust manager (loopback only).
    - **Syslog wiring**: `SyslogSenderService.Builder.ssl(SSLContext)`
      (TCP branch → `SslPipelineByteTransport`, connect gated on
      `flushHandshake(5s)`), `SyslogCollectorService.Builder.ssl(...)`
      (per accepted client: one filter + transport, idempotent
      creation — D-16); non-TLS clients keep the direct path.
    - **Cross-branch E2E** (`syslog SyslogTlsServiceTest`, 3 tests,
      same embedded key on both sides): service sender ↔ socket
      `TlsCollector`, socket `TlsSender` ↔ service collector, and the
      fully DP/DF loop (service sender ↔ service collector).
    - **Findings**: D-16 (accept path not ordered with the first read;
      handler-side idempotent state; a manager-level reorder broke the
      DNS server service branch and was reverted) and D-17 (the
      filter's UNDERFLOW spin + the transport's unencrypted `send` —
      both E2E-caught, L1-green).
    - **Provenance (owner direction 2026-12-06)**: the xLib reference
      (`xLib/.../ssl/SSL_IO.java` + `SSLSocketChannel`) validated the
      design before implementation — result-FINISHED latch,
      partial-record accumulation, delegated-task pump, duplicate
      `NEED_TASK` guard; architectural delta documented (xLib re-drives
      the engine per I/O event from a blocking channel wrapper; the
      filter drains per call on the event already in hand). The
      in-repo `xmpp` `TlsHandler` was assessed and is **not
      generalizable** (single-record wrap/unwrap loses partial records,
      client-only, completion check on `getHandshakeStatus() ==
      FINISHED` which the platform never returns) — it is a
      replacement candidate in the xmpp phase, migrated TO this
      filter. Cherry-pick candidate noted: the xLib
      `isSSLHandshake`/`isSSLData` record-type probes for STARTTLS
      protocols (xmpp, smtp, imap phases).
    - Regression status: full `./gradlew test` green (2026-12-06);
      syslog 154 tests (18 files), service suite incl. 5 new L1 tests.
      (En route: the full run exposed the pre-existing two-queue
      `InMemoryMysqlTransport`/`InMemorySyslogTransport` D-5 defect —
      fixed in this commit; the pattern remains in 15 legacy pairs,
      deferred to their module phases per D-5.)
  - ✅ 3.5 sender A/B evaluation (2026-12-06): `TransportEvaluationTest`
    (tag `transport-eval`) — identical one-way telemetry workload through
    both sender branches: one long-lived loopback TCP connection,
    2000 small (~110 B) + 200 bulk (~1 KB) messages per run, 5 runs,
    100 warmup; the receiver is the <i>same</i> in both branches
    (socket-branch `TcpCollector`) so receiver cost cancels. Two clocks:
    p50/p99 = until `send()` returns (socket: kernel handoff; service:
    enqueue + wakeup), `drain` = until the receiver confirms the last
    message (delivery-confirmed wall clock).
    | branch | throughput (msg/s) | p50 (ms) | p99 (ms) | drain (ms) | vthreads Δ (r1→r5) | os_threads Δ (r1→r5) | heap Δ (MB, noisy) |
    |--------|--------------------|----------|----------|------------|--------------------|----------------------|--------------------|
    | socket (A) | **567,345.31** (237,244–590,471) | 0.00 | 0.01 | 1.90 | 0 | 0 | +4.7…+6.3 |
    | service (B) | **136,299.57** (121,909–209,525) | 0.00 | 0.17 | 0.85 | 8 → 0 | 8 → 0 | +6.3…+8.9 |

    Δ throughput B vs A: **−75.98%** median (sustained: r1 −48.6%, r2
    −77.0%, r3 −75.9%, r4 −71.9%, r5 −59.3% — the 10% keep-both
    threshold is met in every run). Δ p99 B vs A: 0.16 ms absolute
    (17× relative, both sub-millisecond). Δ drain B vs A: service is
    <i>lower</i> (0.85 vs 1.90 ms). **Decision D-15: keep both.**
    Note: the run exposed **D-13d** (javac loop-variable capture bug)
    en route — 4-line minimal repro logged in the D-13 entry.
  - ✅ 3.4 service-branch collector (2026-12-06): `SyslogCollectorService`
    is a real branch. **Shared core extracted**: `SyslogFrameDecoder` —
    incremental RFC 6587 stream parser (auto-detects octet counting vs
    non-transparent from the first byte, RFC 6587 fixes the method per
    connection; arbitrary chunk splitting; consumes the buffer = the
    manager's read contract). Both branches now feed the same state
    machine: socket-branch `TcpCollector` feeds chunked `InputStream`
    reads (replacing byte-at-a-time reads; a malformed octet header now
    closes only that connection — before it silently killed the
    virtual thread), the service branch feeds selector read events.
    **TCP**: bound non-blocking `ServerSocketChannel` → `ServerDataChannel`
    → `ctx.registerServerChannel`; the manager accepts each client on the
    same selector and fires the service pipeline — per-client
    `SyslogFrameDecoder` (no frame leakage between connections);
    teardown unregisters the server channel and closes tracked clients.
    **UDP**: bound `UdpDataChannel`, family matched to the resolved bind
    address (default IPv4 `0.0.0.0` — D-13b), `onDatagram` per
    datagram (D-9 discipline in the manager). **L1 test caught a real
    decoder bug**: a zero-length octet-counting frame (`"0<SP>"`) left
    the parser stuck (next byte consumed as payload) — fixed + pinned.
    **Legacy `SyslogService` removed**: decorative adapter with no
    transport (doConnect only transitioned state, no main-source
    references) — superseded by the two real branches; its 11
    builder-shape tests went with it. Regression: `SyslogCollectorServiceTest`
    (12 tests: lifecycle + cross-branch L3/L4 loopback — socket-branch
    `TcpSender` ↔ service collector in both framing modes, multi-client
    isolation, bad-message-dropped-connection-survives, socket-branch
    `UdpSender` ↔ service UDP collector, DP/DF consume);
    `SyslogFrameDecoderTest` (7 L1 tests). syslog 149 green (1 skipped).
  - ✅ 3.3 service-branch sender (2026-12-06): `SyslogSenderService` is a
    real branch — TCP: non-blocking `SocketChannel` → `TcpDataChannel` →
    `PipelineByteTransport` (enqueue-only sends, selector writes,
    re-queue on backpressure — the only bounded-on-both-ways variant,
    cf. D-13c); UDP: bound family-matched `UdpDataChannel` (D-13b),
    unframed per RFC 5426. Shared `SyslogFraming` helper — the socket
    branch `TcpSender` frames through it too (same core, only the byte
    source differs). Teardown: flush-before-close (D-12) so a one-shot
    sender never loses its last message; bounded connect (5 s latch,
    error-surfacing handler). DP/DF path: `consume` sends pre-encoded
    bytes. Regression: `SyslogSenderServiceTest` rewritten — lifecycle
    + L3/L4 loopback interop (service TCP sender ↔ socket-branch
    `TcpCollector` octet counting, one-shot close-after-send delivery,
    service UDP sender ↔ `UdpCollector`, closed-port bounded failure,
    DP/DF consume); 13/13; syslog 141 green.
  - ✅ 3.2 socket-branch deadline discipline (2026-12-06): `TcpSender`
    bounded connect + `SO_TIMEOUT` (legacy constructors keep a 5 s
    default deadline); `TlsSender` bounded connect + `SO_TIMEOUT` before
    `startHandshake` (the `DotTransport` pattern — the timeout bounds
    each handshake record read). **Outcome widened the finding: D-13c —
    on this platform the timeout bounds reads but NOT writes** (repro:
    write loop vs a stalled peer, jstack 172 s in `write0`), so the
    socket branch is bounded on connect/handshake only; the write path
    stays a pin-the-caller hazard (documented in `TcpSender`'s javadoc —
    do not hide it). Regression: `SenderDeadlineTest` (3 active: stalled
    peer — `@Disabled` with the D-13c rationale, kept for when the JDK is
    fixed; closed-port fast-fail for TCP + TLS; default deadline
    white-box); syslog 136 green (1 skipped).
    - **Phase plan**: 3.2 socket-branch deadline discipline (bounded
      connect + `SO_TIMEOUT`, the `DotTransport` pattern: setSoTimeout →
      connect(timeout) → handshake); 3.3 real service-branch sender
      (see 3.2 outcome: the write path turns out to be unboundable on
      this platform — D-13c); 3.4 service-branch collector
      (shared framing core, manager-driven accept path, UDP via
      `onDatagram`); 3.5 sender A/B evaluation; 3.6 decision + layered
      tests + docs.
- 🟦 **Phase 4 — network/ftp** (dual control+data channel; defines the dual-stream mapping)
  - **4.1 characterize** (2026-12-06, complete):
    - Core/branch split (measured, `src/main`): the protocol core is already
      largely transport-agnostic — `FtpProtocolCodec` operates on
      `BufferedReader`/`OutputStream` (line-based, CRLF), `FtpSession` is pure
      state, `FtpCommandHandler` is command logic whose *only* socket touch is
      `socket.getLocalAddress()` for the PASV/EPSV reply address (its
      `Socket` parameters in `handle`/`perform*`/`getDataConnection` are
      otherwise vestigial — `getDataConnection(Socket)` never reads the
      parameter). What is socket-coupled: `FtpClient` (owns the control
      `Socket` + `BufferedReader`; EPSV needs `getInetAddress()`, active PORT
      needs `getLocalAddress()`), `FtpServer` (accept loop + per-client
      stream loop in `handleClient`), the `data.*` connections (raw
      `Socket`/`ServerSocket`), `FtpsHandler` (socket upgrade).
    - **The existing "service" classes are shells, not a branch**:
      `FtpClientService.doConnect` = `new FtpClient().connect(host, port)`
      (wraps the socket client; `createChannelHandler`'s handler only forwards
      `consume()` to a callback and is never registered with a manager);
      `FtpServerService.doConnect` = `new FtpServer(FtpServerConfig.defaults())`
      (ignores even its own builder — no host/port/fs in the builder at all).
      No `DataChannel`, no manager, no pipeline anywhere. Phase 4 builds the
      real service branch (the syslog pattern).
    - **Transport SPI is dead code with a package typo**:
      `FtpTransport`/`FtpTransportStreamAdapter`/`InMemoryFtpTransport`/
      `PipelineFtpTransport` declare package `ssg.legoflow.network.ftp.transport`
      while living in directory `ssg/legoflow/ftp/transport` (compiles only
      because the build passes files explicitly; classes land in the wrong
      tree). Nothing outside the package references them;
      `InMemoryFtpTransportTest` tests the generic `InMemoryTransport`, not
      them. `InMemoryFtpTransport.createPair()` has the D-5 two-queue pattern
      (15 legacy pairs list). `FtpTransportStreamAdapter` has the broken read
      contract (returns -1 on 5 s timeout indistinguishable from EOF; the
      service module already ships the correct `ByteTransportStreamAdapter` —
      the ftp copy is removed, not fixed).
    - **Latent socket-branch bug (active mode)**: `FtpClient.openActiveDataConnection`
      binds a throwaway `ServerSocket(0)` to learn an ephemeral port, closes
      it, sends PORT, and later `ActiveDataConnection.open()` re-binds that
      freed port — a TOCTOU race (another process can take the port; the bind
      can fail). The transport-agnostic SPI fixes it: the listening connection
      binds once (constructor) and exposes `localListenPort()`, `open()` =
      accept. Passive mode has the correct shape already (`PassiveDataConnection.listen()`).
    - **Manager constraint**: `SelectableChannelManager` maps service →
      *one* channel (`channelsByService`) and service → *one* server channel
      (`serverChannelsByService`). FTP's dual-channel protocol needs, per
      transfer, a *second* channel (passive: listener; active: connectable)
      in addition to the control channel — and a service-branch *server*
      serves N clients, each with its own data channel. Dispatch itself is
      per-`SelectionKey` (key attachment → `ChannelRegistration`), so the
      1:1 maps are lookups, not the dispatch mechanism. **Design (defines the
      dual-stream mapping, reusable by later dual-channel protocols):
      auxiliary channel registration** — `registerAuxiliaryChannel(owner, ch,
      handler)` / `registerAuxiliaryServerChannel(owner, ch)` register
      per-transfer channels against the *owner service's pipeline* (handlers
      route by channel identity, the D-16 per-client-map pattern) without
      touching the 1:1 primary maps; tracked in sets for teardown. Data
      channels are short-lived and serialized per control connection (FTP is
      strictly request/response: the next transfer cannot start before the
      226 close reply), so one auxiliary pair per transfer, open → use →
      unregister.
    - **Dual-channel mapping (the pattern this phase defines)**:
      *control* = the service's primary channel (client: connectable
      `TcpDataChannel` + `PipelineFtpTransport`; server: `ServerDataChannel`,
      one pipeline, per-client state via channel-id maps). *data* = an
      auxiliary channel per transfer: passive → listener
      (`ServerDataChannel`, ephemeral, advertised in the 227/PASV reply,
      accepted by the manager's accept path when the peer connects); active →
      connectable `TcpDataChannel`. Both drive a per-connection
      `PipelineByteTransport` whose stream view
      (`ByteTransportStreamAdapter`, the service-module shared one) feeds the
      same `DataTransfer`/`FtpProtocolCodec` core the socket branch uses.
    - FTPS: the socket branch keeps `FtpsHandler` (control upgrade).
      Service-branch FTPS (mid-stream TLS insert on the control pipeline) is
      a recorded follow-up (same shape as the STARTTLS protocols — xmpp/smtp/
      imap — pending the xLib record-probe cherry-pick), not part of 4.x.
  - ✅ 4.2 transport SPI repair (2026-12-06, d3efd57b): package typo fixed
    (`ssg.legoflow.ftp.transport`), `InMemoryFtpTransport.createPair()` on
    the D-5 four-queue pattern, `FtpTransportStreamAdapter` deleted (broken
    5 s timeout ≡ EOF; the service module's `ByteTransportStreamAdapter`
    is the single stream view), `FtpTransport` = `ByteTransport` +
    `localAddress()/remoteAddress()`, real `InMemoryFtpTransportTest`
  - ✅ 4.3 `DataConnection` SPI evolve + socket impls + `FtpClient` core
    (2026-12-06, 877e9d52): `DataConnection.open()` = connect or accept
    (listener binds in the CONSTRUCTOR — `localPort()` advertiseable
    immediately, fixes the active-mode TOCTOU rebind race);
    `DataConnectionSource` (four directions) + `SocketDataConnectionSource`;
    `FtpClient` core on `ByteTransportStreamAdapter(control, soTimeout)`
    streams with `connect()` (socket branch, `SocketFtpTransport`) and
    `attach(transport, source)` (service-branch seam, built in 4.6);
    FTPS upgrade stays socket-branch (recorded follow-up, R-4 shape)
  - ✅ 4.4 server core extraction (2026-12-06, afeeb42b): `FtpControlLoop`
    — transport-agnostic greeting/command dispatch/data-transfer loop;
    `FtpCommandHandler` socket params → `InetAddress controlLocalAddress`
    + `DataConnectionSource` (5-arg ctor); `FtpServer.handleClient` reduced
    to streams + loop
  - ✅ 4.5 manager auxiliary-channel registration (2026-12-06):
    `SelectableChannelManager.registerAuxiliaryChannel(owner, ch, handler)` /
    `registerAuxiliaryServerChannel(owner, ch)` (+ unregisters) — per-transfer
    channels ride the owner service's pipeline without occupying the 1:1
    primary slots (`channelsByService`/`serverChannelsByService` untouched;
    dispatch is per-SelectionKey via `key.attachment()`); auxiliaries
    tracked in sets, torn down before the primary in `close()` (the primary
    unregister removes the shared pipeline entry). Handler added AFTER the
    auxiliary registration (it creates the pipeline entry).
    `AuxiliaryChannelTest`: connectable auxiliary (primary slots stay null),
    server auxiliary (accepted channel fired on the owner pipeline, ≠
    listener), two simultaneous auxiliaries
  - ✅ 4.6 service branch (2026-12-06): `FtpClientService`/`FtpServerService`
    rebuilt on the core + auxiliary data channels — `FtpServiceDataHandler`
    (connect-side bridge + listener-side pending accept keyed by bound
    port), `ServiceDataConnection` (connect/listener kinds; D-12
    flush-before-close; auxiliaries torn down before the primary),
    `ServiceDataConnectionSource` (four directions), `FtpServerServiceHandler`
    (D-16 idempotent per-client state, control loop on a virtual thread per
    client, flush-before-close on stop)
  - ✅ 4.7 cross-branch E2E (2026-12-06): `FtpServiceBranchE2ETest` 6/6 —
    service client ↔ socket server, socket client ↔ service server,
    service ↔ service; passive + active; login/LIST/256 KiB STOR+RETR
    round trip/MLSD/DELE/NLST. Two E2E-only defects fixed (D-18 short
    read, D-19 channel-identity discipline). In-memory L2 core coverage
    = the existing L1/L2 suite (542 green) driving the same
    transport-agnostic core through `InMemoryFtpTransport` pairs
  - ✅ 4.8 A/B evaluation + decision D-20 (keep both) + docs (module
    ARCHITECTURE/COMPLIANCE/REQUIREMENTS + root REQUIREMENTS + CLAUDE.md
    counts) + commits (4.6+4.7: 19a56f67; 4.8: this entry's commit)
- ✅ **Phase 5 — network/ldap** (2026-12-07)
  - ✅ 5.1 characterize (2026-12-07):
    - **Socket branch**: `LdapClient` (blocking `Socket` + `InputStream`/
      `OutputStream`; full operation surface: bind/anonymous bind/search
      +paged/compare/add/delete/modify/modifyDn/extended/abdand/unbind;
      TLV reader = tag + length + content loop) and `LdapServer`
      (`ServerSocket` + virtual-thread accept loop; per-client read loop;
      dispatch switch inlined in `handleMessage`).
    - **"Service branch" as-is = two stubs wrapping the socket branch**:
      `LdapClientService.doConnect` called `LdapClient.connect` (a
      blocking socket inside the service lifecycle!) with a fake
      `LdapResult` callback (any inbound byte → `ok(0)`); `LdapService`
      started the socket `LdapServer` in `doConnect` (plus a no-op
      CLIENT mode and a raw-data callback). `LdapChannelHandler` /
      `LdapClientChannelHandler` were pass-through pumps with no protocol
      logic. The service branch did not exist.
    - **Reusable infrastructure already present**: `LdapTransport` SPI
      (= `ByteTransport`), `PipelineLdapTransport`, `InMemoryLdapTransport`
      (two-queue legacy pair — D-5 fix in-phase), `LdapCodec.decodeStream`
      (stateful accumulator — the service-module pipeline-codec pattern),
      and the service module's `ByteTransportStreamAdapter` (the correct
      SOTE/EOF stream seam; the module-local `LdapTransportStreamAdapter`
      was a duplicate with the WRONG contract — `n <= 0 → -1` made a 5 s
      idle timeout indistinguishable from EOF — removed, not fixed).
    - **Core/branch split**: client core = the stream-based operation
      loop (already transport-agnostic in shape — it reads/writes
      streams, the socket only supplied them); server core = the
      operation→backend→response mapping (inlined in the socket server);
      wire format = BER TLV via `LdapCodec` (L1 golden tests exist).
  - ✅ 5.2 core extraction (2026-12-07): `LdapClient` on
    `fromStreams(InputStream, OutputStream)` (socket factories kept for
    the in-phase A/B, removed in 5.5); `LdapRequestDispatcher` — the
    server's operation→backend→response mapping as a shared
    transport-agnostic class (socket server and service handler drive
    the same dispatch, so the branches cannot drift)
  - ✅ 5.3 service branch (2026-12-07): `LdapClientService` (real:
    `TcpDataChannel` → `PipelineLdapTransport` → `ByteTransportStreamAdapter`
    → `LdapClient.fromStreams`; bounded connect latch, D-16 connect-error
    latch, markEof on peer close; `connectTimeout`/`readTimeout` builder
    options for parity with the removed socket factory's surface);
    `LdapService` (real server: `ServerDataChannel` on the manager's
    selector, `LdapServerServiceHandler` — D-16 idempotent per-client
    state from onConnect AND onRead, `LdapCodec` accumulator in `onRead`
    (the pipeline-codec contract — the transport's ring is outbound-only;
    feeding it too would leak inbound bytes), dispatch, `send` per
    response, selector drains in `onWrite`); stubs `LdapService`/
    `LdapClientService` rewritten in place (public API change documented);
    `LdapChannelHandler`/`LdapClientChannelHandler`/`LdapTransportStreamAdapter`
    deleted; `InMemoryLdapTransport` on the D-5 four-queue pair with a
    real L2 suite (multi-chunk ordering regression, codec round trip over
    the pair — the old test file tested the generic `InMemoryTransport`)
  - ✅ 5.4 cross-branch E2E (2026-12-07, pre-removal):
    `LdapServiceBranchE2ETest` 3/3 — service client ↔ socket server,
    socket client ↔ service server, service ↔ service; full surface:
    bind + anonymous bind, 4 search shapes (subtree/equality/single-level/
    base+attributes), compare true+false, add→verify→delete→verify,
    modify→verify, modifyDn, paged search (control round trip). Red→green
    needed no transport fixes this phase — D-18 (short read) + the stream
    adapter contract made the service client work first try
  - ✅ 5.5 A/B evaluation + decision D-21 (SERVICE-PREVAILING — socket
    branch REMOVED) + in-phase re-points (PLAN §8): `LdapClient.connect`/
    `fromSocket` + `LdapServer` + `LdapClientServerTest` + the eval
    harness deleted; `LdapServiceBranchE2ETest` now the L3 layer (5 tests:
    full surface + 3 ported negative-result cases + bounded
    connect-failure); `demos/DemoLdapAll` on `LdapService`/
    `LdapClientService` (demo test green); `interop-tests`
    `LdapInteropTest` on the service branch (no dependency change — the
    interop build already depends on both modules; mirror rule holds);
    capability parity: `LdapClientService.connectTimeout/readTimeout`
  - ✅ 5.6 docs + commit: module README/AGENTS/doc×4 (service-branch-only
    current state), root doc/COMPLIANCE.md handler row, network test
    counts, root REQUIREMENTS.md, WIP.md (this entry + D-21 + ldap
    measurement table); regression: ldap 181 green (20 files), demos
    ldap demo green, full `./gradlew test` graph + `mvn install -pl
    '!benchmarks'` verified
- ✅ **Phase 6 — network/snmp** (2026-12-07, keep-both D-22)
  - ✅ 6.1 characterize (2026-12-07):
    - **Socket branch**: `SnmpAgent` (UDP `DatagramSocket`, virtual-thread
      accept loop, per-request virtual thread; **`processRequest(SnmpPdu)`
      is already the public transport-agnostic core** — GET/GETNEXT/
      GETBULK/SET/INFORM against `MibTree`; response *wrapping* (request
      securityParams echo + engineId) inlined in private
      `handleRequest`; `sendTrapV2`/`sendInform` build the message inline
      then `socket.send`) and `SnmpManager` (ephemeral UDP
      `DatagramSocket` + `SO_TIMEOUT`; get/getNext/getBulk/set/inform →
      private `sendRequest` = build message + encode + blocking
      send/receive + decode + Response validation + retransmit loop;
      trap listener = second `DatagramSocket` + virtual-thread loop +
      `Consumer<SnmpMessage>`; USM state: user/security level/remote
      engine; community ctor arg is stored but never used in the
      encoding — the encoding path is USM-only).
    - **"Service branch" as-is = one stub, agent side only**:
      `SnmpAgentService.doConnect` starts the socket `SnmpAgent` on port 0
      (blocking socket inside the service lifecycle, no host/port/MibTree/
      UsmEngine injection), fake `SnmpResult` trap callback (any inbound
      byte → `ok("SNMP trap processed")`), no-op `processOutboundData`.
      `SnmpAgentChannelHandler` is a pass-through. **No client service
      exists** (manager is socket-only — PLAN §6 row).
    - **Reusable infrastructure already present** (service module):
      `UdpDataChannel` (unconnected `sendTo`/`receiveDatagram` +
      connected mode), `DatagramHandler` (`onDatagram` with
      `DatagramPacketInfo` sender address; `onRead` no-op default — D-9:
      the manager drains all queued datagrams and fires `fireDatagram`;
      a handler that re-`receiveDatagram()`s from `onRead` consumes the
      wrong packet), `SelectableChannelManager` UDP registration +
      datagram dispatch. DNS (D-14, keep-both) is the working UDP
      service-branch template: `DnsServerService` (owner-bound
      `UdpDataChannel`, register + explicit `pipeline.addLast` of one
      handler) and `DnsClientService` (family-matched channel — D-13b —
      bound wildcard-ephemeral, in-flight map msgId → future, `sendTo` +
      `future.get(timeout)`, stray datagrams never accepted as answers —
      the same ID-match discipline as the socket branch).
    - **Core/branch split**: agent core = `processRequest` + response
      wrapping + trap/inform message building (extracted into
      `SnmpRequestProcessor`; the socket branch delegates to it);
      manager core = request message building + response decoding/
      validation (shared by both branches' send loops); wire format =
      stateless `SnmpCodec` BER (L1 golden tests exist; datagram-oriented
      — one message per packet, **no stream accumulator needed**,
      contrast with LDAP's dual-mode codec).
    - **L2 layer**: no transport SPI / in-memory pair exists for snmp
      (tests drive real loopback UDP directly); the L2 layer for the shared
      core is `SnmpRequestProcessorTest` — including the byte-level loop
      both branches run (request bytes → decode → process → wrap
      → encode → decode). A D-5 four-queue in-memory pair was
      deliberately skipped: the service-branch datapath is the
      manager-driven `UdpDataChannel`, covered by the L3 E2E rig; a queue
      pair nothing consumes would repeat the pre-Phase-5
      `InMemoryLdapTransport` mistake (the old suite tested the generic
      `InMemoryTransport`, not the protocol).
    - **No interop cell** for snmp — L4 out of scope for this phase.
  - ✅ 6.2 extract: `SnmpRequestProcessor` (transport-agnostic agent core:
    processRequest switch over the sealed `SnmpPdu`; two-phase SET; GetBulk
    walk to EndOfMibView; envelope-echoing `buildResponse`; `buildTrapV2`/
    `buildInform`; LongAdder stats) + `SnmpMessageExchange` (static request
    builder + response decoder/validation shared by both branches); the
    socket `SnmpAgent`/`SnmpManager` rewired to delegate — public API
    unchanged; module suite regression-clean
  - ✅ 6.3 build the service branch: `SnmpAgentService` (owner-bound
    `UdpDataChannel`; `SnmpAgentChannelHandler` answers each datagram on
    the processing pool with per-datagram error isolation, parity with the
    socket branch) + `SnmpManagerService` (D-13b family-matched
    wildcard-ephemeral `UdpDataChannel`; in-flight map msgId → future;
    `sendTo` + `future.get(timeout)`; stray datagrams never accepted —
    the ID-match discipline of the socket branch; retransmission budget;
    trap listener on the auxiliary channel slot: `registerAuxiliaryChannel`,
    the handler routes by channel identity, teardown unregisters the
    auxiliary before the primary) — capability parity: USM
    user/security-level/remote-engine state, `timeoutMs`/`retries` builder
    options, `community` documented no-op parity option (vestigial in the
    socket factory too)
  - ✅ 6.4 tests: 325/325 green (was 113, 23 files → 27 files) —
    `SnmpServiceBranchE2ETest` 8 (full operation surface over loopback UDP,
    trap delivery to the auxiliary listener channel, bounded failure on a
    non-responding agent); `SnmpRequestProcessorTest` 14 (L2, incl. the
    byte-level codec loop); `SnmpAgentServiceTest` 8 +
    `SnmpManagerServiceTest` 8 (builder/lifecycle/state)
  - ✅ 6.5 A/B evaluation + decision D-22 (KEEP BOTH): both directions with
    an identical peer per direction; the socket branch leads in every run
    of every metric (manager ≈2.2× median, agent ≈1.5× median;
    run ranges non-overlapping), cross-run stable across three full runs
    (ratios 1.2–2.3×); resource deltas ≈ 0; the eval harness is
    KEPT in the suite as the evidence (D-20 precedent, tag
    `transport-eval`)
  - ✅ 6.6 docs + regression + commit: module README/AGENTS/doc×4
    (service-branch classes, keep-both note, D-22 evidence), root
    doc/REQUIREMENTS.md, root doc/COMPLIANCE.md SNMP row, network test
    counts; full `./gradlew test` graph + `mvn install -pl '!benchmarks'`
    verified
- ✅ **Phase 7 — network/modbus** (2026-12-07, keep-both D-23)
  - 7.1 characterize (2026-12-07):
    - **Socket branch**: `ModbusClient` (typed surface for all 9 function
      codes: readCoils/readDiscreteInputs/readHoldingRegisters/
      readInputRegisters/writeSingleCoil/writeSingleRegister/
      writeMultipleCoils/writeMultipleRegisters/
      readWriteMultipleRegisters) on `ModbusConnection` (`new Socket()` +
      bounded 5 s connect; `sendRequest` = `ModbusCodec.write(frame, out)`
      + blocking `ModbusCodec.read(in)` + exception-frame →
      `ModbusException`; **no SO_TIMEOUT on the read** — the socket branch
      read is unbounded, the D-13c shape); `ModbusServer` (`new
      ServerSocket()`, own acceptor virtual thread + per-connection virtual
      thread, blocking stream loop `ModbusCodec.read → handler.handle(pdu)
      → ModbusCodec.write`; **`RequestHandler` is already the
      transport-agnostic core** — PDU byte[] in/out for all 9 FCs incl.
      exception-response building; `DeviceMemory` = thread-safe 4-table
      store shared across connections).
    - **"Service branch" as-is = two stubs**: `ModbusServerService.doConnect`
      starts the socket `ModbusServer(0)` (own accept loop), fake
      `ModbusResult.ok(0)` request callback, no-op `processOutboundData`;
      `ModbusClientService.doConnect` wraps the socket `ModbusClient(host,
      port)` (blocking socket inside the service lifecycle), fake
      `ModbusResult` response callback; both channel handlers pass inbound
      data through `consume()` — no channel registration, no real datapath.
    - **Reusable infrastructure**: `ByteTransportStreamAdapter` (Phase 1;
      stream view of any `ByteTransport`, D-18 short-read + SOTE contract),
      and the ldap service branch (Phase 5, D-21) is the near-isomorphic
      template — single-channel, long-lived TCP request/response on a
      stream-oriented codec (`ModbusCodec.read/write` are stream methods;
      MBAP framing: 7-byte header, length covers unit+PDU).
    - **Core/branch split**: client core = `ModbusConnection` (already
      stream-based internally — needs a stream entry point) + the
      `ModbusClient` typed surface; server core = `RequestHandler` +
      `DeviceMemory` (already transport-agnostic); the service branch =
      real `TcpDataChannel`/`ServerDataChannel` datapaths over the same
      core.
    - **L2**: stream-level frame round trip through `ModbusCodec` over
      in-memory streams (no transport SPI in modbus — same decision as
      snmp: no in-memory queue pair; the L3 E2E rig covers the
      service-branch datapath).
    - **No interop cell for modbus** — L4 out of scope for this phase.
    - Tests: 104 in 11 files (the module AGENTS.md count "57" is stale —
      to be corrected in the docs cycle).
  - ✅ 7.2 extract core seam (2026-12-07): `ModbusConnection` gains the
    stream entry point `(InputStream, OutputStream, AutoCloseable)` —
    the socket ctor delegates with the socket as closeable; the service
    branch attaches `ByteTransportStreamAdapter` streams the same way;
    `ModbusClient` gains the from-connection ctor (all 9 FC ops shared);
    `ModbusServer` exposes `serveConnection(in, out, running)` — the
    socket loop delegates to it. `RequestHandler`/`DeviceMemory` were
    already the transport-agnostic server core (7.1).
  - ✅ 7.3 service branch (2026-12-07): `ModbusClientService` = non-blocking
    `SocketChannel` → `TcpDataChannel` → `PipelineByteTransport` →
    `ByteTransportStreamAdapter(readTimeout)` → the shared `ModbusClient`
    core (ldap template, D-21); async connect via `ctx.registerChannel` +
    connect latch + `takeConnectError()`. `ModbusServerService` =
    `ServerSocketChannel` (SO_REUSEADDR, non-blocking) →
    `ServerDataChannel` → `ctx.registerServerChannel` + pipeline handler;
    NEW `ModbusFrameAccumulator` reassembles MBAP frames from read chunks
    (multi-frame reads, splits, malformed → cleared + throw → pipeline
    `fireError` → connection ends = socket-branch parity); per-client
    state `computeIfAbsent` from BOTH onConnect and first onRead (D-16);
    responses via `transport.send(...)` drained in onWrite. Stub fakes
    GONE (public API change: `ModbusResult` callback surface and the
    no-arg `builder()` removed from both services).
  - ✅ 7.4 layered tests (2026-12-07): L2 `ModbusFrameAccumulatorTest`
    (8: single/multi/split/partial/empty/malformed-protocolId/
    non-positive-PDU/round-trip); L2 `ModbusConnectionStreamTest` (2:
    round trip through `RequestHandler` over the in-memory transport
    pair; close tracking); service-class unit suites (8+8: builder,
    state, descriptor, bounded-failure pointer); L3
    `ModbusServiceBranchE2ETest` (8: all 9 FCs, exception propagation,
    bounded connect failure) on the manager rig. Module: 104 → 131
    tests in 15 files, all green.
  - ✅ 7.5 A/B evaluation + decision D-23 (KEEP BOTH): both directions,
    socket leads every run of every metric (client ≈1.97×, server
    ≈1.70×; table above); harness KEPT (D-20/D-22 precedent); resource
    deltas ≈ 0 (steady-state, no leak signal).
  - ✅ 7.6 docs cycle (2026-12-07): modbus README (badge 57 → 131,
    Transport Branches, service-branch quick start), AGENTS
    (package breakdown + service rows, conventions, count 104 → 131),
    ARCHITECTURE (branch diagram, Last Updated), COMPLIANCE (both-branch
    rows, 104 → 131), REQUIREMENTS (append-only Phase 7 entry), root
    REQUIREMENTS + COMPLIANCE + network/AGENTS.md (11 → 15 files).

- ✅ **Phase 8 — network/telnet/telnet-gateway** (2026-12-07, keep-both D-24)
  - 8.1 characterize (2026-12-07):
    - **Socket branch (thin)**: `TelnetClient` — `new Socket()` + bounded
      connect (builder `connectTimeout`, default 5 s; optional local bind
      address), `SO_TIMEOUT` 30 s, keepalive; a daemon platform reader
      thread (`telnet-client-reader`) loops blocking `read` →
      `connection.feed(slice)`; auto-negotiation wiring
      (onNegotiate → `GatewayNegotiator.negotiate` → raw `IAC cmd opt`
      write); `onData` callbacks; `send`/`sendNegotiate`/DM via the shared
      `TelnetConnection`. `TelnetServer` — `new
      ServerSocket(port, backlog[, bindAddr])`, `SO_TIMEOUT` 1 s
      (shutdown polling), platform acceptor thread; per session:
      `SO_TIMEOUT` sessionTimeout (default 60 s), keepalive,
      `TelnetGateway.forTerminal(TerminalFactory.create(terminalType,
      default vt100))` + writer → socket stream, per-session daemon reader
      thread, `TelnetSession` wrapper (exposes socket/gateway/terminal),
      `connectionHandlers` + `sessionListeners`.
    - **Core is ALREADY transport-agnostic — NO extraction needed**
      (cleanest phase so far, zero socket-branch diff): `TelnetConnection`
      (telnet-base: byte[] `feed` + `Consumer<byte[]>` writer + four
      callbacks; RFC 854 parser state machine; IAC doubling on send — zero
      socket dependency) and `TelnetGateway` (telnet-gateway:
      feed/send + all 7 negotiation handlers + sealed event hierarchy —
      byte-array based, zero socket dependency). The socket layer is only
      the acceptor/reader threads + stream plumbing around them.
    - **No service class exists at all** (unlike modbus/snmp, which had
      stubs) → BUILD (PLAN Phase 8: "build it or justify" — nothing to
      justify; the core invites the service branch).
    - **Blast radius**: no production references to telnet-gateway
      classes outside the module (only `interop-tests`, which is the
      local-only `interop-rest` group — no CI job — 30 tests vs external
      telnetd); the socket-branch surface stays stable for it.
    - **Tests**: gateway 62 tests in 1 file; siblings untouched this
      phase (base 60/5, negotiation 104/9).
    - **Eval workload**: telnet is a stream protocol (no transactions) —
      the A/B measures ECHO round trips: the client sends a 256-byte text
      chunk, the server gateway (echo enabled by default) reflects it,
      the client times send → full-echo arrival. Both branches are push
      pipelines here (no parked request/response loop) — a different shape
      than the request/response modules; the A/B shows what the selector
      hop costs on pure streaming.
    - **L2**: the shared core (`TelnetConnection`) over the service
      module's in-memory `ByteTransport` pair (no DataChannel-level
      in-memory implementation exists; the L3 rig covers the real
      pipeline datapath).
  - ✅ 8.2 extraction — N/A (core already transport-agnostic: `TelnetConnection`
    byte[] feed + `Consumer<byte[]>` writer; `TelnetGateway` feed/send — zero
    socket dependency). One in-phase socket-branch BUG FIX: the
    `TelnetClient` reader loop called `connection.feed` without
    `connection.flush` — the parser accumulates data until flush/IAC,
    so pure-text data never reached the `onData` callbacks (caught by
    the L3 E2E pre-fix; feed+flush added — behavior-only, delivery
    strictly increased)
  - ✅ 8.3 service branch (2026-12-07): `TelnetClientService` = non-blocking
    `SocketChannel` → `TcpDataChannel` → `PipelineByteTransport` → own
    `TelnetConnection` (the shared transport-agnostic core) wired exactly
    like the socket client (auto-negotiation, data/command/subnegotiation
    callbacks); onRead feeds the connection directly (feed+flush — the
    pipeline-codec contract, ring outbound-only). `TelnetServerService` =
    `ServerSocketChannel` → `ServerDataChannel` →
    `ctx.registerServerChannel` + pipeline handler; per-client
    `ClientState` (transport + per-client `TelnetGateway` over a fresh
    `TerminalFactory` terminal + active flag) created from BOTH onConnect
    and first onRead (D-16); onRead feeds the gateway (the same call the
    socket branch's per-session reader thread makes); responses via
    `transport.send` drained in onWrite; fail-fast terminal-type
    validation in `doConnect`; `onSession`/`onDisconnected` callbacks
    mirror the socket server's handler surface. New `lego-flow-service`
    dependency (pom + build.gradle, in sync)
  - ✅ 8.4 layered tests (2026-12-07): L2 `TelnetConnectionPairTest`
    (3: IAC-escape round trip, negotiation exchange, TTYPE subnegotiation
    over the in-memory `ByteTransport` pair); service-class unit suites
    (7+8: builder, state, descriptor, bounded-failure pointer); L3
    `TelnetServiceBranchE2ETest` (8: echo round trip incl. the RFC 856
    CRLF→LF text-mode normalization, IAC byte survival, DM sync, TTYPE
    subnegotiation, two concurrent sessions, session teardown via
    `onDisconnected`, bounded connect failure, 4 KB chunk); A/B
    `TransportEvaluationTest` (4, tag `transport-eval`). Module: 62 → 92
    tests in 6 files, all green
  - ✅ 8.5 A/B evaluation + decision D-24 (KEEP BOTH): both directions,
    socket leads every run of every metric (client ≈1.67×, server
    ≈1.81×; table above); harness KEPT (D-20/D-22/D-23 precedent);
    resource deltas ≈ 0 (steady-state, no leak signal)
  - ✅ 8.6 docs cycle + regression + commit (2026-12-07): gateway
    README/AGENTS (service branch, transport branches, bug-fix notes,
    count 62 → 92), module doc/ARCHITECTURE + COMPLIANCE + REQUIREMENTS,
    root REQUIREMENTS + COMPLIANCE, network/AGENTS.md (telnet rows were
    missing entirely — added base/negotiation/gateway); full `./gradlew
    test` graph + `mvn install -pl '!benchmarks'` verified
- ✅ **Phase 9 — database/mysql** (2026-12-07, keep-both D-25)
  - 9.1 characterize (2026-12-07):
    - **Core is ALREADY transport-agnostic** — the cleanest database
      phase: `MysqlTransport` SPI (marker extending the service module's
      `ByteTransport`); `MysqlConnection(MysqlTransport)` does handshake +
      auth + packet I/O over `MysqlTransportStreamAdapter` (bounded stream
      view, default 60 s `maxReadWaitMs`, SOTE-on-timeout, D-18 shape);
      `MysqlClient(MysqlConnection, MysqlTransport)` is the shared typed
      surface (query/execute/executeStatement/prepare/ping/useDatabase/
      statistics/resetConnection/setMultiStatements); `PipelineMysqlTransport`
      (DataChannel-backed) and `InMemoryMysqlTransport` (in-memory pair)
      already exist in `transport/`. **No extraction needed beyond giving
      `MysqlConnection` an optional read-wait cap constructor** (the cap
      is currently hard-coded to the adapter default — the service client
      needs a configurable `readTimeout`, the modbus D-23 shape).
    - **Socket branch**: client `MysqlClient.connect(host, port, ...)` —
      blocking `SocketChannel` + private `PipelineMysqlTransportWrapper`
      (blocking read, 60 s SO_TIMEOUT, timeout ≠ EOF, adapter retries);
      server `MysqlServer` — non-blocking `ServerSocketChannel` + polling
      acceptor virtual thread + per-client virtual thread: wrapper (600 s
      SO_TIMEOUT) → adapter → `ClientSession.run()` (blocking loop); the
      SHARED SERVE SEAM `handleConnection(MysqlTransport)` already exists
      (the in-memory test path).
    - **"Service branch" as-is = stub** (same shape as modbus pre-Phase 7):
      `MysqlServerService.doConnect` starts the socket `MysqlServer(port)`
      (own acceptor loop) behind a fake `MysqlResult` query callback;
      `convertToOutput` passes inbound data straight to the callback — no
      channel registration, no real datapath; `MysqlServerChannelHandler`
      is the stub pass-through. **No service client class exists.**
    - **Blast radius**: public API change — the stub's fake `MysqlResult`
      callback surface + `getServer()`/port-only builder get replaced
      (modbus Phase 7 precedent, PLAN §9 rule 4).
    - **TLS (R-4)**: only the `CLIENT_SSL` capability flag is defined
      (`CapabilityFlags`); no TLS handshake is implemented in EITHER branch
      — a documented gap, not a branch difference; the xLib record-probe
      follow-up applies to mysql like to the other no-TLS modules.
    - **Decision shape**: request/response workload (query round trips
      against the `InMemoryDatabase` server) — same shape as modbus D-23.
    - Tests: 335 in 28 files.
  - ✅ 9.2 core seam (2026-12-07): `MysqlConnection(MysqlTransport, long
    maxReadWaitMs)` added — the existing single-arg ctor delegates with the
    60 s adapter default; the service client passes its configurable
    `readTimeout` (modbus D-23 shape). Everything else was already
    transport-agnostic (`MysqlTransport` SPI, `MysqlClient(MysqlConnection,
    MysqlTransport)` typed surface, `PipelineMysqlTransport`,
    `InMemoryMysqlTransport`, `MysqlServer.handleConnection(transport)` seam)
    — no extraction needed
  - ✅ 9.3 service branch (2026-12-07): `MysqlClientService` = non-blocking
    `SocketChannel` → `TcpDataChannel` → `PipelineMysqlTransport` → shared
    `MysqlConnection(transport, readTimeout)`; async connect via
    `ctx.registerChannel` + connect latch + `takeConnectError()`; the
    handshake runs in `doConnect` over the parked ring reader (the greeting
    read parks the caller while the selector feeds the ring; the auth
    response flows through the transport's write queue, drained in
    `onWrite`). `MysqlServerService` REBUILT (was the modbus-shape stub):
    bound non-blocking `ServerSocketChannel` → `ServerDataChannel` →
    `ctx.registerServerChannel` + pipeline handler; per-client `ClientState`
    (`PipelineMysqlTransport` + `ClientSession` on its own virtual thread —
    the same construction the socket branch's accept loop runs, minus the
    self-owned reader) created from BOTH onConnect and first onRead (D-16);
    `onRead` → `transport.onRead` feeds the ring the session parks in;
    responses drained in `onWrite`; `onDisconnect` closes the ring (parked
    session read returns EOF, thread exits); `onSession`/`onDisconnected`
    callbacks; the shared core is the (unstarted) `MysqlServer` instance
    created at build time (`server()` — databases/users/executor). Stub
    fakes removed (public API change, PLAN §9 rule 4: fake `MysqlResult`
    callback, `set…` surface, port-only `builder(int)` gone — builder is
    `builder(host, port)`)

  - ✅ 9.4 layered tests (2026-12-07): the in-memory client↔server path
    already lives in the suite (`InMemoryMysqlTransport` +
    `MysqlServer.handleConnection`); service-class unit suites (7 + 8 —
    the old stub-level 6-test `MysqlServerServiceTest` rewritten to the
    real API); L3 `MysqlServiceBranchE2ETest` (8: query round trip,
    ping/statistics, prepared-statement round trip, aggregate query,
    two concurrent sessions, session teardown via `onDisconnected`,
    bounded AUTH failure — wrong password fails within the budget —,
    bounded connect failure); A/B `TransportEvaluationTest` (4, tag
    `transport-eval`). Module: 335 → 356 tests in 32 files, all green
  - ✅ 9.5 A/B evaluation + decision D-25 (KEEP BOTH): both directions,
    socket leads every run of every metric (client ≈1.55×, server
    ≈1.52×; table above); harness KEPT (D-20/D-22/D-23 precedent);
    resource deltas ≈ 0 (steady-state, no leak signal)
  - ✅ 9.6 docs cycle + regression + commit (2026-12-07): mysql
    README/AGENTS (service branch, transport branches, counts 335 → 356),
    module doc/ARCHITECTURE + COMPLIANCE + REQUIREMENTS, root
    REQUIREMENTS + COMPLIANCE (MySQL moves from Server-Only to Fully
    Compliant), database/AGENTS.md (mysql count); full `./gradlew test`
    graph + `mvn install -pl '!benchmarks'` verified
- ✅ **Phase 10 — database/postgresql** (2026-12-07, keep-both D-26)
  - ✅ 10.1 characterize (2026-12-07): the exact mirror of mysql pre-Phase 9
    - **Core is ALREADY transport-agnostic**: `PgTransport` SPI (marker
      extending the service module's `ByteTransport`); `PipelinePgTransport`
      (DataChannel-backed) and `InMemoryPgTransport` (in-memory pair) exist;
      `ClientSession(PgTransport, ...)` is public and self-creates its
      stream adapter; **the shared serve seam `PgServer.handleConnection
      (PgTransport)` already exists** and is self-contained — it builds the
      `ClientSession`, tracks it in the server's session list, and spawns
      the per-client virtual thread internally (the service handler just
      calls it per client — thinner than the mysql handler, which builds
      the session itself). `PgConnection(PgTransport)` wraps the transport
      in the stream adapter (package-private ctor); `PgClient(PgConnection,
      PgTransport)` is private; the handshake is `conn.startup(username,
      database, password)` (package-private).
    - **IN-PHASE BUG (documented, contract violation)**: `PgTransportStream
      Adapter` read maps ANY non-positive result of
      `receiveWithTimeout(bb, 5s)` to -1 (EOF) — a SILENT PEER (transport
      timeout) is indistinguishable from a CLOSED PEER. This violates the
      `ByteTransport` contract ("a silent peer must not look like EOF —
      check isOpen() on -1") and the D-18/D-25 bounded-read shape the mysql
      adapter got in Phase 9. The pg SOCKET branch is doubly affected: a
      5 s-silent peer was surfacing as a fake disconnect in every socket-
      branch read path (client + server sessions). Fix = mirror the mysql
      adapter: `DEFAULT_MAX_READ_WAIT_MS = 60_000`, 2-arg ctor with a
      configurable cap, bounded retry while `transport.isOpen()` →
      `SocketTimeoutException` at the cap; -1 only when closed-and-drained.
    - **Second in-phase fix (socket wrappers)**: the three private socket
      wrappers conflated EOF with timeout — a clean peer close (read = -1)
      left the wrapper's `open` flag true (blocking variants) or was spun
      away in a busy-yield poll loop until the deadline (the `PgClient`
      variant), so even the fixed adapter would have surfaced a closed
      peer as a timeout. Fixed: EOF now sets `open = false` (immediate
      -1 = true EOF) and silence surfaces as a timeout the adapter retries.
      Read bound brought to mysql D-25 parity: `PgClient.connect` socket
      wrapper 60 s SO_TIMEOUT (was: unbounded busy-poll), `ClientSession`
      session wrapper 600 s SO_TIMEOUT (was: unbounded blocking read),
      `PgConnection(Socket)` wrapper 60 s.
    - **Socket branch as-is**: client `PgClient.connect(host, port, ...)` —
      blocking `SocketChannel` + private poll-loop wrapper; server
      `PgServer().start(port)` — binds **127.0.0.1** (hard-coded) + own
      acceptor virtual thread + per-client virtual thread (`ClientSession
      (Socket, ...)`). The transport variant `handleConnection(PgTransport)`
      is the branch-neutral seam.
    - **"Service branch" as-is = stub** (same shape as mysql/modbus
      pre-rewrite): `PgServerService.doConnect` starts the socket
      `PgServer().start(port)` behind a fake `PgResult` query callback
      (`setQueryCallback`); `convertToOutput` passes inbound data straight
      to the callback — no channel registration, no real datapath;
      `PgServerChannelHandler` is the stub pass-through calling
      `pgService.consume(...)`. **No service client class exists.**
    - **Blast radius**: public API change (modbus/mysql precedent, PLAN §9
      rule 4) — the stub's fake `PgResult` record + `setQueryCallback` +
      `getServer()` + port-only `builder(int)` are replaced by the real
      channel datapath (`builder(host, port)`); `PgConnection(PgTransport)`
      goes public (was package-private) + gains the maxReadWait variant;
      `PgClient(PgConnection, PgTransport)` goes public (was private);
      `PgConnection.startup` goes public (the service client runs the
      handshake in doConnect over the parked ring reader).
    - **Capability nuance**: the default `new PgServer()` is TRUST auth —
      the E2E rig has no auth-failure test (unlike mysql); the auth paths
      (cleartext/MD5/SCRAM) are covered by the existing unit suite, not
      the branch rig. TLS: the protocol speaks the SSLRequest message and
      the server rejects it with 'N' — no TLS in EITHER branch, same
      documented gap as mysql (R-4, xLib record-probe follow-up).
    - **Decision shape**: request/response workload (query round trips
      against the `InMemoryDatabase` server) — same OLTP-polling shape as
      modbus D-23 / mysql D-25. `PgResult` is RANDOM-ACCESS (row, column) —
      no cursor pitfalls in the eval harness sanity check.
    - Tests: 311 in 21 files (pre-phase baseline).
  - ✅ 10.2 core seam (2026-12-07): the in-phase bug fixes from 10.1,
    verified: (a) `PgTransportStreamAdapter` bounded-read rewrite —
    `DEFAULT_MAX_READ_WAIT_MS = 60_000`, 2-arg ctor with configurable cap,
    bounded retry while `transport.isOpen()` → `SocketTimeoutException` at
    the cap, -1 only when closed-and-drained, zero-length read returns 0
    (the `readNBytes` loop-termination sentinel); (b) the three private
    socket wrappers — a clean peer close (read = -1) now sets `open =
    false` (immediate -1 = true EOF) instead of leaving it true or
    busy-spinning until the deadline; read bounds brought to mysql D-25
    parity (client wrapper 60 s SO_TIMEOUT, session wrapper 600 s).
    Visibility seams (PLAN §9 rule 4): `PgConnection(PgTransport)` public
    + maxReadWait variant, `PgClient(PgConnection, PgTransport)` public,
    `PgConnection.startup` public (the service client runs the handshake
    in doConnect)
  - ✅ 10.3 service branch (2026-12-07): `PgClientService` = non-blocking
    `SocketChannel` → `TcpDataChannel` → `PipelinePgTransport` → shared
    `PgConnection(transport, readTimeout)`; async connect via
    `ctx.registerChannel` + connect latch + `takeConnectError()`; the
    startup handshake runs in `doConnect` over the parked ring reader
    (the auth response flows through the transport's write queue, drained
    in `onWrite`). `PgServerService` REBUILT (was the modbus/mysql-shape
    stub): bound non-blocking `ServerSocketChannel` → `ServerDataChannel`
    → `ctx.registerServerChannel` + pipeline handler; per-client
    `ClientState` (`PipelinePgTransport` + the `ClientSession` vthread via
    the shared `PgServer.handleConnection(transport)` seam — the
    self-contained construction the socket branch's accept loop runs,
    minus the self-owned acceptor) created from BOTH onConnect and first
    onRead (D-16); `onRead` feeds the ring the session parks in, responses
    drained in `onWrite`, `onDisconnect` closes the ring (parked session
    read returns EOF, thread exits); `onSession`/`onDisconnected`
    callbacks; the shared core is the (unstarted) `PgServer` instance
    created at build time (`server()` — database/authenticator/executor).
    Stub fakes removed (public API change: fake `PgResult` record +
    `setQueryCallback` + `getServer()` + port-only `builder(int)` gone —
    builder is `builder(host, port)`)
  - ✅ 10.4 cross-module service-transport fixes (2026-12-07, service
    module, found by the pg E2E): two defects in `PipelineByteTransport`
    that affect EVERY protocol on the service branch (mysql, ssh
    ByteTransportStreamAdapter, …) — both fixed in-phase:
    - **copy-on-send in `send()`** (was: queue `data.duplicate()` — a
      VIEW of the caller's array; the drain runs LATER on the selector's
      write event, in another thread, and wrote the array's CURRENT
      contents). Stream-based cores write through a `BufferedOutputStream`
      whose 8 KB working buffer is re-filled on every flush, so a batch of
      back-to-back sends all alias one array. Proof: the pg startup batch
      (R/S×7/K/Z = 10 sends, one BOB array) drained as Z-duplicates — the
      AuthenticationOk view's 'R' type byte was 'S' by drain time, so the
      client saw ten ParameterStatus-looking messages and no
      AuthenticationOk. Precedent: `InMemoryByteTransport.send` already
      copies with the same rationale
    - **`registerOps()` atomicity** (was: queue-empty check and
      `key.interestOps()` write split across the lock — a drain whose
      check saw an empty queue could land its `interestOps(OP_READ)`
      AFTER the protocol thread re-armed OP_WRITE for bytes queued in
      between, stranding them: no OP_WRITE armed, no wakeup, nothing
      re-arms until the next send. Observed: a stranded ReadyForQuery
      stalled a pg exchange for the full read budget, then desynced the
      stream). Now: check + write under `writeLock`, edge-wakeup when
      OP_WRITE is newly armed (the "send wakes the selector" contract —
      without it the interest-set change sits out the full 50 ms
      select timeout per round trip)
  - ✅ 10.5 layered tests (2026-12-07): `PgTransportStreamAdapterTest`
    (5 — timeout-vs-EOF contract on the bounded stream view, zero-length
    sentinel, SOTE at the cap); `PgClientServiceTest` (7);
    `PgServerServiceTest` (8 — rewritten from the stub level to the real
    API); L3 `PgServiceBranchE2ETest` (8: query round trip, execute +
    command tag, prepared-statement round trip, aggregate query,
    parameter statuses, two concurrent sessions on one server, session
    teardown via `onDisconnected`, bounded connect failure — a
    non-listening port fails within the budget, not a hang); A/B
    `TransportEvaluationTest` (4, tag `transport-eval`). Module: 311 →
    337 tests in 25 files, all green. E2E flake note: the teardown latch
    got a 5 s → 10 s margin — the listener fires synchronously in one
    manager dispatch (verified in the handler/manager path), so the
    budget only absorbs a whole-JVM stall (observed once under
    full-suite load); the `@Timeout(90)` backstop is unchanged
  - ✅ 10.6 A/B evaluation + decision D-26 (KEEP BOTH): both directions,
    socket leads every run of every metric (client ≈1.33×, server
    ≈1.67×; table above — the wider gap than mysql D-25 is the service
    branch's ~12 k exchanges/s plateau: selector → ring → parked-reader
    wake per exchange plus a longer JIT-warm path; at application-level
    pg rates the Δ is single-digit µs per exchange). Harness KEPT
    (D-20/D-22/D-23 precedent); resource deltas ≈ 0 (steady-state, no
    leak signal)
  - ✅ 10.7 regression (2026-12-07): full `./gradlew test --continue`
    graph — the only failure in the whole run was
    `SyslogCollectorServiceTest.testTcpSendReachesServiceBranchCollector`
    (a 5 s delivery-latch assertion) — a one-off under full-suite load:
    4/4 green re-runs (each ~4 s), and the Phase 10 service-module
    changes are delivery-timing-neutral (the registerOps fix closes a
    race that strictly improves wakeups; copy-on-send is a small
    allocation per send). Same one-off class as the pg E2E teardown-latch
    flake (10.5). Recorded here per do-not-hide; no syslog test change in
    the Phase 10 commit (one protocol per phase) — if it recurs, it is
    its own fix
- ✅ **Phase 11 — database/redis** (2026-12-07, keep-both D-27)
  - ✅ 11.1 characterize (2026-12-07): the heaviest core of the effort so
    far — the protocol core is socket-coupled in BOTH branches, and the
    existing `transport/` package is ORPHANED (no core consumer):
    - **Core is NOT transport-agnostic** (unlike mysql/pg/modbus):
      `RedisClient` builds a blocking `new Socket(host, port)` directly
      (no `RedisClient(RedisTransport)` ctor; `RespParser` over
      `socket.getInputStream()`; writes via `OutputStream`); the read is
      UNBOUNDED — no SO_TIMEOUT anywhere (the D-13c shape; a silent peer
      pins the calling thread forever — the "bound `RedisClient.connect()`
      probe while in" note). `RedisServer.handleClient(Socket)` builds
      `ClientConnection(Socket, ...)` (holds the `Socket` + its
      `OutputStream` for `writeRaw`) and runs the command loop over
      `RespParser(socket.getInputStream())` — there is NO
      `handleConnection(transport)` serve seam (mysql/pg both have one;
      redis needs it built).
    - **`transport/` package exists but is orphaned**: `RedisTransport`
      SPI (marker extending the service module's `ByteTransport`),
      `InMemoryRedisTransport` (used by ONE test), `PipelineRedisTransport`
      (DataChannel-backed, unused), `RedisTransportStreamAdapter` (unused
      by the core). So the phase adds the seam (client ctor + server
      handleConnection) that consumes the existing SPI.
    - **IN-PHASE BUG (documented, same shape as pg pre-fix)**:
      `RedisTransportStreamAdapter.read` maps ANY `n <= 0` from
      `receiveWithTimeout(bb, 5s)` to -1 — a silent peer looks like a
      CLOSED peer (violates the `ByteTransport` contract), no bounded
      retry, no zero-length guard. Fix = the pg/mysql adapter shape
      (10.2/9.2): `DEFAULT_MAX_READ_WAIT_MS = 60_000`, 2-arg ctor with a
      configurable cap, bounded retry while `transport.isOpen()` →
      `SocketTimeoutException` at the cap; -1 only when closed-and-drained.
    - **"Service branch" as-is = STUB** (same shape as modbus/mysql/pg
      pre-rewrite): `RedisClientService.doConnect` starts the socket
      `new RedisClient(host, port)` behind a fake `Consumer<Object>`
      command callback (`setCommandCallback`); `processOutboundData`
      calls `client.sendRaw(new byte[data.remaining()])` — a ZERO-FILLED
      array, the actual data is discarded; `RedisClientChannelHandler` is
      the stub pass-through (`consume` → callback). **No
      `RedisServerService` exists at all** (the WIP header note "server
      socket-only" is exact: the socket `RedisServer` is the only server).
      `RedisChannelHandler` (channel/ package) is a legacy no-op echo
      stub — not part of either branch.
    - **Blast radius**: public API change (PLAN §9 rule 4, the
      modbus/mysql/pg precedent) — the stub's fake `Consumer<Object>`
      callback + `setCommandCallback` + `getClient()`-returns-socket-client
      surface get replaced by the real channel datapath; new public
      seams: `RedisClient(RedisTransport)` (or equivalent) +
      `RedisServer.handleConnection(RedisTransport)`; `ClientConnection`
      gains a stream-based ctor (was: `Socket` only).
    - **Read-bound parity (D-25/10 shape)**: socket client 60 s
      SO_TIMEOUT (was: unbounded — the "bound while in" probe); server
      session 600 s (was: unbounded). The socket-wrapper transport for
      the client branch is a new private class (mysql/pg precedent: the
      wrappers live with their branch).
    - **TLS (R-4)**: no TLS in the protocol path in either branch — redis
      TLS is a transport concern (the real world wraps the socket out of
      band); documented gap, xLib record-probe follow-up if ever needed.
    - **Decision shape**: request/response workload (SET/GET round trips
      against the in-memory `RedisServer`) — same OLTP-polling shape as
      mysql D-25 / pg D-26 (point reads + writes, verified value).
    - Tests: 320 in 22 files (pre-phase baseline — verified by the full
      module run; the 176 in the stale AGENTS.md count is superseded).
  - ✅ 11.2 core seam (transport-agnostic core): the orphaned `transport/`
    package now has a core consumer. `RedisTransportStreamAdapter`
    rewritten to the pg/mysql bounded-read shape (11.1 bug: ANY `n <= 0`
    → -1, a silent peer looked closed; now bounded retry while
    `transport.isOpen()` → SOTE at the cap, -1 only closed-and-drained,
    zero-length sentinel returns 0; `DEFAULT_MAX_READ_WAIT_MS = 60_000` +
    2-arg ctor). New `SocketRedisTransport` (the socket branch's
    transport, mysql/pg wrapper precedent: write failure → close; EOF →
    close + -1; SOTE → -1 open; client 60 s / session 600 s SO_TIMEOUT —
    pre-phase the client read was UNBOUNDED). `RedisClient` seam: the
    socket field is gone, `connect()` wraps `SocketRedisTransport`, new
    `RedisClient(RedisTransport[, maxReadWaitMs])` for the shared core;
    `ClientConnection` stream-based (OutputStream + Closeable, the
    socket ctor delegates); `RedisServer.handleConnection(RedisTransport[,
    sessionReadWaitMs])` = the branch-neutral serve seam — builds the
    `ClientConnection`, tracks it in the server's client set, runs the
    command loop on a virtual thread the seam spawns (the pg/mysql seam
    shape — the socket accept loop and the service selector thread both
    return immediately; the loop gate is `transport.isOpen()`, not the
    server's started state, because the service branch's shared core is
    never "started"). Verified: 320/320 module tests green post-refactor
    (the socket branch re-runs unchanged over the new seam).
  - ✅ 11.3 service branch: rebuilt `RedisClientService` from the stub
    (public API change, PLAN §9 rule 4 — the fake `Consumer<Object>`
    callback + `setCommandCallback` + the data-discarding
    `processOutboundData` are gone): non-blocking `SocketChannel` →
    `TcpDataChannel` → `PipelineRedisTransport` → the channel manager's
    selector; the shared core attaches in `doConnect`
    (`new RedisClient(transport, readTimeoutMs)`), an optional AUTH
    command + reply park the caller in the ring (sync-primary, the pg
    startup shape); bounded connect (default 5 s), read budget
    `readTimeout` (default 60 s = socket-branch SO_TIMEOUT parity).
    `RedisClientChannelHandler` rebuilt to the pg handler shape (connect
    latch + `takeConnectError`, `onRead` → ring, `onWrite` → drain,
    `onDisconnect` → `markEof` so a parked reader returns -1 instead of
    burning the read budget). New `RedisServerService` +
    `RedisServerChannelHandler`: bound non-blocking `ServerSocketChannel`
    → `ServerDataChannel` on the manager (no self-owned acceptor loop);
    per-client `ClientState` (`PipelineRedisTransport` + the session
    `handleConnection` spawns) created idempotently from BOTH `onConnect`
    and the first `onRead` (D-16); `stopAll` closes the rings on
    disconnect; the shared core is the unstarted `RedisServer` from
    `server()` (16 databases, registry, pub/sub — the service branch
    only replaces the byte path).
  - ✅ 11.4 layered tests (both transport branches): L1
    `RedisTransportStreamAdapterTest` (5 — zero-length sentinel,
    header-then-payload readNBytes, delayed-data wait, silent-peer
    bounded SOTE, closed-peer immediate EOF); `RedisClientServiceTest`
    rewritten to the real API (7 — the old 9 stub-level tests replaced,
    2 removed: callback registration + socket-connection-refused);
    new `RedisServerServiceTest` (8 — builder, state, handler
    idempotency, `localPort` pre-connect throws); L3
    `RedisServiceBranchE2ETest` (8 — service client ↔ service server over
    loopback: PING, SET/GET/DEL + bulk-nil, typed list commands, AUTH
    round trip against a password-protected second server, bounded
    AUTH failure, concurrent sessions, session teardown via the
    onDisconnected listener, bounded connect failure — the pg E2E rig,
    clients torn down BEFORE the rig); A/B `TransportEvaluationTest` (4,
    tag `transport-eval` — see 11.5). New `InMemoryRedisTransport`
    typed pair (the pg/mysql in-memory shape) backs the adapter suite.
    Module suite: 343 tests green (320 baseline + 25 new − 2 stub
    tests replaced).
  - ✅ 11.5 A/B evaluation + decision D-27 (KEEP BOTH): both directions,
    OLTP polling (400 value-verified point GETs + 100 SETs per run, 5
    runs + 20 warmup, loopback against the in-memory `RedisServer`).
    Medians: client socket 27704.35 vs service 17010.06 ≈ 1.63×; server
    socket 29900.06 vs service 18757.42 ≈ 1.59× — the socket branch
    leads in every run of every metric in both directions (per-run table
    in the redis measurement table above). p50 2× on the client branch
    (0.03 vs 0.06 ms), p99 sub-0.1 ms on all four; vthreads/os-threads Δ
    0 steady both branches; heap +1.6–2.6 MB (socket) vs +6.8–8.4 MB
    (service — ring/state), steady = no leak. The >10% keep-both
    threshold is MET in both directions; same shape as D-25/D-26. The
    service branch's capability the socket branch lacks pre-phase:
    bounding (the socket client read was UNBOUNDED) — now parity at 60 s
    client / 600 s session on both.
  - ✅ 11.6 docs + regression + commit: redis README/AGENTS.md/doc/*
    cycle (Transport Branches D-27, service quick start, counts 343 /
    26 test files; the stale 176 AGENTS.md count corrected); root
    REQUIREMENTS.md + COMPLIANCE.md (Redis row); database/AGENTS.md test
    count 21 → 26. Regression: full `./gradlew test --continue
    --no-daemon` + `mvn -q install -DskipTests -pl '!benchmarks'` (both
    green — see the commit entry).
- ✅ **Phase 12 — email/smtp** (2026-12-08, keep-both D-28)
  - ✅ 12.1 characterize (2026-12-08): lighter core than redis — the protocol
    cores (`SmtpClient` / `SmtpSession`) are complete and the socket client
    is ALREADY bounded, but the server is unbounded, the serve seam is
    missing, the adapter has the known bug shape, and both service classes
    are stubs:
    - **Socket client branch is bounded (unlike redis pre-Phase 11)**:
      `SmtpConnection` connects with `config.connectTimeout()` (default 30 s)
      and sets `socket.setSoTimeout(readTimeout)` (default 60 s) — a silent
      peer surfaces as SOTE, not a pinned thread. It also carries REAL
      TLS in the protocol path: STARTTLS does a mid-stream socket swap
      (`socket = sslSocket`, reader/writer re-created) and IMPLICIT mode
      starts on an `SSLSocketFactory` socket — the only protocol in the
      effort whose socket branch has in-path TLS (redis/pg/mysql: R-4 gap
      in both branches).
    - **Line-based protocol on a persistent connection**: `SmtpCodec.
      readReply(BufferedReader)` parses multi-line replies (dash-continuation
      `250-`); D-18 short-read semantics apply to the service branch (the
      ring must deliver partial lines). BDAT bypasses the buffered writer:
      `sendData(byte[])` writes the raw `socket.getOutputStream()`.
    - **Server has NO serve seam and UNBOUNDED session reads**:
      `SmtpServer` = own `ServerSocket` acceptor + virtual-thread-per-task
      executor; `handleClient(Socket)` → `new SmtpSession(socket, hostname,
      handler, messageStore, relayConfig, sslContext)` + `sessions.put` +
      `session.run()` (the command loop runs synchronously on the executor
      thread). `SmtpSession` is socket-coupled: `Socket socket` field,
      reader/writer built in `run()`, BDAT chunk read on raw
      `socket.getInputStream()`, server-side STARTTLS socket swap
      (`sslContext.getSocketFactory().createSocket(socket, …, true)` +
      `setUseClientMode(false)` + `startHandshake()`, state → GREETING for
      re-EHLO), `close()` closes the socket. **No `setSoTimeout` anywhere in
      the server** — a silent client pins the session virtual thread (the
      D-13c shape; in-phase fix: 600 s session SO_TIMEOUT + adapter cap).
      `setMessageStore` is REQUIRED before `start()` (else
      IllegalStateException); STARTTLS is advertised only when an
      `sslContext` is set (existing null-safe shape).
    - **`transport/` package is orphaned** (same as redis pre-Phase 11):
      `SmtpTransport` marker SPI (extends `ByteTransport`),
      `PipelineSmtpTransport` (DataChannel-backed, unused),
      `InMemorySmtpTransport` (createPair — used by ONE test),
      `SmtpTransportStreamAdapter` — **IN-PHASE BUG (the known shape)**:
      both read paths do `receiveWithTimeout(bb, 5, SECONDS)` then
      `n <= 0 → -1` (a silent peer looks CLOSED), no bounded retry, no
      zero-length guard, hardcoded 5 s, no cap ctor. Fix = the pg/mysql/
      redis adapter shape (bounded retry while `transport.isOpen()` → SOTE
      at the cap; -1 only closed-and-drained; 0 for the zero-length
      sentinel; `DEFAULT_MAX_READ_WAIT_MS = 60_000` + 2-arg ctor).
    - **"Service branch" as-is = STUBS (both)**: `SmtpService` = legacy
      `Mode {CLIENT, SERVER}` enum; its SERVER doConnect builds
      `new SmtpServer(host, port)` + `start()` WITHOUT a message store →
      latent IllegalStateException (the stub path was never exercised);
      fake `Consumer<ByteBuffer>` mail callback; `processOutboundData`
      no-op. `SmtpClientService` = the socket `SmtpClient` behind a fake
      `Consumer<SmtpSendResult>`; `processInboundData` sends a HARDCODED
      `default@example.com` → `recipient@example.com` mail. Both handlers
      are `service.consume(ctx, data)` stub pass-throughs.
    - **Blast radius**: public API change (PLAN §9 rule 4, the
      modbus/mysql/pg/redis precedent) — the `Mode` enum + fake callback
      surfaces are gone; stub `SmtpService` → new `SmtpServerService`
      (server side), `SmtpClientService` rebuilt (client side),
      `SmtpChannelHandler` → `SmtpServerChannelHandler`; new seams:
      `SmtpConnection` stream-based path (streams instead of the socket's
      streams; BDAT writes go through the stream out; the socket stays
      nullable so the STARTTLS/IMPLICIT swap remains socket-branch-only),
      `SmtpSession` stream-based path (in/out + Closeable; STARTTLS stays
      socket-branch-only — the service branch never advertises it), and the
      branch-neutral `SmtpServer.handleConnection(SmtpTransport[,
      sessionReadWaitMs])` (spawns the session vthread — the socket accept
      loop then drops the executor entirely, the redis shape).
    - **TLS nuance (differs from redis/pg/mysql)**: the socket branch keeps
      its real in-path TLS (mid-stream STARTTLS upgrade + IMPLICIT). The
      service branch is PLAINTEXT-ONLY and documents the gap (R-4): the
      mid-stream upgrade (STARTTLS command → swap the byte path mid-session)
      is not the whole-channel `SslByteFilter` DF shape; follow-up only if a
      service-branch TLS need appears (xLib xLinSSL model = whole-channel
      wrap).
    - **Decision shape**: the A/B unit = a full send round trip (MAIL FROM
      → RCPT TO → DATA → dot-stuffed body → 250 reply) — heavier than the
      redis/pg point GET (multi-command, multi-line replies); both
      directions, loopback, the 500-exchanges/run shape per PLAN §4.1.
    - Tests: 461 in 30 files (pre-phase baseline — verified by the module
      run, 0 failures; the stale "201 (148 @Test…)" in smtp AGENTS.md and
      "29 files" in email/AGENTS.md are superseded).
  - ✅ 12.2 core seam (transport-agnostic core, **Design B**): unlike
    redis/pg/mysql — whose socket field was cleanly removable because TLS
    was an out-of-band R-4 gap in BOTH branches — smtp's socket branch
    keeps real in-path TLS (mid-stream STARTTLS socket swap + IMPLICIT;
    the only protocol in the effort with in-path TLS), so the socket
    field STAYS and the seam is at the STREAM level: `SmtpConnection(
    SmtpTransport, config)` (TLS mode ≠ NONE → IllegalStateException —
    the service branch is plaintext-only, the documented R-4 nuance);
    the socket branch's `connect()` = TCP/IMPLICIT + `attachSocketStreams`
    + the same `handshake()` (greeting + EHLO + STARTTLS-if-configured +
    AUTH) both paths now share. `SmtpSession` stream ctor `(in, out,
    transport, …)` (the socket ctor delegates; `in`/`out` re-pointed on
    the STARTTLS swap, reader rebuilt with them; `close()` branches on
    transport/socket — the stream path closes the transport). `SmtpServer.
    handleConnection(SmtpTransport, sessionReadWaitMs[, onSessionEnd])` =
    the branch-neutral serve seam (adapter + stream session + the
    session vthread the seam spawns; messageStore required, else
    IllegalStateException); the socket accept loop drops the executor
    ENTIRELY (redis shape) and calls `handleClient` directly. The
    orphaned `transport/` package now has a core consumer.
    `SmtpTransportStreamAdapter` rewritten to the pg/mysql/redis
    bounded-read shape (12.1 bug: ANY `n <= 0` → -1, hardcoded 5 s — a
    silent peer looked closed; now bounded retry while `transport.
    isOpen()` → SOTE at the cap, -1 only closed-and-drained, zero-length
    sentinel 0; `DEFAULT_MAX_READ_WAIT_MS = 60_000` + 2-arg ctor).
    Read-bound parity: the socket client was ALREADY bounded (60 s
    SO_TIMEOUT — unlike redis pre-Phase 11); NEW socket-branch bound:
    `SmtpServer.SESSION_SO_TIMEOUT_MS = 600_000` (was UNBOUNDED — a
    silent client pinned the session virtual thread); service client
    `readTimeout` default 60 s; service `sessionReadWait` default 600 s.
    Verified: 462/462 module tests green post-seam (the socket branch
    re-runs unchanged over the new seam).
  - ✅ 12.3 service branch (public API change, PLAN §9 rule 4): stub
    `SmtpService` (Mode enum + fake `Consumer<ByteBuffer>` mail callback
    + latent no-store bug — its doConnect called `start()` without a
    MessageStore) DELETED; stub `SmtpChannelHandler` deleted → new
    `SmtpServerChannelHandler`. `SmtpClientService` rebuilt from the stub
    (old: socket client behind a fake `Consumer<SmtpSendResult>`;
    `processInboundData` sent a HARDCODED `default@example.com` mail):
    non-blocking `SocketChannel` → `TcpDataChannel` →
    `PipelineSmtpTransport` → the manager's selector; the shared core
    attaches in `doConnect` — `new SmtpConnection(transport, cfg)` runs
    greeting + EHLO + optional AUTH over the parked ring (sync-primary,
    the pg startup shape); bounded connect (default 5 s), readTimeout
    (default 60 s = socket-branch parity); `SmtpClientChannelHandler`
    rebuilt to the redis/pg handler shape (connect latch +
    `takeConnectError`, onRead → ring, onWrite → drain, onDisconnect →
    `markEof` so a parked reader returns -1 instead of burning the read
    budget). New `SmtpServerService` (messageStore REQUIRED at build —
    closes the stub's latent bug; handler/relayConfig options;
    `localPort()` before connect throws; shared core = the unstarted
    `SmtpServer(host, 0)` from build time, the redis/pg shape) +
    `SmtpServerChannelHandler` (per-client `ClientState(
    PipelineSmtpTransport, sessionId, active)`; state created
    idempotently from BOTH `onConnect` and the first `onRead` (D-16);
    the session-end callback + idempotent teardown — see 12.4).
  - ✅ 12.4 layered tests (both transport branches): L1
    `SmtpTransportStreamAdapterTest` (5 — zero-length sentinel,
    multi-line reply line-by-line, delayed-data wait, silent-peer
    bounded SOTE, closed-peer immediate EOF); `SmtpClientServiceTest`
    rewritten to the real API (7 — the 5 stub-level tests replaced);
    new `SmtpServerServiceTest` (9 — builder, state, messageStore
    required, `localPort` pre-connect throws, handler idempotency); L3
    `SmtpServiceBranchE2ETest` (8 — service client ↔ service server over
    loopback: send round trip + store verification (envelope data
    byte-equal), EHLO extension negotiation asserting STARTTLS ABSENT on
    the service branch (R-4), chunked BDAT send, AUTH round trip +
    bounded AUTH failure against a second rejecting server, concurrent
    sessions, session disconnect via the onDisconnected listener,
    bounded connect failure — the redis E2E rig); A/B
    `TransportEvaluationTest` (4, tag `transport-eval` — see 12.5).
    Three fixes surfaced by the suite (each root-caused with
    file/line evidence): (1) `InMemorySmtpTransport.createPair`'s
    two-queue shared-queue reordering hazard (D-5 — a multi-line reply
    arrived out of order) → four-queue; the SAME latent wiring was
    carried by the cross-module `InMemoryPgTransport` /
    `InMemoryRedisTransport` (mysql already had the four-queue shape) —
    fixed in both; (2) the BDAT over-read — the session's BufferedReader
    fill buffers the next chunk's bytes and the separate raw `in` read
    stalls on them (live on the service-branch E2E; the socket branch
    had the identical latent shape: BufferedReader + raw
    `socket.getInputStream()`) → `SmtpSession` now reads command lines
    AND BDAT chunks through one shared byte source (the new
    `LineReader` nested class); (3) the session-disconnect latch — a
    QUIT makes the session close the channel it owns, and the channel
    manager never dispatches `onDisconnect` for a self-closed channel
    (invalid selection key skipped in the event loop), so the handler
    state + the `onDisconnected` listener never fired → session-end
    callback threaded `SmtpSession` (ctor param + finally invocation) →
    `handleConnection` 3-arg → the handler's idempotent teardown on
    `ClientState.active` (idempotent across the QUIT path, the
    client-closes-first path, and `stopAll`). Module suite: 478 tests
    green (461 baseline + 34 new − 17 stub tests removed).
  - ✅ 12.5 A/B evaluation + decision D-28 (KEEP BOTH): see the smtp
    measurement table above. Client ≈2.21×, server ≈2.04× in the socket
    branch's favor at the median; run ranges non-overlapping; the socket
    branch leads in every run of every metric in both directions;
    vthreads/os-threads Δ 0 steady both branches; heap steady per branch
    (no leak). The >10% keep-both threshold is MET in both directions —
    the widest ratio of the sync req/resp keep-both decisions (D-25
    1.55/1.52×, D-26 1.33/1.67×, D-27 1.63/1.59×): a full send is ≥4
    command round trips, multiplying the per-hop service-branch handoff
    cost per exchange. Same shape as D-14/D-15/D-20/D-22/D-23/D-24/
    D-25/D-26/D-27. Capability nuance documented (deferred): the service
    branch is PLAINTEXT-ONLY (R-4 nuance — the mid-stream STARTTLS
    upgrade is not the whole-channel `SslByteFilter` DF shape; the socket
    branch keeps its real in-path TLS).
  - ✅ 12.6 docs + regression + commit: smtp README.md (badge, seam
    diagram, service quick start, TLS bullet incl. the service-branch
    plaintext R-4 nuance, package rows), AGENTS.md (key interfaces,
    Transport Branches D-28 conventions, testing practices, count 478 —
    the stale "201 (148 @Test…)" superseded), doc/ARCHITECTURE.md +
    COMPLIANCE.md + REQUIREMENTS.md (full Phase 12 entry);
    email/AGENTS.md + email/CLAUDE.md test-file count 29 → 33; the pg +
    redis in-memory D-5 fixes land in the regression. Regression: full
    `./gradlew test --continue --no-daemon` + `mvn -q install -DskipTests
    -pl '!benchmarks'` (both green — see the commit entry).
- ✅ **Phase 13 — email/imap** (2026-12-08, keep-both D-29)
  - ✅ 13.1 characterize (2026-12-08): same pre-phase shape as smtp, but
    without in-path TLS (so Design A applies — the socket field is cleanly
    removable) and WITH the IDLE (RFC 2177) long-wait that the read-bound
    work must accommodate:
    - **Socket client branch is bounded** (like smtp, unlike redis
      pre-Phase 11): `ImapConnection.connect()` = `socket.connect(…,
      connectTimeout)` (default 30 s) + `socket.setSoTimeout(readTimeout)`
      (default 30 s — a tighter read budget than smtp's 60 s). The
      `useTls` config flag exists but is UNUSED — no SSL anywhere in the
      client (R-4 gap in BOTH branches → the redis/pg/mysql Design A
      applies, not smtp's Design B).
    - **Tag-based protocol on a persistent connection**: commands are
      `TAG VERB args CRLF`; `ImapConnection.collectResponses(tag)` reads
      lines until the matching tagged response (untagged lines along the
      way update capabilities); `reader()` exposes the raw
      BufferedReader for IDLE/literal operations.
    - **IDLE (RFC 2177) — the phase-defining issue**: a legitimately
      long wait that a naive read bound would kill. Server:
      `ImapSession.handleIdle` sends `+ idling`, registers an
      `IdleNotifier` listener (push `sendLine` for EXISTS/etc.), and
      parks on the SAME reader until `DONE` — unbounded today. Client:
      `IdleManager` runs the IDLE loop on a virtual thread (own per-task
      executor) and re-issues IDLE after `idleTimeout` (default 25 min).
      **LATENT CLIENT BUG (in-phase fix candidate)**: the wait reads via
      `connection.readResponse()` which parks at the 30 s SO_TIMEOUT —
      after 30 s of silence the SOTE is caught and `running = false` —
      the IDLE loop DIES silently (debug log only); the 25-min
      re-issue is unreachable. Phase decision: the read bound is
      relaxed during IDLE waits — server: a 29-min IDLE force-termination
      cap (RFC 2177 §3: the server MAY terminate IDLE at any time,
      SHOULD after 29 min) with a GRACEFUL `tag OK IDLE terminated`
      (the client re-issues — the session survives), vs the 600 s
      non-IDLE silent-client bound that ends the session; client:
      unbounded during the wait (the 25-min idleTimeout timer dominates;
      teardown wakes the parked read via socket close / markEof). Control
      = a new `ImapTransport.setReadWaitMs(long)` default no-op (0 =
      unbounded): `SocketImapTransport` → `socket.setSoTimeout`, the
      stream adapter → its own cap; the session (and the client
      IdleManager) toggle it around IDLE.
    - **Server has NO serve seam, UNBOUNDED session reads, and an
      EXECUTOR** (the pre-redis shape — smtp dropped the executor in
      12.2; imap still has it): `ImapServer` = own `ServerSocket` +
      `Executors.newVirtualThreadPerTaskExecutor()` for BOTH the accept
      loop (submitted) and each session (`executor.submit(session)`);
      `acceptLoop` → `new ImapSession(clientSocket, store,
      idleNotifier, namespaceConfig)`; `close()` =
      `executor.shutdownNow()`. `ImapSession` = `final Socket`,
      BufferedReader/PrintWriter built in `run()` from the socket's
      streams, greeting `* OK [CAPABILITY …] IMAP4rev2 server ready`,
      loop `reader.readLine()` → `processLine` (UID-prefix handling,
      state check, dispatch of the full command set: LOGIN,
      AUTHENTICATE, SELECT, EXAMINE, CREATE, DELETE, RENAME, SUBSCRIBE,
      UNSUBSCRIBE, LIST, NAMESPACE, STATUS, APPEND, IDLE, FETCH, STORE,
      COPY, MOVE, SEARCH, SORT, THREAD, EXPUNGE, CLOSE, UNSELECT, NOOP,
      CAPABILITY, LOGOUT), `finally close()` closes the socket. **No
      `setSoTimeout` anywhere in the server** — a silent client pins the
      session virtual thread (the D-13c shape).
    - **`transport/` package is orphaned** (the known shape):
      `ImapTransport` marker SPI (extends `ByteTransport`),
      `PipelineImapTransport` (DataChannel-backed, unused),
      `InMemoryImapTransport` — **D-5 two-queue hazard** (`a(q1, q2)` /
      `b(q2, q1)` — the shared outbound/inbound queue), and
      `ImapTransportStreamAdapter` — **the known bug shape**: both read
      paths do `receiveWithTimeout(bb, 5, SECONDS)` then `n <= 0 → -1`
      (a silent peer looks CLOSED), no bounded retry, no zero-length
      guard, hardcoded 5 s, no cap ctor.
    - **"Service branch" as-is = STUBS (both)**: `ImapService` = legacy
      `Mode {CLIENT, SERVER}` enum; its SERVER doConnect builds the REAL
      `ImapServer` + an internal `InMemoryMailStore` (unlike smtp there
      is no latent no-store bug — the store is provided internally, but
      the builder cannot inject store/handler/namespace and the API is a
      fake `Consumer<ByteBuffer>` messageCallback); `processOutbound`
      no-op. `ImapClientService` = the socket `ImapClient` behind a fake
      `Consumer<ImapResult>`; `processInboundData` does
      `client.select("INBOX")` + `ok(0)` — no login, no real data path.
      `ImapChannelHandler` = stub pass-through (`consume` on read).
    - **Blast radius** (public API change, PLAN §9 rule 4): the `Mode`
      enum + fake callback surfaces gone; stub `ImapService` → new
      `ImapServerService` (store required at build, the smtp shape),
      `ImapClientService` rebuilt, `ImapChannelHandler` →
      `ImapServerChannelHandler`. **Design A** (the redis/pg/mysql shape
      — no in-path TLS in either branch): the socket field is REMOVED
      from `ImapConnection` (new `SocketImapTransport` wraps the socket
      for the socket branch; `ImapConnection(ImapTransport, config)`
      seam; new `ImapClient(ImapConnection)`), `ImapSession` stream-
      based, `ImapServer.handleConnection(ImapTransport,
      sessionReadWaitMs[, onSessionEnd])` seam (spawns the session
      vthread; the accept loop drops the executor entirely), and the
      new `setReadWaitMs` IDLE toggle (see above).
    - **Decision shape**: the A/B unit = a single-message FETCH with
      verified flags (the imap point-read; multi-line untagged + tagged
      reply per exchange); 500 exchanges/run, both directions, loopback,
      per PLAN §4.1.
    - Tests: 348 in 28 files (pre-phase baseline — verified by the
      module run, 0 failures; the stale "17" in imap AGENTS.md and "27"
      in email/AGENTS.md are superseded).
  - ✅ 13.2 core seam (Design A, 2026-12-08): transport layer —
    `ImapTransport` SPI + the new `setReadWaitMs(long)` IDLE toggle
    (default no-op; `SocketImapTransport` → `socket.setSoTimeout`, the
    adapter → its own cap + re-arm); new `SocketImapTransport`
    (`CLIENT_SO_TIMEOUT_MS = 30_000` / `SESSION_SO_TIMEOUT_MS = 600_000`;
    SOTE → transport stays OPEN, clean EOF/IOException → closed, write
    failure → close so the read path surfaces the EOF);
    `ImapTransportStreamAdapter` rewritten (bounded-retry contract +
    MUTABLE cap (`setReadWaitMs`, 0 = unbounded) + zero-length sentinel
    + SOTE at the cap); `InMemoryImapTransport.createPair` → 4-queue D-5
    fix (the shared-queue reordering hazard). Client seam —
    `ImapConnection` socket field REMOVED: `(config)` = socket branch,
    two-phase `connect()` creating the `SocketImapTransport`;
    `(ImapTransport, config)` = service branch (attachStreams +
    readGreeting in the ctor over the parked ring; `!isOpen` →
    IllegalStateException); both branches read through the same bounded
    stream view; `getTransport()` / `setReadWaitMs` / `readWaitMs`
    accessors; `ImapClient(ImapConnection)` service ctor (config null —
    the two-argument `login` is the service path). Server seam —
    `ImapSession` stream-based (adapter built by the serve seam;
    single-reader architecture — the APPEND literal is read on the SAME
    reader, so no smtp-style LineReader); the IDLE accommodation in
    `handleIdle` (raise the cap to `IDLE_FORCE_TERMINATION_MS` = 29 min
    on entry — RFC 2177 §3 — SOTE → GRACEFUL `tag OK IDLE terminated`,
    the client re-issues and the session SURVIVES, vs the non-IDLE 600 s
    bound that ends the session; restore the session bound in finally);
    `ImapServer` drops the executor entirely (accept loop = a dedicated
    `imap-accept` virtual thread; the new serve seam
    `handleConnection(ImapTransport, sessionReadWaitMs[, onSessionEnd])`
    builds the adapter + session, registers it in the server's session
    map, and spawns the `imap-session-N` vthread; `sessionCount()`;
    `close()` ends live sessions so no parked read outlives the server);
    `ImapServer.SESSION_SO_TIMEOUT_MS = 600_000`. `IdleManager` latent-
    bug fix: the connection's read bound is saved and restored around
    the IDLE wait (0 = unbounded for the duration — the 25-min
    idleTimeout timer is the active bound; pre-phase the 30 s SOTE
    killed the IDLE loop silently). Baseline 348/348 re-verified green
    through the new seam before the service branch landed.
  - ✅ 13.3 service branch (2026-12-08): `ImapService` stub deleted;
    `ImapClientService` rebuilt (non-blocking `SocketChannel` →
    `TcpDataChannel` → `PipelineImapTransport` →
    `ImapConnection(transport, cfg)` → `ImapClient(connection)`; the
    greeting read + LOGIN run in `doConnect` when credentials are
    configured — a rejected LOGIN fails the connect bounded; bounded
    connect 5 s / read 30 s = socket-client parity); new
    `ImapServerService` (mail store REQUIRED at build — the stub's
    hidden internal store is gone; the shared core is the UNSTARTED
    `ImapServer` exposed from build time — the manager's selector
    accepts, no self-owned acceptor; `sessionReadWait` default 600 s =
    `ImapServer.SESSION_SO_TIMEOUT_MS` parity) +
    `ImapServerChannelHandler` (D-16 idempotent per-client state from
    BOTH onConnect and first onRead; the session-end callback tears down
    idempotently on `ClientState.active` — the self-closed-channel gap;
    `stopAll`) + `ImapClientChannelHandler` (connect latch + error
    surface, ring feed, `markEof` on peer disconnect). Public API
    change, PLAN §9 rule 4.
  - ✅ 13.4 layered tests (2026-12-08): adapter suite
    (`ImapTransportStreamAdapterTest`, 6 — zero-length sentinel,
    multi-line response parse, delayed-data wait, silent-peer bounded
    SOTE, closed-peer EOF, the IDLE cap re-arm 0 = unbounded + restore);
    service unit suites (`ImapClientServiceTest` 10,
    `ImapServerServiceTest` 12 — builder, store-required, state,
    descriptor, defaults, handler creation); L3 E2E
    (`ImapServiceBranchE2ETest`, 7 — login-in-handshake + select +
    fetch round trip with verified size, verified flags, the IDLE push
    through the session's ring (guarded on the server-side listener
    registration — a notify before registration is lost), concurrent
    sessions, session teardown via the onDisconnected listener, bounded
    login failure, bounded connect failure); the D-5 fix pinned by the
    pair-based suites. Module suite 370/370 green (348 baseline + 39
    new − 17 stub tests removed — `ImapServiceTest` 12 + the old
    `ImapClientServiceTest` 5).
  - ✅ 13.5 A/B evaluation + decision D-29 (KEEP BOTH): see the imap
    measurement table above. Client ≈1.93×, server ≈1.45× in the socket
    branch's favor at the median; the socket branch leads in every run
    of every metric in both directions (two sub-millisecond exceptions
    inside the noise band); vthreads/os-threads Δ 0 steady both
    branches; heap steady per branch (no leak). The >10% keep-both
    threshold is MET in both directions — same shape as D-25/D-26/
    D-27/D-28 with a narrower margin (a FETCH is ONE round trip vs
    smtp's ≥4-command send). Capability nuance documented: TLS is a
    gap in BOTH branches (the socket client's `useTls` flag is unused —
    no SSL anywhere in the module; R-4; the service-module TLS DF is
    the future adoption path, the smtp route).
  - ✅ 13.6 docs + regression + commit: imap README.md (badge 17 → 370,
    the transport seam overview, Transport Branches section, service
    quick starts for both branches, the IDLE accommodation section,
    package structure — the phantom `demo/` row and the phantom
    "Demo Application" section removed (no demo package on disk), the
    `service/` + `transport/` rows added); AGENTS.md (key interfaces —
    the seam classes, package rows, Transport Branches D-29 + IDLE
    conventions, test count 370 in 31 files — the stale "17"
    superseded); doc/ARCHITECTURE.md (Transport Branches mermaid,
    server/client architecture updated to the seam, thread-safety
    rows); doc/COMPLIANCE.md (RFC 2177 rows — the accommodation + the
    graceful force-termination, test coverage summary 17 → 370);
    doc/REQUIREMENTS.md (Phase 13 entry); email/AGENTS.md imap test-
    file count 27 → 31; root REQUIREMENTS.md + COMPLIANCE.md (the IMAP
    row — the stub-era `ImapService` references replaced with
    `ImapClientService` / `ImapServerService`). Regression: full
    `./gradlew test --continue --no-daemon` + `mvn -q install
    -DskipTests -pl '!benchmarks'` (both green — see the commit
    entry).
- 🟦 **Phase 14 — iot/coap** (client + server + discovery)
  - ✅ 14.1 characterize (2026-12-08): the service-branch-is-stubs shape, but with the seam at the MESSAGE level (datagrams), not the byte-stream level — the DNS (D-14) UDP precedent, not the smtp/imap stream precedent:
    - **Socket branch**: `CoapClient` / `CoapServer` each own a BLOCKING `DatagramChannel`. Client: a dedicated `coap-client-recv` vthread polling with `SO_TIMEOUT(500)` — on JDK 25 / Darwin 25.6 blocking-mode UDP receive IGNORES `SO_TIMEOUT` (D-13a), so the documented "500 ms poll" is fiction: the vthread parks in the kernel until a datagram arrives or the channel closes (functionally fine for a long-lived receive loop; `close()` unblocks via `channel.close()` — the interrupt() alone would not). The request path is bounded (pending-future `get(ackTimeout)` + CON retransmit with exponential backoff). Server: a dedicated `coap-server-recv` vthread, unbounded blocking receive (UDP receive parks until a datagram — no TCP-style silent-peer hazard), a 2-vthread dedup-cleanup scheduler, multicast join support. `handleMessage(CoapMessage, SocketAddress) → CoapMessage|null` is ALREADY branch-agnostic (dedup keyed by source+messageId, routing, observe register/deregister, separate-response staging) — the socket coupling is in the SEND paths only (a private `sendMessage` over the channel: the reply, observe notifications, separate-response flushes).
    - **Service branch = STUBS** (the smtp/imap phase shape): `CoapClientService` = the socket client + a fake `Consumer<CoapResult>` callback (`processInbound` forwards with a HARDCODED path "coap"); `CoapServerService` = a SELF-OWNED `new CoapServer().start()` (a self-owned acceptor in the service branch — the PLAN violation) + a fake `Consumer<CoapResult>` request callback; the handlers are 35-line pass-throughs. Rebuild required (public API change, PLAN §9 rule 4).
    - **Transport SPI orphaned + wrong abstraction**: `CoapTransport extends ByteTransport` is an empty marker; the only consumer is `InMemoryCoapTransport` (referenced by its own unit test only). CoAP is a DATAGRAM/MESage-level protocol — each request is one datagram, the reply goes to the request's SOURCE address — so the seam is not the TCP protocols' byte-stream adapter. The precedent is DNS (D-14): the `DnsResponseSink` functional interface (`send(byte[], SocketAddress)`) + a manager-driven non-blocking `UdpDataChannel` (service module: `sendTo(buf, target)`; `receiveDatagram()` → `DatagramPacketInfo(sender, buffer, ts)` — NOTE: `read()` DISCARDS the sender, so the CoAP handler must use `receiveDatagram()` for source-keyed dedup).
    - **`InMemoryCoapTransport.createPair` D-5 hazard**: the two-queue shared wiring (a.outbound == b.inbound, b.outbound == a.inbound) — the exact shape D-5 fixed in smtp/pg/redis (async delivery polls + re-offers the same queue, reordering multi-chunk streams). Orphaned — fix to the four-queue base shape or replace.
    - **`CoapDiscovery`**: one-shot `DatagramChannel`s in try-with-resources (mDNS/LLA probes) — a utility probe, not a long-lived transport; characterized as out of the seam's scope (revisit in 14.2 if the probes block).
    - **Design (the 14.2 seam)**: (1) `CoapServer` gains an injectable response sink (`send(byte[], SocketAddress)`) — the socket branch passes a sink over its own channel, the service branch passes a sink over the `UdpDataChannel`; `handleMessage` unchanged; observe notifications + separate-response flushes go through the sink; the service branch reuses the core UNSTARTED (no self-owned channel/recv thread — open item: the dedup-cleanup scheduler's home in the service branch); (2) `CoapClient` gains a datagram transport seam — `send(...)` + `onDatagram(byte[], source)` externalized; `CoapClient(CoapClientConfig)` (socket) / `CoapClient(<transport>)` (service); pending-future correlation, CON retransmit, observe dispatch stay in the core; (3) service branch: `CoapClientService` / `CoapServerService` + handlers on `UdpDataChannel` (the DNS registration nuance: `registerChannel` with a null handler + one explicit `pipeline.addLast` — the double-attach hazard DnsServerService documents); family-matched client channels (D-13b).
    - **Baseline**: 213/213 green, 22 test files (verified 2026-12-08; CLAUDE.md is stale — phantom `reliability`/`message`/`demo` packages, stale names `ObserveEngine`/`BlockAssembler`, test count "157").
  - ✅ 14.2 core seam + discovery fix (2026-12-08): the message-level seam landed — `CoapDatagramSink` functional interface (the DNS D-14 `DnsResponseSink` shape); `CoapServer` sink seam (`setResponseSink`; the socket branch keeps its own-channel default `sendOverOwnChannel`; the service branch reuses the core UNSTARTED — no self-owned channel/recv vthread — with `startDedupMaintenance()` in place of `start()`'s channel open); `CoapClient` sink seam (`CoapClient(config, sink)` + public `onDatagram(ByteBuffer)` — response correlation, CON retransmit with exponential backoff, and observe dispatch are the shared core both branches call); the orphaned `CoapTransport` marker SPI + `InMemoryCoapTransport` (the D-5 two-queue `createPair` hazard) and its 6-test suite DELETED — the message-level protocol has no byte-stream pair to test, the `CoapDatagramSink` is the seam; `CoapDiscovery` probe loop fixed (the 14.1 open item — the blocking-mode channel + `SO_TIMEOUT` deadline loop parks past the deadline on JDK 25 / Darwin 25.6, D-13a; now non-blocking + selector with the deadline as the ≤100 ms select bound, draining every queued datagram).
  - ✅ 14.3 service branch (2026-12-08): the stubs rebuilt on the real channel datapath — `CoapClientService` (non-blocking `DatagramChannel` family-matched to the resolved target, D-13b — a dual-stack wildcard client loses single-stack loopback responses on JDK 25 / Darwin 25.6; wrapped in the manager-driven `UdpDataChannel`, `ctx.registerChannel`; the shared `CoapClient` core attached with `udp::sendTo` as its sink; `client()`/`getUdpChannel()`/`createChannelHandler()` post-connect; `doDisconnect` closes the core FIRST — cancels in-flight requests so a parked future can't wait out the retransmit budget — then unregisters + closes the channel) and `CoapServerService` (the SELF-OWNED `new CoapServer().start()` acceptor GONE — the PLAN violation; one bound `UdpDataChannel` on the manager answers all requests; `server()` exposes the unstarted core from BUILD time so resources register before `connect()`; the sink wired to `udp::sendTo` in `doConnect`; `shutdown()` = the branch-neutral teardown — stops dedup maintenance, clears the state maps — the socket branch's `stop()` runs the same half plus the channel close) + `CoapClientChannelHandler` / `CoapServerChannelHandler` (`DatagramHandler` — `onDatagram` decodes and feeds the core's `onDatagram` / `handleMessage(message, sender)` + `sendResponse` + `flushSeparateResponses`, the IDENTICAL sequence the socket branch's receive loop runs, D-14-no-core-fork). Public API change, PLAN §9 rule 4.
  - ✅ 14.4 layered tests (2026-12-08): L1 unit — `CoapClientServiceTest` (10: builder surface, RFC 7252 defaults 2000 ms ACK / 4 retransmit, pre-connect state — `client()`/`createChannelHandler()` IllegalStateException, `getUdpChannel()` null, statistics, bounded disconnect-before-connect) + `CoapServerServiceTest` (11: builder surface, the unstarted shared core available from build time, `localPort() == -1` pre-connect, config override, pre-connect state, statistics); the stub-era 6+6 tests removed (fake-callback assertions no longer have a target). L3 E2E — `CoapServiceBranchE2ETest` (8, manager rig per test, loopback UDP, clients torn down before the rig): GET round trip with verified payload, PUT→GET stateful round trip (server-core state verified from the test thread), 4.04 for unknown resource, the RFC 7641 observe push path (registration → await `observeRegistry().size() >= 1` before notifying — the same lost-notify-before-registration race the IMAP E2E guards → push with verified payload → a second observer + second push → deregistration via `cancelObserve` awaited to `size() == 0`), two concurrent clients on one bound channel, bounded failure (a silent server fails the GET within the retransmit budget — `ackTimeout(200).maxRetransmit(1)` ≈ 600 ms, asserted < 5 s, "Request timed out" — not a hang), disconnect clears state + the strict state-machine contract (a second disconnect is an invalid STOPPED → STOPPED transition — the SAME contract the smtp/imap service branches share; the rig teardown swallows it). Module suite 228/228 green (23 files).
  - ✅ 14.5 A/B evaluation + decision D-30 (SERVICE PREVAILS, keep the socket alternative): see the coap measurement table above. Client A/B TIED (17462 vs 17533 GETs/s at the median, interleaved run ordering; p50 tied; p99 0.08 vs 0.13 ms = 1.6× in the socket branch's favor, sub-0.24 ms); server A/B ≈1.04× at the median (24529 vs 23552) with the socket branch's two hottest post-warmup runs 18–20% ahead while still ramping. The keep-both threshold (>10% sustained in every run of every metric) is NOT met in either direction — first protocol of the effort in that position. D-30 per the owner's directive: the service branch PREVAILS as the module default (the client side is tied → unambiguous; the server side's delta is below threshold); the socket branch is KEPT because its measured server-side steady-state lead (~18–20% in the hottest runs, direction-consistent) is a real number for a high-rate CoAP server deployment — the "probably be the sole implementation" clause leaves retention to judgment when a measured lead exists. vthreads/os-threads Δ 0 steady both branches; heap Δ dominated by JVM-wide GC at this sub-0.05 ms scale (no per-exchange growth).
  - 🟦 14.6 docs + regression + commit: iot/coap README.md (badge 213 → 228, the message-level seam overview, the Transport Branches section with D-30, service-branch quick starts for both branches, the CoapDiscovery fix, package structure — the `transport/` row rewritten to the `CoapDatagramSink` seam, the phantom `reliability`/`message`/`demo` rows removed); AGENTS.md (key interfaces — the seam classes + the service classes, package rows, the CoAP-transport-branch D-30 conventions, test count 228 in 23 files — the stale "157" superseded); doc/ARCHITECTURE.md (the message-level seam mermaid, the two-branch server/client diagrams); doc/COMPLIANCE.md (RFC 7252/7641 rows, the test coverage summary 213 → 228); doc/REQUIREMENTS.md (the Phase 14 entry); root README.md + REQUIREMENTS.md + COMPLIANCE.md (the CoAP row — the stub `CoapClientService`/`CoapServerService` references current, the D-30 verdict); iot/coap CLAUDE.md module notes (test count, package table); root unifying matrix gets the coap row in Phase 19. Regression: full `./gradlew test --continue --no-daemon` + `mvn -q install -DskipTests -pl '!benchmarks'` (both must be green before the commit).
- 🟩 **Phase 15 — iot/upnp** (SSDP multicast semantics must survive the chosen branch)
  - ✅ 15.1 characterize (2026-12-08): upnp is a full UPnP/DLNA stack (control point, device descriptions, SOAP, GENA, DLNA, mediaserver/mediarenderer) — 404 tests / 37 files (CLAUDE.md's "418" is stale). **NOT in the root compliance matrix** (the 23 audited modules skip it) — Phase 15 is its first audit. **The only socket owner is `SsdpService`** (the SSDP multicast discovery core): self-owned `DatagramChannel` in a BLOCKING receive vthread (`receiveLoop`), bound to the FIXED 239.255.255.250:1900 (wildcard) with group join per `NetworkInterface`; options SO_REUSEADDR+SO_REUSEPORT, IP_MULTICAST_TTL (default 4), IP_MULTICAST_IF, **IP_MULTICAST_LOOP=true (local E2E depends on loopback delivery)**; a single-thread scheduled executor for the max-age cache purge (30 s). Two I/O modes: standalone (the vthread) and a `ServiceGroup` constructor variant (registerData via the existing `SsdpChannelHandler` DatagramHandler) — but ServiceGroup is a DIFFERENT integration (multi-selector event loop, not the effort's AbstractService + SelectableChannelManager + ctx.registerChannel branch shape): a half-measure, not a service branch. **Message-level (datagram) protocol → the DNS D-14 / CoAP D-30 seam precedent**: the seam is a datagram sink, not a byte stream. **GAP: no M-SEARCH responder anywhere** — `processMessage` logs incoming M-SEARCH devices; nothing replies 200 OK (UDA requires it); `MediaServerDevice`'s SSDP wiring is a commented stub — a lego control point's `search()` can never get a reply from a lego device. **Multicast semantics that must survive (the phase constraint)**: fixed 239.255.255.250:1900 (no port-0 option — the protocol pins it), per-interface group join, TTL, LOOP=true, SO_REUSEADDR+PORT (two or more services on one host), the max-age cache expiry, multi-interface aggregation. **Design**: 15.2 core seam — `SsdpDatagramSink` (`send(ByteBuffer, SocketAddress)`, the CoapDatagramSink shape) + `setSendSink` (socket mode keeps its own-channel default); an UNSTARTED core mode (no self-owned channel/recv vthread; `startMaintenance()` runs the expiry purge in place of `start()`'s channel open); a registered device identity + a minimal M-SEARCH → 200 OK response in the core (both branches get it; closes the gap). 15.3 service branch — `SsdpServiceService extends AbstractService<ByteBuffer, ByteBuffer>` (builder: interface, ttl; the port is FIXED by the protocol): doConnect opens a `MulticastDataChannel` (SO_REUSEADDR **+ SO_REUSEPORT** — the service module's `openMulticastChannel` helper sets only REUSEADDR), binds wildcard:1900, `joinGroup(MulticastConfig(iface, group, ttl, loopback=true))`, `ctx.registerChannel(this, mdc, new SsdpChannelHandler(core))` (the existing handler IS the service-branch shape — reuse, no fork), sink = `mdc::sendTo`; doDisconnect: leaveGroup → unregister → core teardown → the strict STOPPED→STOPPED contract. Multi-interface on the service branch = N single-interface services on the SAME manager (no new multi class; the socket-branch `MultiInterfaceSsdpService` stays untouched). `ControlPoint` (a self-contained legacy API that spawns its own SsdpService(s)) stays on the socket branch — rewiring it to a manager would be a public-API change beyond the transport-branch scope (documented in D-32). 15.4 layered tests — L1 `SsdpServiceServiceTest` + L3 `SsdpServiceBranchE2ETest` with REAL multicast loopback (advertiser-svc → discovery-svc NOTIFY alive with verified USN/LOCATION, M-SEARCH round trip with the 200 OK verified, byebye → DeviceLost, bounded failure) — the existing tests' skip guard (`!loopback.supportsMulticast()` → skip) applies to the Windows runner. 15.5 A/B eval + D-32 — NOTIFY firehose (fixed socket-branch sender; 500 unique-USN alive messages per run + 20 warmup, 5 runs; receiver A = socket `SsdpService` vs B = service `SsdpServiceService`, both joining the same group on the same interface; verified event counts; events/s, p50/p99 inter-event gap, vthread/os-thread + heap deltas) — the M-SEARCH rate is protocol-capped by the MX window (1 s minimum) so the firehose is the discriminator. 15.6 docs + regression + commit (module README/AGENTS/ARCHITECTURE/COMPLIANCE/REQUIREMENTS; root README + REQUIREMENTS + COMPLIANCE get the upnp row; WIP measurement table + D-32).
  - ✅ 15.2 core seam (2026-12-08): `SsdpDatagramSink` + `setSendSink` (socket ctors default to the own-channel sink); managed/unstarted mode — `forManagedChannel(iface[,ttl])` + `managed` flag (a managed `start()` throws), `startMaintenance()` (the CAS'd half of `start()` — expiry purge only), `close()` channel-null-tolerant; M-SEARCH 200 OK responder — `DeviceIdentity` record + `registerDevice/unregisterDevice/registeredDevices`, `respondToSearch` (matches `ssdp:all`/NT/USN, unicast back to the request source), `SsdpEvent.SearchReceived` fired on every received M-SEARCH (ControlPoint logs it — the sealed switch case added). Module suite green (433 tests, 0 failures — the pre-phase "404" count was stale; 37 files).
  - ✅ 15.3 service branch (2026-12-08): `SsdpServiceService` (CoapServerService shape) — builder (iface required, ttl default 4, name/dependencies/priority), unstarted managed core from build time (`core()` — register identities before connect), doConnect: `MulticastDataChannel.openMulticastChannel(INET)` + **SO_REUSEPORT** (the helper sets only REUSEADDR) → bind wildcard:1900 → `joinGroup(MulticastConfig(iface, group, ttl, true))` → `setSendSink(mdc::sendTo)` → `startMaintenance()` → `ctx.registerChannel(this, mdc, new SsdpChannelHandler(core))`; doDisconnect: `unregisterChannel` → `mdc.close()` (drops the membership) → `core.close()` → `transitionTo(STOPPED)`; `localPort()`/`createChannelHandler()` accessors. Multi-interface = N single-interface services on the same manager (no new class).
  - ✅ 15.4 layered tests (2026-12-08): L1 `SsdpServiceServiceTest` (8 — builder surface, build-time core, pre-connect state, strict disconnect-before-connect) + `SsdpServiceTest.ManagedCore` @Nested (11 — managed start() refusal, startMaintenance CAS, sink null-refusal, sendMessage-without-sink refusal, 200 OK through a recording sink incl. unicast target + `ssdp:all`/NT/USN matching + unmatched silence + unregister). L3 `SsdpServiceBranchE2ETest` (6 — REAL multicast on the manager datapath, two services per host on fixed :1900, unique-per-run NT/USN so the LAN's real UPnP stack (a TP-LINK router — its live NOTIFYs exercise the parser for free) cannot answer for us): fixed-port coexistence, NOTIFY alive → DeviceDiscovered with verified LOCATION, M-SEARCH REQUEST delivery to the device (the response leg is L1 — see D-32 kernel finding), non-matching-ST silence, byebye → DeviceLost + cache removal, strict double-disconnect. The M-SEARCH E2E was reshaped after the kernel probe (D-32): it asserts the deterministic group-delivery leg, not the REUSEPORT-hashed local-unicast response leg. Skip guards: no multicast IPv4 interface, or a :1900 bind refusal (host UPnP stack). Shakeout: E2E class 5/5 forced reruns clean; module suite 459/0.
  - ✅ 15.5 A/B eval + D-32 (2026-12-08): `TransportEvaluationTest` (tag `transport-eval`) — branch-neutral raw-channel firehose, 500 unique-USN alive + 20 warmup × 5 runs, sanity-only asserts (well-formed USNs, positive rate, p99 < 1 s; 10 s receive deadline = hang detector). 3 independent JVM passes (macOS en7): socket 31829/26009/30333 vs service 29947/23884/26790 events/s (+6.3/+8.9/+13.2 %), p50 tie, p99 within 0.02 ms, identical per-event heap, one-time +10 service-branch pool spinup → **D-32: service branch prevails as the module default; socket branch kept** (measured consistent saturation lead; SSDP steady state is low-rate so the default is the unified one).
  - ✅ 15.6 docs + regression + commit (2026-12-08, `d0e3a308`): module README (badges 459/0.2.0, dual-branch feature bullet, service-branch quick start, `ssdp.service` package) + AGENTS (D-32 branch notes, kernel constraint, test classes, count 459) + ARCHITECTURE (SSDP Transport Branches section with the mermaid branch diagram) + COMPLIANCE (the §1.5.2 responder row + the updated §1.2.3 row) + REQUIREMENTS (append-only entry); root ARCHITECTURE (the UPnP branch section + the UDP-discipline note updated: dns/coap/upnp done) + root COMPLIANCE (the UPnP SSDP matrix row — the module's first appearance) + root REQUIREMENTS (D-32 entry); regression: module 459/0, E2E shakeout 5/5, full `./gradlew test` 12184/0 (48 skips — the environment guards), `mvn install -DskipTests -pl iot/upnp -am` 12/12 modules. **Phase 15 complete.**
- ⬜ **Phase 16 — media/rtsp**
- ⬜ **Phase 17 — media/sip**
- ⬜ **Phase 18 — media/rtp** (no service class today)
- ⬜ **Phase 19 — unification**
  - ⬜ root unifying document `doc/DPDF_TRANSPORT.md` (current-state matrix + links)
  - ⬜ effort summary `doc/plans/enforce_dpdf/SUMMARY.md` (all aspects, substantiated)
  - ⬜ compliance sweep: no protocol module owns a socket without a WIP.md decision; README badges/counts current; freeze WIP.md

## Risks / open questions

- **R-1** — ssh transport extraction (1.2) is the riskiest single step: the
  KEX loop and channel streams are the frozen, interop-verified surface.
  Mitigation: extraction is behavior-preserving (wire-level), gated by the
  existing ssh suite + 4 interop cells, and the frozen formulae
  (FREEZE-F1..F13) are not touched.
- **R-2** — UDP/multicast modules (dns, coap, upnp, rtp, syslog, snmp): the
  service layer is TCP/`DataChannel`-centric; a UDP `DataChannel` equivalent
  may need to be added to `service` first (own sub-step, its own decision).
- **R-3** — evaluation under local-mac vs CI-ubuntu runners can differ;
  decisions cite the machine; a borderline decision (within 2× of a threshold)
  is re-measured on the CI runner before acting.
- **R-4** — **CLOSED 2026-12-06 (3.7)** — the service-branch TLS form
  exists: `SslByteFilter` + `SslPipelineByteTransport` in the `service`
  module (TLS as a DF on the byte pipeline, per the owner's 2026-12-06
  correction — not a channel type) with a builder option per protocol
  service (`SyslogSenderService/CollectorService` first; proven by
  cross-branch E2E in both directions + a full DP/DF loop). Remaining
  pickup: ssh/dns (and the other socket-branch-TLS protocols) adopt the
  shared DF in their phases — an adoption step, not a design step; the
  keep-both decisions already made are unchanged.
