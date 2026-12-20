# Performance Improvements in Lego Flow — Phase 2

Scope: end-to-end performance analysis from the DP/DF (`blocks`)
abstraction, through the service layer, down to the protocol
implementations — with prioritized improvement proposals. Complements
[PERFORMANCE_IMPROVEMENTS.md](PERFORMANCE_IMPROVEMENTS.md) (Phase 1:
codec-level buffer pooling and the RTP jitter buffer, Aug 8).

All figures are from this repo's own measurements:

- **A/B transport evaluations** — `doc/plans/enforce_dpdf/WIP.md`
  decisions D-6…D-32 (`TransportEvaluationTest`, tag `transport-eval`;
  5 measured runs + warmup, loopback, local mac Darwin 25.6 unless
  noted). The decision rule (PLAN.md §2): the socket branch is kept
  only where it is **>10% better sustained in every run of every
  metric** (throughput, threads, heap, p99).
- **JMH benchmarks** — `benchmarks/` module (`PipelineOverheadBenchmark`,
  `ServiceCompositionBenchmark`, per-protocol comparison suites).
- **CI timing** — full local suite 5 m 35 s (2026-12-13); the D-48
  three-part ubuntu split with smtp/imap/ftp as the E2E anchors.

---

## 1. Layered Hot Path

A service-branch exchange touches, in order:

```
socket ──read()──> tcpBuf (8 KB, per channel)
    ──fireRead (selector thread)──> pipeline handler
        ──add() (copy #2)──> transport ring (64 KB → 4 MB growable)
        ──available.release()──> parked protocol virtual thread wakes
            ──fetch() (copy #3)──> protocol read buffer
                ──parse / model object──> reply
                    ──send() (copy: new byte[n])──> outbound ArrayDeque
                        ──writeLock + registerOps + selector wakeup──>
                            selector thread ──OP_WRITE──>
                                processingPool task ──onWrite drain──> socket
```

Inbound: **3 byte copies, 2 monitor sections (`add`/`fetch` are
`synchronized`), 1 semaphore handoff, 1 select dispatch**. Outbound:
**1 copy, 1 lock, 1 wakeup, 1 select dispatch, 1 fresh virtual-thread
task** (`processingPool` is a virtual-thread-per-task executor). The
measured per-hop cost of the ring+semaphore section is **~0.1 ms/hop**
(WIP D-6, ssh).

### 1.1 `blocks` (DP/DF core)

- `AbstractDataProcessor.consume(ctx, I…)` is **varargs**: every call
  allocates the varargs array, and with filters registered each filter
  typically allocates a replacement array; a rejected item allocates an
  empty array (`Array.newInstance`). A protocol read flows one item —
  up to 3–4 short-lived arrays per `consume`.
- `ProcessorStatistics.recordIn/recordOut` run on every `consume`/
  `submit`: `type.getName()` + `ConcurrentHashMap.computeIfAbsent` +
  two `AtomicLong.addAndGet` × 2 (in and out). Cheap in isolation,
  but it is on the hottest path and the API ("track all operations")
  forces it.
- `DefaultContext` carries a per-connection `ConcurrentHashMap` of
  attributes — fine at connection scale, but contexts are created
  per-request in some paths.

### 1.2 `service` (transport + event loop)

- **Select poll timeout.** `SelectableChannelManager.eventLoop` parks
  on `selector.select(selectTimeoutMs)` with a **100 ms default**
  (constructor-configurable). Two measured consequences:
  - D-12: a queued write whose interest-set change outlived the
    select iteration would wait out the full timeout — "~50 ms added
    to every exchange round trip" (fixed with the edge wakeup in
    `registerOps`; the timeout remains the safety net).
  - D-14 (dns): the service branch's **p99 is 60.79 ms vs 0.21 ms
    socket** (≈289×) — the manager's poll plus per-fallback TCP setup
    is the tail, and the DNS case is the worst because a slow lookup
    poisons every dependent connection.
- **One read per select cycle.** `dispatchKey` performs a single
  `channel.read(tcpBuf)` (8 KB) per readable event; bursts pay one
  select round trip per 8 KB.
- **Task-per-event outbound.** Every writable event submits a fresh
  task to `processingPool` (virtual-thread-per-task): task creation +
  scheduling on top of the ring cost.
- **Inbound ring signaling** is a `Semaphore` (AQS park/unpark) with a
  synchronized monitor around `add`/`fetch` — the measured
  ~0.1 ms/hop section.
- **Outbound copy at enqueue** (`send` allocates `new byte[n]` per
  send — mandatory: the drain runs later, in another thread, and
  stream-based cores alias one working buffer across messages,
  WIP Phase 10/PostgreSQL Z-duplicate incident).
- **`SslByteFilter`** — one instance per connection, every public
  method `synchronized` (the engine is not thread-safe; reads arrive
  on the selector thread, writes leave on the protocol thread, so the
  lock is structurally required). TLS wrap/unwrap runs inline in the
  read/write path.
- **Backpressure gate** (tcpBuf remainder flush before a new read)
  is correct and load-bearing; it also means a slow consumer stalls
  the socket — intended, but it couples consumer throughput to
  selector dispatch.

### 1.3 Protocol implementations

- **Per-message object graphs.** Each message decoded = model object
  (+ nested sections) + header strings + buffer. Phase 1 added
  `service.util.BufferPool` across the codec layer (30+ codecs) — the
  pool covers codec scratch buffers, not the model objects.
- **Per-exchange channel setup (FTP).** Each NLST/LIST opens a
  short-lived passive data connection; on the service branch the
  channel setup is paid per exchange — D-20 measured **p99 0.30 →
  60.75 ms** for exactly this reason (keep-both).
- **Line-based protocols** (SMTP/IMAP/FTP/MODBUS-TCP framing) read
  through `BufferedReader`-style loops over `receiveWithTimeout`,
  whose **short-read contract** (return as soon as the ring drains)
  makes a single reply line cost multiple park/unpark cycles.
- **Codec allocation** is pooled (Phase 1); string building in a few
  older codecs still allocates per message (the August doc's SIP/RTP
  results are the template).

---

## 2. Measured Baseline (A/B Table)

| Module (WIP) | Workload (per run) | socket median | service median | Δ (service) | p50 (sock→svc) | p99 (sock→svc) | Outcome |
|---|---|---|---|---|---|---|---|
| ssh (D-6) | 300×256 B + 30×64 KB echo | 880.39 ex/s | 742.29 ex/s | **−15.7%** | 0.25→0.35 ms | 10.60→11.59 ms (+9.3%) | keep both |
| dns (D-14) | 1000 A-queries + 100 TC→TCP | 11643.96 q/s | 186.37 q/s | **−98.4%** | 0.07→0.08 ms | 0.21→60.79 ms (≈289×) | keep both |
| ftp (D-20) | 300 NLST (per-exchange data conn) | — | — | tail-dominated | — | 0.30→60.75 ms | keep both |
| ldap (D-21) | 300 equality + 200 subtree search | 9663.98 /s | 10589.71 /s | **+10%** | 0.11→0.09 ms | 0.35→0.17 ms (2× better) | **unified on service** |
| snmp (D-22) | 300 GET + 100 GETBULK | >10% better every run | — | — | — | — | keep both |
| modbus (D-23) | 400 reg-read + 100 reg-write | >10% better every run | — | — | — | — | keep both |
| telnet (D-24) | 400×256 B echo stream | >10% better every run | — | — | — | — | keep both |
| mysql (D-25) | OLTP-polling | >10% better every run | — | — | — | — | keep both |
| postgresql (D-26) | OLTP-polling | >10% better every run | — | — | — | — | keep both |
| redis (D-27) | OLTP-polling | >10% better every run | — | — | — | — | keep both |
| smtp (D-28) | 500 full send transactions | >10% better every run | — | — | — | — | keep both |
| imap (D-29) | 500 single-message FETCH | >10% better every run | — | — | — | — | keep both |
| coap (D-30) | 500 verified GETs (client + server A/B) | tied / 1.04× | — | client **tied** (0.4% svc favor), server −4.1% | 0.05 vs 0.05 ms | 0.08 vs 0.13 ms (client) | **service default**, socket kept |
| upnp (D-32) | SSDP M-SEARCH pass | directionally consistent lead | — | latency tied | tied | tied | **service default**, socket kept |

Readout:

1. **The median (p50) gap is small everywhere** — the service branch's
   steady state costs ~0.1 ms/hop extra (ssh: 0.25→0.35 ms; coap:
   tied). The problems are in the **tail** (dns p99 ≈289×; ftp
   per-exchange p99 ≈200×) and in **high-rate small-message
   throughput** (dns −98.4%; the OLTP modules >10%).
2. **ldap is the proof the service branch can win**: single-channel,
   long-lived, no per-exchange channel setup — the service branch is
   10% faster with a 2× better p99. The shape of the workload decides.
3. **coap/upnp show the delta can fall below the keep-both threshold**
   (UDP, per-message, no long-lived session coupling).

### 2.1 Post-optimization re-run (opt_2 Phase F, final)

The full 14-module set was re-run after the cumulative P0/P1 changes
(quiet machine, 5-run medians, the same run shape as the baseline — the
per-run detail is in doc/plans/opt_2/WIP.md, B-2 Phase-F rows). Ratios
are same-phase — service ÷ socket WITHIN the same run, so the ratios
(not the absolute medians) are the regime-independent ledger measure;
Phase-F ratios are compared against the B-day ratios.

| Module (cell) | B-day Δ (tp / p50 / p99) | Phase-F Δ (tp / p50 / p99) | Read |
|---|---|---|---|
| dns | 0.07× / 0.4× / 55× | **1.29× / 0.4× / 1.0×** | the −98.4 % regime closed (P0-2); p99 60.87 → 1.82 ms |
| ssh | 0.72× / 1.9× / 1.2× | **1.54× / 0.75× / 0.56×** | the D-6 gap closed; service leads all three |
| ftp | 0.16× / 1.6× / 102× | **0.92× / 1.1× / 0.56×** | near parity on throughput; per-exchange tail gone (p99 57.04 → 2.50 ms); P2-9: high-rate LIST/NLST still selects the socket branch |
| smtp (client) | 1.08× / 1.1× / 0.44× | **1.34× / 1.0× / 0.37×** | service-favor, widened |
| imap (client) | 0.53× / 1.9× / 2.4× | **1.08× / 1.3× / 0.6×** | narrowed to parity+ |
| coap (client) | 1.06× / 0.9× / 0.8× | **1.75× / 0.7× / 0.26×** | service-favor widened (the service-default verdict reinforced) |
| redis (client) | 0.35× / 2.5× / 5.0× | **0.71× / 1.7× / 1.4×** | improved; the D-6-shape anchor the P2-10 drift detector now polices on master |
| postgresql (client) | 0.48× / 2.0× / 4.0× | 0.60× / 1.9× / 1.8× | improved |
| mysql (client) | 0.51× / 2.1× / 2.9× | 0.32× / 3.4× / 3.8× | regime-sensitive cell; keep-both stands |
| modbus (client) | 0.68× / 1.6× / 1.2× | 0.89× / 1.8× / 0.9× | improved |
| telnet (client) | 0.43× / 1.7× / 3.4× | 0.85× / 1.3× / 0.8× | improved |
| snmp (agent) | 0.89× / 1.2× / 1.25× | 1.01× / 0.9× / 1.1× | parity |
| snmp (manager) | 0.60× / 1.6× / 3.3× | 0.29× / 2.4× / 14.8× | the ledger's most regime-sensitive cell (single long-lived client); keep-both stands |
| upnp | 0.95× / 2× / 0.83× | 0.62× / 1.5× / 1.4× | bursty M-SEARCH regime; the D-32 directional verdict unchanged |
| syslog | 0.24× / tied / 18× | 0.67× / tied / 12× | improved; socket-branch winner stands |

Readout: the three regimes that motivated this effort — the dns tail
(−98.4 %), the ssh gap (−15.7 %), the ftp per-exchange tail (p99 ≈200×)
— are closed or at near parity in the final re-run, in the same run
shape as the baseline. On the OLTP small-message workloads the socket
branch still leads on throughput (redis 0.71× / mysql 0.32× /
postgresql 0.60×) — the per-exchange channel cost behind the D-25/26/27
keep-both decisions; the redis subset is now policed on master by the
P2-10 drift detector.

---

## 3. Proposals

Priority: P0 = expected to move the measured A/B numbers; P1 =
meaningful, bounded wins; P2 = hygiene / measurement. Each proposal
lists the evidence, the change, the risk, and the verification that
would close it (decision rule: PLAN.md §2 — sustained, every run,
every metric; the A/B suite is the arbiter, not the code review).

### P0-1. Cut the per-exchange thread hops in the outbound path

**Evidence.** `dispatchKey` submits a fresh `processingPool` task per
writable event (virtual-thread-per-task executor); combined with the
ring+semaphore hop this is the measured ~0.1 ms/hop (D-6) and part of
the high-rate gap (D-14).

**Change.**
1. Run the `onWrite` drain **on the selector thread** for the common
   case (drain is a non-blocking `channel.write` loop; it is already
   bounded by socket readiness). Keep the pool only for the rare case
   where a drain must not block dispatch (e.g. TLS engine busy).
2. Coalesce writable events: if a drain is already queued for the
   channel, skip the second submission (one drain per select cycle
   already empties the queue in practice).

**Risk.** The FIFO/lock invariants (D-4 head-requeue, writeLock
atomicity with `registerOps`) are untouched — the drain body is
unchanged, only the thread that runs it moves. Must re-run
`PipelineByteTransportWriteOrderingTest` + the ssh server E2E (the
flake that caused D-4).

**Verification.** New `TransportEvaluationTest` pass for redis (hot
OLTP) and smtp: expect the service-branch p50 to approach socket;
JMH: add an `outboundDrainInline` benchmark in `PipelineOverheadBenchmark`.

### P0-2. Make the select poll timeout per-purpose, not a 100 ms global

**Evidence.** D-14: p99 60.79 ms ≈ the poll window; D-12: a stranded
interest-set change costs the full timeout. The timeout is today a
constructor arg with a 100 ms default used by all managers.

**Change.**
1. Add a **no-timeout mode** (`select()` + a slow `wakeup` scheduler
   every N ms that only checks `running`/teardown flags) as the
   default for data selectors; keep the bounded timeout for
   connector/teardown paths where a lost wakeup must not hang.
2. Expose the timeout per `ServiceGroup` builder with a documented
   default ladder (10 ms for latency-sensitive groups such as dns,
   100 ms default).

**Risk.** A missed wakeup in no-timeout mode hangs the loop — the
   slow wakeup scheduler is the backstop (and the existing D-47
   guard already keeps the loop alive on dispatch exceptions).
   Measure wakeup latency to confirm the scheduler does not itself
   add tail.

**Verification.** dns A/B re-run (D-14 workload): the target is the
service-branch p99 falling from the ~60 ms regime toward the socket
branch's ~0.2 ms; JMH: `selectWakeupLatency` micro-benchmark.

### P0-3. Replace the inbound Semaphore + synchronized ring with a wait-free SPSC handoff

**Evidence.** ~0.1 ms/hop measured (D-6); `add`/`fetch` are
` synchronized` and the reader parks on an AQS `Semaphore` (park/
unpark pair per chunk; short reads multiply the cycles — §1.2).

**Change.**
1. Single-producer (selector thread) / single-consumer (protocol
   thread) ring with a **volatile ready flag + `LockSupport.park`**
   in place of `Semaphore` (no AQS state machine; the existing
   monitor sections become the SPSC invariants: producer writes
   tail, consumer reads head — the current one-writer/one-reader
   discipline is already documented on the class).
2. Keep the `synchronized` fallback path for the grow/compact case
   (rare: burst past current size).
3. Batch the wake: `add` releases the consumer **once per select
   cycle** even if several `fireRead` calls landed (the consumer
   drains everything available — mirrors the socket-branch read
   loop).

**Risk.** Subtle SPSC bugs are the classic failure here; the existing
`PipelineTransportTest` (10, queue-backed FakeChannel) + the
short-read contract test (`PipelineByteTransportShortReadTest`) must
pass unchanged, plus a new concurrent soak (producer burst × consumer
drain, 100k iterations). The `eof`/`flush`/`close` semantics (D-41
close ordering, D-12 flush) are preserved — only the signaling
mechanism changes.

**Verification.** JMH: `spscHandoff` vs current `semaphoreHandoff`
(ops/s + ns/op); the D-6 ssh A/B re-run (p50 0.35 ms → target ≤ 0.27
ms, i.e. the ring hop below the noise floor).

### P1-4. Pool the outbound send-copy

**Evidence.** `send` allocates `new byte[n]` per message (mandatory
copy — the drain is later, other-thread; Phase-10 aliasing incident).
The `service.util.BufferPool` already exists and is the Phase-1
standard across codecs.

**Change.** In `PipelineByteTransport.send`, allocate the backing
array from `BufferPool`; return it in `onWrite` **after** the last
byte of that buffer has been handed to the socket (partial writes
keep the buffer checked out — the head-requeue already tracks the
live buffer). Same for the `InMemoryByteTransport` pair (its send
copies too — D-41/42 wiring).

**Risk.** None semantic (the copy is preserved); pool exhaustion must
fall back to `new byte[n]` (never block the protocol thread).

**Verification.** JMH allocation-rate benchmark for a 1 KB send loop
(`@CompilerControl` warmup, GC-free window); expect allocation
traffic on the send path → 0 in steady state.

### P1-5. Idle-drain receive for line/framed protocols

**Evidence.** The short-read contract (return as the ring drains) is
correct and pinned (`PipelineByteTransportShortReadTest`) — but a
`BufferedReader`-style reader then parks once per partial fill; a
multi-chunk reply line costs N park cycles. This multiplies across
SMTP/IMAP/FTP/MODBUS-TCP reply loops.

**Change.** Add `ByteTransport.receiveUntilIdle(dst, idleMs, timeout)`:
fill `dst` until either (a) `idleMs` elapses with the ring empty
(socket-`read()`-ready-then-drain semantics), or (b) `timeout`
expires, or (c) `dst` is full. Implement it in `PipelineByteTransport`
on top of the existing `fetch` + a short `tryAcquire(idleMs)` after
the first byte. Existing `receiveWithTimeout` stays untouched (its
contract is pinned); line-based protocol readers opt in.

**Risk.** Behavior change only for callers that switch; the idle
constant must be documented (a peer that thinks mid-line costs one
`idleMs` of perceived latency — negligible at 1–5 ms on loopback,
measured on the D-38 30 s E2E scale for the service-branch suites).

**Verification.** JMH: `receiveLine` through a 3-chunk line for
current vs idle-drain (park-cycle count); re-run the smtp/imap
`TransportEvaluationTest` with the new reader — expect fewer parks,
lower service-branch p50.

### P1-6. Single-item DP/DF path (no varargs, no filter arrays)

**Evidence.** §1.1: varargs + filter arrays + empty-array allocation
per `consume`; blocks is the base of every service `consume`.

**Change.**
1. Add `consumeSingle(ctx, I item)` / `submitSingle(ctx, O item)`
   overloads that skip varargs allocation and reuse the caller's
   filter result when a filter returns the input array unchanged
   (document the contract: a filter MAY return the input array).
2. `applyFilters` early-returns the input array when the filter list
   is empty (currently it iterates the empty COW list — cheap — but
   the per-filter reassignment still forces array identity checks
   downstream).

**Risk.** API addition only (no behavior change to the existing
varargs path); filters that assume a fresh array are out of contract
but no in-tree filter allocates when zero items are rejected
(verify in the PR).

**Verification.** JMH: `consumeNoFilters` / `consumeWithFilter`
ns/op before/after; expect −1..−2 allocations/op.

### P1-7. Statistics fast path

**Evidence.** §1.1: `recordIn/Out` on every consume; `computeIfAbsent`
+ `getName()` on the hottest path.

**Change.** Cache the `AtomicLong` pair per type in a small
per-instance map resolved **once** at first use (the type set is
closed per processor); `recordIn` becomes two `addAndGet` on plain
`AtomicLong` fields. Keep the full `ConcurrentHashMap`-backed API for
multi-type processors (fall back when a second type appears). Add a
`statisticsEnabled` flag (default on) for benchmarking contexts.

**Risk.** Counter semantics identical (same `AtomicLong`s, same
keys); the fast path must fall back cleanly when a new type appears
(multi-type processors exist — amqp performatives).

**Verification.** JMH: `recordStats` ns/op; confirm the D-6..D-32
A/B numbers are unchanged (stats must not be a silent variable —
re-run one suite with stats off to bound its current contribution).

### P1-8. TLS: profile before changing

**Evidence.** `SslByteFilter` is fully synchronized and in the inline
read/write path; the lock is structurally required (selector thread
reads, protocol thread writes). No A/B row exists isolating TLS cost.

**Change (proposed investigation, not code).** Add a JMH benchmark:
`sslWrapUnwrap` (filter) vs `sslEngineDirect` (no filter) to measure
the synchronization tax. Only if it exceeds ~50% of a TLS round trip
do we proceed to the lock refinement (e.g. hand-off ownership: the
filter is driven by exactly two threads, so a ping-pong ownership
token can replace the blanket `synchronized`).

**Risk.** None while it stays a measurement; the engine-thread-safety
constraint is documented in the class and must survive any change.

**Verification.** JMH numbers recorded in the benchmarks doc; decision
gated on the measured share.

### P2-9. Accept-and-document the FTP per-exchange cost

**Evidence.** D-20: p99 0.30→60.75 ms on per-exchange data
connections; the service branch pays channel setup per exchange.

**Change.** No code: document in `network/ftp/doc/USAGE.md` (already
done in the branch-status line) that high-rate LIST/NLST workloads
should select the socket branch; revisit only if a data-connection
reuse protocol (EPSV long-lived) appears in the interop matrix.

**Verification.** None — a scoping decision, logged in WIP.md context.

### P2-10. Turn the A/B suite into a CI drift detector

**Evidence.** The `transport-eval` classes are excluded from CI
(D-36) — they are the evidence base for decisions, produced locally
per phase. Nothing re-checks them on branch drift; the only guard
today is a human re-run.

**Change.** Run a **small subset** (one module: redis OLTP — small,
fast, hot) on push to `master`/`productize` with the same 5-run
median, and assert the service-branch p50 stays within a ratchet
band around the last recorded median (band widens per platform).
Full suite stays local/CI-excluded per D-36.

**Risk.** CI time (+~2 min on the master-only job); platform variance
(macOS local vs ubuntu CI) — the band must be per-platform or the
drift signal dies in noise.

**Verification.** A deliberate 10% regression in a dummy handler is
caught by the ratchet (negative test).

### P2-11. Extend the JMH suite to the transport handoffs

**Evidence.** Phase 1 instrumented codecs; Phase 2's hot sections
(ring handoff, send-copy, select wakeup, line receive) have no
micro-benchmarks yet — only the end-to-end A/B.

**Change.** New benchmarks in `benchmarks/service/`:
`spscHandoff`, `outboundDrainInline`, `selectWakeupLatency`,
`receiveLine`, `sendCopyAllocationRate` — the exact instruments for
P0-1/P0-2/P0-3/P1-4/P1-5.

**Risk.** None (benchmarks are out of the normal build).

**Verification.** Each proposal in §3 lists its benchmark; results
are recorded against the proposal's row in this document (the Phase-1
JMH numbers live in [PERFORMANCE_IMPROVEMENTS.md](PERFORMANCE_IMPROVEMENTS.md);
the end-to-end comparison in [doc/COMPARISON.md](COMPARISON.md)).

---

## 4. Guardrails (do not regress while optimizing)

1. **D-4** — outbound FIFO: `onWrite` drains under `writeLock`,
   partial buffers re-insert at the **head**. The ssh peer-desync
   flake was caused by relaxing exactly this.
2. **D-12** — flush-before-close: one-shot servers must drain the
   outbound queue before `close()` (close clears it).
3. **D-41/D-42** — `InMemoryByteTransport` close ordering (bytes →
   EOF marker) and the four-deque wiring; 12 modules migrated.
4. **Short-read contract** — `receiveWithTimeout` returns as the ring
   drains; line protocols depend on it (`PipelineByteTransportShortReadTest`).
5. **Backpressure gate** — no new TCP read while `tcpBuf` holds
   unconsumed data (the socket backlog is the pressure signal).
6. **PLAN §2 decision rule** — a branch is removed or made default
   only on sustained every-run every-metric evidence from the A/B
   suite; "the docs say" is not evidence (protocol-fix discipline).
7. **D-38 30 s policy scale** — any change to read/teardown budgets
   in service-branch E2E tests must follow the 30 s scale; fast-fail
   negative budgets stay fast.

## 5. Suggested Order of Attack

1. **P0-2** (select timeout) — smallest diff, attacks the measured
   worst tail (dns p99 ≈289×).
2. **P0-3** (SPSC handoff) — attacks the measured per-hop constant
   that every other service-branch number inherits.
3. **P0-1** (outbound hops) — completes the round-trip cost reduction.
4. **P1-4 / P1-5 / P1-6 / P1-7** — allocation and park-cycle wins,
   each independently verifiable.
5. **P1-8** (TLS measurement) and **P2-\*** — evidence first, then
   decide.

After each P0: re-run the affected module's `TransportEvaluationTest`
(5 runs + warmup, the D-6 shape) and record the new row in WIP.md —
the A/B table in §2 is the before/after ledger.

## 6. References

- [PERFORMANCE_IMPROVEMENTS.md](PERFORMANCE_IMPROVEMENTS.md) — Phase 1 (codec buffer pooling, jitter buffer)
- [doc/plans/enforce_dpdf/PLAN.md](plans/enforce_dpdf/PLAN.md) — decision rule (§2), branch ownership
- [doc/plans/enforce_dpdf/WIP.md](plans/enforce_dpdf/WIP.md) — D-6…D-32 measurements, D-4/D-12/D-41/D-42 mechanism findings
- [doc/COMPARISON.md](COMPARISON.md) — standalone vs service-based comparison (JMH)
- [doc/REVIEW_2026-12-13.md](REVIEW_2026-12-13.md) — current CI shape (D-33…D-48)
- `benchmarks/` — JMH suites (`PipelineOverheadBenchmark`, `ServiceCompositionBenchmark`, per-protocol comparisons)
