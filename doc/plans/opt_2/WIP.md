# Performance Improvements Phase 2 — Working State

**Single source of truth** for the effort specified in
[PERFORMANCE_IMPROVEMENTS_2.md](../../PERFORMANCE_IMPROVEMENTS_2.md),
executed in the order of its **§5 Suggested Order of Attack**.
Decisions and measurements land here first; module docs and
`doc/REQUIREMENTS.md` are updated in the same commit as each phase.

Status legend: ⬜ open · 🟦 in progress · ✅ done · ⛔ blocked

## Attack order (§5)

| Phase | Proposal | Target | Status |
|---|---|---|---|
| B | Baseline evaluation, ALL components (JMH + A/B) + missing benchmarks | everything | ✅ (B-1, B-2, B-3 complete 2026-12-15) |
| B′ | A/B-approach applicability check to the 10 remaining candidate modules | amqp, kafka, ldap, mqtt, nats, stomp, xmpp, sip, rtsp, web-services | ✅ verdicts (O2-5): rtsp + sip server-A/B → into B; 8 not applicable |
| 1 | P0-2 — per-purpose select poll timeout (no-timeout mode + ladder) | dns tail (p99 ≈289×) | ✅ 2026-12-15 (dns service p99 60.87 → 0.59 ms; ftp 57.04 → 1.55 ms) |
| 2 | P0-3 — wait-free SPSC inbound handoff | ~0.1 ms/hop ring+semaphore | ✅ 2026-12-15 (JMH −50 % alloc; ssh A/B 2.15× ex/s, p50 0.74 → 0.32 ms; commit bed31986) |
| 3 | P0-1 — outbound drain on selector thread + event coalescing | task-per-event hop | ✅ 2026-12-15 (commit 93c70318; inline drain in both managers; JMH −6.76 µs/op off the common write path; service 464/0, ssh 940/0; redis/smtp/ssh A/B rows; full suite 5 m 51 s) |
| 4 | P1-4 — pool the outbound send-copy | `new byte[n]` per send | ✅ 2026-12-15 (JMH 1,096 → 24 B/op, −97.8 %; service 464/0; full suite 5 m 46 s; B-1/B-2/B-3 Phase-4 rows; O2-12) |
| 5 | P1-5 — `receiveUntilIdle` for line/framed protocols | park cycles per line | ⚠️ 2026-12-15: mechanism committed (SPI default + ring-native override + TLS mirror + 11-test suite + JMH burst pair); **reader opt-in measured and rejected** (O2-13: the socket-branch eval collapsed 8,839 → ~1.7 fetches/s + 3 cells SOTE + 1 cell hung under load; same code 4/4 green at low load); opt-in reverted, mechanism retained as a facility |
| 6 | P1-6 — single-item DP/DF path (no varargs) | per-consume arrays | ⚠️ 2026-12-15: API + early-return + DF pass-through contract committed (blocks 93/0); the doc's "−1..−2 allocs/op" expectation does NOT materialize (O2-14: the varargs baseline was already scalar-replaced to ≈ 0 B/op in the non-escaping microbench shapes; the escaping production shape is alloc-IDENTICAL — 24.0 = 24.0 B/op, one mandatory single-element array either way; the non-escaping single form reads +24 B/op because the reflective `Array.newInstance` escapes C2 scalar-replacement); time-neutral on the production shape; mechanism + contract retained |
| 7 | P1-7 — statistics fast path | recordIn/Out on hot path | ✅ 2026-12-15 (same-run JMH pair: recordStats full 11.723 → fast **4.743 ns/op, −59.5 % / 2.47×**; machine sanity 10.99/11.841/11.723 same code; stats ≈ 57 % of no-filter consume at micro scale — bound via the stats-off JMH shape; redis A/B same-phase Δ unchanged 0.73×/0.73×; blocks 103/0; O2-15) |
| 8 | P1-8 — TLS synchronization tax measurement | SslByteFilter | ⬜ |
| 9 | P2-9 / P2-10 — FTP scoping doc + A/B CI drift detector | scope + CI | ⬜ |
| F | Final verification (full suites) + docs (REQUIREMENTS/ARCHITECTURE/README) | — | ⬜ |

**After each P0** (§5 rule): re-run the affected module's
`TransportEvaluationTest` (5 runs + warmup, the D-6 shape) and record the
new row in the ledger below — the A/B table in §2 of the document is the
before/after ledger.

---

## Baseline ledger (pre-optimization)

Machine: local mac, Darwin 25.6, JDK 25 (record exact `java -version` per
phase). The baseline is measured on **this** machine so every before/after
pair below is comparable; the §2 table numbers were produced on the same
machine class (D-6..D-32) but are not re-derivable run-for-run — the local
baseline columns are the authority for this branch.

### B-1. JMH micro-benchmarks (current code = baseline)

Added in `benchmarks/` (P2-11 set + the P1-6/P1-7 instruments):
`TransportHandoffBenchmark` (spscHandoff-vs-semaphoreHandoff, send-copy
allocation, outbound drain shape, receiveLine park cycles),
`SelectWakeupBenchmark` (wakeup latency at the current 100 ms poll),
`SslFilterBenchmark` (P1-8: filter vs engine direct),
`DpDfOverheadBenchmark` (P1-6/P1-7: consume path + statistics).

Run shape: 3 × 2 s warmup, 5 × 3 s measurement, fork 1, `--prof gc`
(JMH 1.37's built-in allocation profiler — O2-3). Local mac,
JDK 25.0.3 (Temurin), Darwin 25.6.

| Benchmark | Section measured | Baseline result | Post-phase result | Δ |
|---|---|---|---|---|
| `TransportHandoffBenchmark.inboundHandoff` | ring handoff producer↔consumer (P0-3) | 149,041 ±702 ops/s per thread (298,082 group); **32.0 B/op** | 146,554 ±3,228 ops/s per thread (293,132 group); **16.0 B/op** | Δ ≈ 0 on time (error bands overlap; the same-code `drainInline` row ran ≈10 % FASTER this day, so the swap is time-neutral-to-slightly-worse — the Parker hash lookup costs ≈ the AQS CAS) but **−50 % allocation** (the AQS Park Node per wait round is gone — the RAM half of the directive) |
| `TransportHandoffBenchmark.drainInline` | `onWrite` drain body (P0-1) | 0.184 ±0.004 µs/op; 4,384 B/op | 0.191 ±0.018 µs/op; 4,384 B/op — **the production shape since P0-1** (both managers call `fireWrite` inline on the selector thread) | production switched here (was the pool shape below) |
| `TransportHandoffBenchmark.drainViaPool` | drain via VT task hop (P0-1) | 6.948 ±0.008 µs/op → **task-hop tax ≈ 6.76 µs** (validates P0-1); 4,824 B/op | 6.955 ±0.104 µs/op; 4,824 B/op — legacy pool-hop shape, **no longer on the production path** (the pair's same-day re-measurement is identical to baseline, so the machine ran at baseline speed on this pair and the Δ is pure shape) | **−6.76 µs/op removed from the common write path** (36× the inline cost); A/B signature below workload resolution (B-2 Phase 3 rows) |
| `TransportHandoffBenchmark.sendCopyAlloc` | send copy per 1 KB payload (P1-4) | 55.861 ±1.474 ns/op; **1,096 B/op** — re-measured same-day in the production round-trip shape (`send` + `onWrite`; the Phase-B shape drained via the `getOutboundQueue()` test helper, which bypassed the pool return path and would starve the pool under the pooled copy — 48.7 ±3.2 ns was that shape) | 36.708 ±5.461 ns/op; **24.0 B/op** | **−97.8 % allocation** (1,096 → 24 B/op); the send copy itself is allocation-free in steady state — the residual 24 B is `ConcurrentLinkedQueue` node bookkeeping in the bench's degenerate single-connection regime (one-element pool queue oscillates empty↔1; an offer into the empty state allocates the node; a multi-connection production regime keeps the queue non-empty → 0). Time: −19 ns/op in the microbench; below A/B resolution (B-2 Phase 4 rows) |
| `TransportHandoffBenchmark.receiveLine` | 3-chunk line receive (P1-5) | 48,184 ±1,636 lines/s per thread (96,367 group) — 3 park cycles per line | 45,222 ±1,449 lines/s per thread (90,456 group); 48.0 B/op | ≈ flat (error bands overlap) — re-measured on the P0-3 mechanism; the P1-5 idle-drain change is not in yet (Phase 5) |
| `TransportHandoffBenchmark.receiveLineCurrentBurst` / `receiveLineIdle` (new) | the burst regime P1-5 targets: 3 chunks 1 ms apart, 3 lines in flight (windowed producer); consumer = current short-read loop vs `receiveUntilIdle` idle-drain (P1-5) | — (no Phase-B burst shape existed; the current consumer is the Phase-5 baseline) | both ≈ 670 ops/s — producer-paced, consumer shape does not move throughput. wait-entries per line: current **2.004** / **2.005 calls** vs idle **2.990** / **1.000 calls** | the doc's "fewer parks" prediction does NOT hold in the microbench (park entries equal-or-worse: the single idle call's first-byte wait entry is always present, and the intra-call continuation does not get the coalescing the current reader's loop gap gets); what halves is **call re-entry** (2.0 → 1.0 per line) — measurable only at protocol level → referred to the A/B arbitration, which never produced a clean opt-in run (O2-13) |
| `SelectWakeupBenchmark.wakeupLatency` | selector wakeup — post-P0-2 measures the no-timeout production shape (unbounded select, the loop's normal event path) | 2.90 ±0.20 µs/op (bounded 100 ms poll) | 2.814 ±0.150 µs/op (no-timeout) — the wakeup delivery is the same pipe-write mechanism; unchanged, as designed | ≈ 0 |
| `SelectWakeupBenchmark.idleSelectCycle` | stranded-event price = one quiet 100 ms poll (P0-2) | 101,739 ±200 µs/op (confirms the 100 ms tail regime) | method retired — the quiet bounded poll no longer exists in the default no-timeout mode; the stranded path is the 1 s backstop by design (O2-7), the normal delivery cost is `wakeupLatency` | — |
| `SelectWakeupBenchmark.schedulerTickCost` (new) | one full backstop tick: wakeup → select return → re-park (the doc's "does not itself add tail" gate) | — | 2.731 ±0.106 µs/op — µs-scale, not a poll window; gate passed | — |
| `SslFilterBenchmark.roundTrip` | 1 KB ping-pong through the filters (P1-8) | 2.479 ±0.146 µs/op; 14,464 B/op | | |
| `SslFilterBenchmark.roundTripDirect` | same ping-pong on raw engines (P1-8 baseline) | 2.239 ±0.012 µs/op; 5,312 B/op → filter overhead ≈ 9.7 % (time) / ≈ 172 % (alloc) | | |
| `SslFilterBenchmark.filterContended` | two-thread production shape (P0-2: TLS lock) | 814,932 ops/s (407.4 k per thread); 7,232 B/op — ≈ 2 × single-thread rate, i.e. the monitor does NOT serialize the two drivers | | |
| `DpDfOverheadBenchmark.consumeNoFilters` | consume, zero filters (P1-6) | 10.88 ±0.87 ns/op; ≈ 0 B/op | 11.106 ±2.644 ns/op; ≈ 10⁻⁵ B/op — Phase-6 re-measurement; the varargs method is UNCHANGED by P1-6 (the same-day reference for the single-form pairs below) | Δ ≈ 0 vs the B day (10.88) — machine within the error band; the P1-6 after side is the `consumeSingleNoFilters` row below |
| `DpDfOverheadBenchmark.consumePassThroughFilter` | consume, 1 pass-through filter (P1-6) | 11.19 ±1.05 ns/op; ≈ 0 B/op | 13.688 ±2.715 ns/op; ≈ 10⁻⁴ B/op — Phase-6 re-measurement (unchanged varargs method; same-day reference) | Δ ≈ 0 (11.19 → 13.69, +2.5 ns midpoint inside the overlapping bands — day variance, the same pattern as the other same-day re-measurements); after side = `consumeSinglePassThroughFilter` |
| `DpDfOverheadBenchmark.consumeTransformingFilter` | consume, 1 transforming filter (P1-6) | 14.66 ±0.86 ns/op; **48 B/op** | 18.308 ±0.424 ns/op; 48.0 B/op — Phase-6 re-measurement (unchanged) | Δ alloc 0 (48 = 48 — the caller's varargs array + the filter's fresh array, both real on this path); time +3.6 ns midpoint, machine variance |
| `DpDfOverheadBenchmark.recordStats` | statistics recording (P1-7) | 10.99 ±0.51 ns/op; ≈ 0 B/op (P1-7 is a time-only win) | 4.743 ±0.037 ns/op; ≈ 10⁻⁵ B/op — **the P1-7 fast path (the after side)** | Δ vs the same-run full path: **−6.98 ns/op (−59.5 %, 2.47×)** — the CHM string-keyed lookups (2 `ConcurrentHashMap.get` per record) are replaced by one volatile holder read + a reference compare; the B-day 10.99 baseline IS the full-path shape (pre-P1-7 code) |
| `DpDfOverheadBenchmark.recordStatsFull` (new) | the full `ConcurrentHashMap`-backed record — the pre-P1-7 code itself (the before side of the pair) | 10.99 ±0.51 (B day, old code) | 11.723 ±0.026 ns/op; ≈ 10⁻⁵ B/op | machine sanity for the pair: the same full-path code reads 10.99 (B day) / 11.841 (Phase-6 day) / 11.723 (today) — the machine ran at baseline speed, so the −59.5 % is the change, not the machine |
| `DpDfOverheadBenchmark.consumeNoFiltersStatsOff` (new) | the no-filter consume with `statisticsEnabled = false` (opt_2 P1-7) | — | 1.761 ±0.027 ns/op; ≈ 10⁻⁵ B/op | the doc's "re-run one suite with stats off to bound the current contribution" — JMH shape: the statistics section of the no-filter consume is 4.067 − 1.761 = **2.31 ns ≈ 57 %** of the consume at micro scale (post-P1-7; pre-P1-7 it carried the full-path recordIn/recordOut cost); a suite-level off-switch would need a production hook — the JMH bound is the honest measure, and the redis A/B re-run (B-2 Phase-7 rows) confirms the A/B numbers are unchanged |
| `DpDfOverheadBenchmark.consumeNoFilters` (P1-7 re-measurement) | the no-filter consume — re-measured because P1-7 changes the statistics section INSIDE consume | 10.88 ±0.87 (B day, full-path stats) | 4.067 ±0.082 ns/op; ≈ 10⁻⁵ B/op — post-P1-7 state (the Phase-6 day read 11.106 ±2.644 on a noisy day) | the P1-6 ledger's consume rows were measured on the Phase-6 day with full-path stats; this run re-measures them post-P1-7 (the same day also re-measured the P1-6 single-form rows — see the Phase-7 note under the P1-6 rows). Time: −21 % vs the Phase-6 day (P1-7 + day variance, bands do not overlap); allocation unchanged |
| `DpDfOverheadBenchmark.consumeEscaping` (new) | THE production protocol-read shape: one varargs consume where `accept` RETAINS the array — the per-consume array escapes (the non-escaping shapes above are scalar-replaced to ≈ 0 B/op by C2) — the BEFORE side of the P1-6 same-run pair | — (no escaping shape existed in Phase B; this run is the pair's baseline) | 13.181 ±2.609 ns/op; **24.0 B/op** (= one single-element array) | — |
| `DpDfOverheadBenchmark.consumeSingleEscaping` (new) | single-item form on the same escaping shape — the AFTER side, measured in the SAME run | — | 14.779 ±3.295 ns/op; **24.0 B/op** | Δ time ≈ 0 (bands overlap), Δ alloc = 0: the array contract (`convertToOutput`/`accept` take `O[]`) forces exactly ONE single-element array in either form — the doc's "−1..−2 allocs/op" expectation does not materialize (O2-14) |
| `DpDfOverheadBenchmark.consumeSingleNoFilters` (new) | single-item, zero filters — the after side of `consumeNoFilters` | — | 14.079 ±1.727 ns/op; **24.0 B/op** | +24 B/op vs the same-run varargs side (11.106 / ≈ 0): the reflective `Array.newInstance` (the only general way to build `I[]` — `new I[]{item}` is illegal generic array creation) is NOT scalar-replaced by C2, while the caller's varargs array in the bench's tight loop IS — the microbench call site is the best case for scalar-replacement, so this is the smallest possible gap; at a real codec call site the single form moves the allocation from the caller into one place in the DP |
| `DpDfOverheadBenchmark.consumeSinglePassThroughFilter` (new) | single-item, 1 pass-through filter — the after side of `consumePassThroughFilter` | — | 14.304 ±0.353 ns/op; 24.0 B/op | same +24 B/op shape as the no-filter row (13.688 / ≈ 0 same-run); the pass-through filter reuses the array by reference (pinned by `SingleItemPathTest`'s reference-identity assert) — no extra allocation |
| `DpDfOverheadBenchmark.consumeSingleTransformingFilter` (new) | single-item, 1 transforming filter — the after side of `consumeTransformingFilter` | — | 17.002 ±6.216 ns/op; 48.0 B/op | Δ alloc = 0 (48.0 = 48.0: the `Array.newInstance` array + the filter's fresh array, mirroring the varargs side's caller array + filter array); time within the wide band |

P1-8 pre-read (single-thread formal numbers): the filter costs ≈ 10 % of
a TLS round trip in time — far below the > 50 % gate of doc §3 (P1-8);
the contended two-driver shape runs at ≈ 2 × the single-thread rate, so
the blanket monitor does not serialize the production pair. Provisional
decision: document-and-close (finalized in Phase 8 after the full-suite
re-run).

### B-2. A/B transport evaluations — full dual-branch module set

14 protocol modules carry a socket + service branch pair and already
have a `TransportEvaluationTest` (redis, mysql, postgresql, smtp, imap,
dns, ftp, modbus, snmp, ssh, syslog, coap, upnp, telnet-gateway). The 10
candidate modules without one (ldap, amqp, kafka, mqtt, nats, stomp,
xmpp, sip, rtsp, web-services) were assessed in B′ — verdicts below.

Workload = each module's existing/new `TransportEvaluationTest` profile
(5 runs + warmup, value-verified exchanges, machine-greppable EVAL lines).

#### B′ — applicability verdicts (evidence first, per the protocol-fix
discipline: each verdict cites the code, not an assumption)

| Module | Verdict | Evidence |
|---|---|---|
| rtsp | not applicable | the "service branch" server instantiates the SAME socket-branch core: `RtspServerService.doConnect` = `new RtspServer(port); server.start()` (`.../server/service/RtspServerService.java:35-36`) — one implementation, two lifecycles; and `RtspClient.send()` in standalone mode performs NO wire I/O (returns a hardcoded OK placeholder, `.../client/RtspClient.java` `send()`), so no client peer can generate wire traffic in either branch. A/B would measure lifecycle glue, not a transport. |
| sip | not applicable | same shape: `SipServerService.doConnect` = `new SipServer(port); server.start()` (`.../server/service/SipServerService.java:35-36`); the client package holds only the raw-byte service adapter (`convertToInput` returns empty — no outbound protocol path) and `SipRegistrationClient`, which BUILDS requests but never sends them (no transport field). |
| ldap | not applicable | socket branch REMOVED — commit 1bdd7c9b (enforce_dpdf Phase 5, D-21: service-prevailing, "socket branch removed"); `LdapClient` javadoc: "The socket branch (blocking Socket + LdapServer) was removed on this branch". |
| stomp | not applicable | headless broker (`StompBroker.accept(ByteTransport)`); TCP = service branch only (`StompServerService`); transports are in-memory / pipeline / WebSocket — no socket transport class. |
| nats | not applicable | headless `NatsServer.handleConnection(ByteTransport)` — "the core opens no sockets and has no accept loop"; TCP = service branch only. |
| mqtt | not applicable | headless `MqttBroker.handleConnection(MqttTransport)`; transports in-memory / pipeline / TLS / WebSocket — no socket transport; demos run in-memory pairs. |
| xmpp | not applicable | headless `XmppServer.handleConnection` — "the core opens no sockets"; pipeline + in-memory only. |
| kafka | not applicable | headless `KafkaBroker` — "Called by the service layer for each accepted connection"; pipeline + in-memory only. |
| amqp | not applicable | NO socket-branch server at all — `server/` contains only `service/AmqpContainerService`; the client is transport-agnostic. A server A/B needs two server branches. |
| web-services | not applicable | endpoint framework (`WebService` / `WebServiceRegistry` / request-response mappers), not a protocol client/server pair — there is no branch pair to A/B. |

Readout: the enforce_dpdf architecture converged on a single (service)
TCP path for the transport-agnostic cores, and the rtsp/sip
"service branches" are lifecycle wrappers around the same socket-branch
core — so the A/B approach does NOT extend beyond the 14 already
evaluated modules; the 14-module ledger stands as the full A/B set for
this effort. The service-branch-specific cost of the non-candidate
modules (selector → ring → parked-reader handoff, outbound task hop,
select wakeup, send-copy, line-receive parks) is covered by the JMH B-1
instruments instead, which is exactly what the P0-1/2/3 and P1-4..7
phases optimize. The remaining leaf modules outside the doc's scope
(http, http2, http3, grpc, graphql, http-proxy, …) expose TCP only
through the service branch as well (verified: no non-service socket I/O
in `web/http`, `web/http2`, `web/grpc`), so they are candidates only if
a socket branch is ever re-introduced.

Baseline (phase B, 2026-12-15, same machine as B-1): medians of the 5
measured runs; per-run heap/vthread deltas stay in the test XMLs.
Phase re-runs add rows below their module's B rows — the Δ column of the
doc §2 table is service-vs-socket on the SAME phase's rows.

| Module | Workload | branch | throughput med | p50 med (ms) | p99 med (ms) | phase |
|---|---|---|---|---|---|---|
| redis | OLTP-polling (400 GET + 100 SET) | socket-client | 7165.87 ex/s | 0.13 | 0.26 | B |
| | | service-client | 2482.13 ex/s | 0.32 | 1.30 | B |
| | | socket-server | 6816.67 ex/s | 0.14 | 0.29 | B |
| | | service-server | 3899.16 ex/s | 0.24 | 0.52 | B |
| | | socket-client | 20794.24 ex/s | 0.04 | 0.10 | 3 (P0-1 re-run; socket path UNCHANGED — runs 2.9× the B day, machine state; the same-phase Δ is the ledger measure) |
| | | service-client | **16201.28 ex/s** | **0.06** | **0.15** | 3 (cumulative P0-2+P0-3+P0-1, first re-run since B — same-phase Δ: **0.78×** throughput / **1.5×** p50 / **1.5×** p99 vs this run's socket client; B-day Δ was 0.35× / 2.5× / 5.0×) |
| | | socket-server | 27937.84 ex/s | 0.03 | 0.07 | 3 (machine state as above) |
| | | service-server | **21876.25 ex/s** | **0.04** | **0.10** | 3 (same-phase Δ: **0.78×** / **1.3×** / **1.4×** vs this run's socket server; B-day Δ was 0.57× / 1.7× / 1.8×) |
| | | socket-client | 22674.49 ex/s | 0.04 | 0.09 | 4 (P1-4 re-run; socket path UNCHANGED — 3.2× the B day, machine state) |
| | | service-client | **15881.15 ex/s** | **0.06** | **0.12** | 4 (cumulative P0-2+P0-3+P0-1+P1-4 — same-phase Δ: **0.70×** / **1.5×** / **1.3×** vs this run's socket client; Phase 3 was 0.78× — within machine-state variance; P1-4 is allocation-centric, its time win is the JMH row) |
| | | socket-server | 25511.13 ex/s | 0.04 | 0.08 | 4 (machine state as above) |
| | | service-server | **16841.89 ex/s** | **0.06** | **0.09** | 4 (same-phase Δ: **0.66×** / **1.5×** / **1.1×** vs this run's socket server; Phase 3 was 0.78×) |
| | | socket-client | 20689.16 ex/s | 0.04 | 0.12 | 7 (P1-7 re-run; socket path UNCHANGED — machine state vs Phase 4) |
| | | service-client | **15051.49 ex/s** | **0.06** | **0.14** | 7 (cumulative P0-2+P0-3+P0-1+P1-4+P1-7 — same-phase Δ: **0.73×** / **1.5×** / **1.2×** vs this run's socket client; Phase 3 0.78×, Phase 4 0.70× — within the inter-phase band: P1-7 does not perturb the A/B relation, per the doc's "stats must not be a silent variable" check) |
| | | socket-server | 22941.26 ex/s | 0.04 | 0.06 | 7 (machine state as above) |
| | | service-server | **16658.24 ex/s** | **0.06** | **0.10** | 7 (same-phase Δ: **0.73×** / **1.5×** / **1.7×** vs this run's socket server; Phase 3 0.78×, Phase 4 0.66×) |
| mysql | OLTP-polling | socket-client | 5542.35 ex/s | 0.16 | 0.40 | B |
| | | service-client | 2799.66 ex/s | 0.33 | 1.16 | B |
| | | socket-server | 6602.86 ex/s | 0.14 | 0.30 | B |
| | | service-server | 2242.56 ex/s | 0.35 | 1.80 | B |
| postgresql | OLTP-polling | socket-client | 4427.97 ex/s | 0.21 | 0.39 | B |
| | | service-client | 2130.46 ex/s | 0.42 | 1.55 | B |
| | | socket-server | 3918.97 ex/s | 0.24 | 0.69 | B |
| | | service-server | 3279.04 ex/s | 0.29 | 0.53 | B |
| smtp | 500 full send transactions | socket-client | 1385.14 tx/s | 0.60 | 2.68 | B |
| | | service-client | 1492.43 tx/s | 0.65 | 1.19 | B |
| | | socket-server | 2774.37 tx/s | 0.35 | 0.59 | B |
| | | service-server | 1556.29 tx/s | 0.63 | 0.91 | B |
| | | socket-client | 7944.32 tx/s | 0.12 | 0.23 | 3 (P0-1 re-run; socket path UNCHANGED — runs 5.7× the B day, machine state) |
| | | service-client | **5843.80 tx/s** | **0.17** | **0.24** | 3 (cumulative P0-2+P0-3+P0-1, first re-run since B — same-phase Δ: **0.74×** / **1.4×** / **1.0×** vs this run's socket client; B-day Δ was 1.08× / 1.1× / 0.44× — the p99 lead flipped to parity) |
| | | socket-server | 8936.13 tx/s | 0.11 | 0.16 | 3 (machine state as above) |
| | | service-server | **6778.45 tx/s** | **0.15** | **0.19** | 3 (same-phase Δ: **0.76×** / **1.4×** / **1.2×** vs this run's socket server; B-day Δ was 0.56× / 1.8× / 1.5×) |
| | | socket-client | 6809.76 tx/s | 0.12 | 0.28 | 5 baseline (the imap 12:30 run; FULL-SUITE load regime — the service cells' 5 s p50 is the D-38 load behavior of this multi-round-trip workload, see O2-13) |
| | | service-client | 183.28 tx/s | 5.47 | 5.68 | 5 baseline (same run — under full-suite load; NOT comparable to the quiet-machine rows below) |
| | | socket-server | 8502.79 tx/s | 0.11 | 0.21 | 5 baseline (same run) |
| | | service-server | 183.40 tx/s | 5.46 | 5.68 | 5 baseline (same run — load regime as service-client) |
| | | socket-client | 3785.28 tx/s | 0.27 | 0.41 | 5 post-revert confirmation (quiet machine; the smtp reader was reverted with the imap reader — the opt-in never ran clean in a cell, so no opt-in medians exist) |
| | | service-client | 3925.62 tx/s | 0.24 | 0.41 | 5 post-revert confirmation (same-phase Δ vs this run's socket client: 1.04× / 1.1× / 0.76×) |
| | | socket-server | 3934.74 tx/s | 0.25 | 0.38 | 5 post-revert confirmation |
| | | service-server | 5506.20 tx/s | 0.18 | 0.28 | 5 post-revert confirmation (same-phase Δ vs this run's socket server: 1.40× / 1.4× / 0.74× — the D-28 service-wins-p99 regime) |
| imap | 500 single-message FETCH | socket-client | 7647.42 ex/s | 0.12 | 0.28 | B |
| | | service-client | 4042.81 ex/s | 0.23 | 0.67 | B |
| | | socket-server | 6994.61 ex/s | 0.12 | 0.86 | B |
| | | service-server | 4514.57 ex/s | 0.20 | 0.52 | B |
| | | socket-client | 7064.80 ex/s | 0.12 | 0.47 | 5 baseline (2026-12-15, pre-opt-in, P0-2/3/1+P1-4 code; FULL-SUITE load regime — the P1-4 verification run; 4/4 cells green) |
| | | service-client | 3880.78 ex/s | 0.18 | 1.36 | 5 baseline (same run) |
| | | socket-server | 8839.06 ex/s | 0.10 | 0.30 | 5 baseline (same run) |
| | | service-server | 4596.97 ex/s | 0.17 | 0.90 | 5 baseline (same run) |
| | | ALL FOUR | **NO MEDIAN** | — | 5 opt-in attempt (2026-12-15 14:28 run, concurrent-run load regime): socket-client 5 s SOTE at fetch #35; socket-server JUnit 300 s timeout — in-flight rate ≈ 1.67 ex/s at fetch #302/500 vs the 8,839.06 baseline row above (the SPI default's 1 ms idle-gate continuation degrades to the socket's fixed 5 s SO_TIMEOUT — O2-13); service-client 5 s SOTE during LOGIN; service-server HUNG 80+ min (worker killed; kernel queues 0, server session parked in the ring wait, client in an interrupt-swallowed read loop — JUnit SameThread timeout). **REJECTED — opt-in reverted** |
| | | socket-client | 10827.50 ex/s | 0.09 | 0.16 | 5 post-revert confirmation (quiet machine; the revert restores the baseline reader exactly, so these rows are the final Phase-5 A/B state) |
| | | service-client | 7471.98 ex/s | 0.13 | 0.21 | 5 post-revert confirmation (same-phase Δ vs this run's socket client: 0.69× / 1.4× / 1.3×) |
| | | socket-server | 12244.11 ex/s | 0.08 | 0.15 | 5 post-revert confirmation |
| | | service-server | 8983.52 ex/s | 0.11 | 0.18 | 5 post-revert confirmation (same-phase Δ vs this run's socket server: 0.73× / 0.8× / 1.2× — the D-29 keep-both regime) |
| dns | 1000 A-queries + 100 TC→TCP | socket | 2641.14 q/s | 0.30 | 1.11 | B |
| | | service | 190.75 q/s | 0.13 | **60.87** (≈ the doc §2 ≈60 ms regime) | B |
| | | socket | 5121.04 q/s | 0.15 | 0.85 | 1 (P0-2; no-timeout wiring; socket path unchanged — machine noise vs B) |
| | | service | **8439.01 q/s** (44×) | 0.08 | **0.59** (103× — out of the ~60 ms regime; at/above the socket branch this run) | 1 (P0-2, no-timeout) |
| ftp | 300 NLST (per-exchange data conn) | socket | 2683.59 ex/s | 0.33 | 0.56 | B |
| | | service | 419.43 ex/s | 0.54 | **57.04** (tail-dominated) | B |
| | | socket | 2360.88 ex/s | 0.37 | 0.88 | 1 (P0-2; machine noise vs B) |
| | | service | **1696.41 ex/s** (4×) | 0.52 | **1.55** (37× — out of the per-exchange data-connect tail) | 1 (P0-2, no-timeout) |
| ssh | 300×256 B + 30×64 KB echo | socket | 586.27 ex/s | 0.38 | 16.24 | B |
| | | service | 419.51 ex/s | 0.74 | 19.99 | B |
| | | socket | 1033.89 ex/s | 0.21 | 9.01 | 2 (P0-3 re-run; socket path unchanged — machine noise vs B, consistent with the same-code JMH rows running ≈10 % faster) |
| | | service | **900.34 ex/s** (2.15×) | **0.32** (2.3× — ledger criterion met: ≤ 0.42 ms) | **9.36** (2.1×) | 2 (P0-2+P0-3; residual service-vs-socket gap 0.32 vs 0.21 = 1.5× is P0-1's territory — the outbound VT task hop) |
| | | socket | 944.65 ex/s | 0.22 | 9.89 | 3 (P0-1 re-run; socket path unchanged — 9 % below the phase-2 day, machine state) |
| | | service | **829.29 ex/s** | **0.33** | **10.49** | 3 (cumulative P0-2+P0-3+P0-1 — same-phase Δ: **0.88×** throughput / **1.5×** p50 / **1.06×** p99 vs this run's socket; phase-2 Δ was 0.87× / 1.5× / 1.04×. The residual 1.5× p50 gap is UNCHANGED by the outbound-hop removal: the ~6.8 µs hop is ≈ 2 % of this 0.33 ms p50 — below the 5-run-median A/B resolution, so the P0-1 effect is JMH-verified (B-1 drain pair), not A/B-visible at this workload; the remaining gap is per-exchange protocol/cryptographic work, not transport scheduling) |
| snmp | 300 GET + 100 GETBULK | socket-manager | 4979.41 ex/s | 0.19 | 0.35 | B |
| | | service-manager | 2970.60 ex/s | 0.31 | 1.17 | B |
| | | socket-agent | 7551.56 ex/s | 0.12 | 0.24 | B |
| | | service-agent | 6691.52 ex/s | 0.14 | 0.30 | B |
| modbus | 400 reg-read + 100 reg-write | socket-client | 7413.34 ex/s | 0.11 | 0.53 | B |
| | | service-client | 5031.35 ex/s | 0.18 | 0.63 | B |
| | | socket-server | 11233.14 ex/s | 0.08 | 0.23 | B |
| | | service-server | 7575.89 ex/s | 0.12 | 0.41 | B |
| telnet (gateway) | 400×256 B echo stream | socket-client | 35337.25 ex/s | 0.03 | 0.05 | B |
| | | service-client | 15070.53 ex/s | 0.05 | 0.17 | B |
| | | socket-server | 34135.76 ex/s | 0.03 | 0.06 | B |
| | | service-server | 20010.92 ex/s | 0.05 | 0.10 | B |
| coap | 500 verified GETs | socket-client | 5841.91 ex/s | 0.16 | 0.42 | B |
| | | service-client | 6190.07 ex/s | 0.14 | 0.34 | B |
| | | socket-server | 5973.24 ex/s | 0.15 | 0.49 | B |
| | | service-server | 5823.13 ex/s | 0.15 | 0.34 | B |
| upnp (ssdp) | SSDP M-SEARCH pass | socket-receiver | 28498.55 ev/s | 0.01 | 0.12 | B |
| | | service-receiver | 27199.41 ev/s | 0.02 | 0.10 | B |
| syslog | 2000 small + 200 bulk messages | socket | 352413.48 msg/s | 0.00 | 0.02 | B |
| | | service | 83209.49 msg/s | 0.00 | 0.36 | B |

Baseline readout (local machine, phase B): the doc §2 regimes reproduce
— dns service p99 ≈ 60.9 ms (P0-2 target), ftp service p99 ≈ 57 ms
(per-exchange data-connect tail), ssh service p50 0.74 ms (P0-3 target
≤ 0.27 ms is against the doc's 0.35 ms machine class — this machine's
socket-branch p50 is 0.38 ms, so the P0-3 success criterion for THIS
ledger is service p50 ≤ socket p50 + 10 %, i.e. ≤ ≈ 0.42 ms); the
OLTP modules (redis/mysql/postgresql) are 2–3× behind on throughput
(socket-branch winners per the D-25/26/27 keep-both decisions); smtp is
the mixed case (service client wins p99, socket server wins
throughput); coap/upnp are tied (the below-threshold deltas of D-30/D-32).

### B-3. Full-suite timing (regression canary)

`./gradlew test` wall time before/after each phase (CI local-suite ~5 m 35 s
reference, 2026-12-13) — a perf change must not regress the suite budget.

Measurement shape: `./gradlew test --rerun --no-build-cache` — forces every
test task to really execute (a plain run is cache-saturated: 200 up-to-date,
nothing executes); compilation stays warm, matching the CI test-job shape
(compilation from cache, suites actually run). 60 of 65 test tasks
executed (the rest are no-ops: interoptests without opt-in, benchmarks
without tests).

| Phase | `./gradlew test` wall | notes |
|---|---|---|
| B (baseline) | 5 m 53 s (353 s), 2026-12-15 | green except 1 flake: `MediaServerDeviceSsdpE2ETest.genaSubscribePublishNotifyRoundTrip` (30 s SSDP discovery latch) failed under full 10-worker load, passed on isolated re-run — multicast timing flake, no code involved |
| 3 (P0-1 + D-16 fix) | 5 m 51 s (351 s), 2026-12-15 | green: 0 failing tasks, 0 flakes. The earlier 5 m 49 s Phase-3 run is what caught the dns D-16 first-read race (O2-11) plus the known upnp SSDP discovery-latch flake; both clean in the final run (D-16 fixed in 6 handlers, upnp flake passed) |
| 4 (P1-4) | 5 m 46 s (346 s), 2026-12-15 | green: 0 failing tasks, 0 flakes (confirmation run). The phase's first full-suite run (5 m 51 s) flaked `MediaServerDeviceSsdpE2ETest.genaSubscribePublishNotifyRoundTrip` (30 s GENA NOTIFY latch) under full 10-worker load — the SAME test + assertion as the Phase-B baseline flake row above (pre-optimization code, recorded "no code involved"); isolated re-runs 3/3 green, and the other three upnp E2E tests (same pooled-send path) passed in the full run. Known SSDP flake family (CLAUDE.md D-38), not a P1-4 regression |
| 5 (P1-5) | 5 m 22 s (322 s), 2026-12-15 | `:lego-flow-service:test :lego-flow-smtp:test :lego-flow-imap:test --rerun` (the three touched modules) green: 0 failures — incl. the new `PipelineByteTransportIdleDrainTest` (11), both `TransportEvaluationTest`s (8 cells — the post-revert confirmation rows in B-2), and the E2E classes. The 14:28 opt-in run (same two modules, pre-revert) is what the rejection evidence comes from: 3 eval cells SOTE + 1 cell hung the worker (O2-13). The full-suite canary runs in Phase F with the mechanism commit (the mechanism is additive — an SPI default method + one override + one TLS mirror — and the opt-in is reverted) |
| 6 (P1-6) | blocks 93/0 (9 files) + service 475/0 (55 files) batteries, 2026-12-15 | the touched-module batteries (blocks = the changed module incl. the new `SingleItemPathTest` 8; service = the `AbstractDataProcessor` base-class consumer gate — 475 = the P1-4-era 464 + the P1-5 idle-drain 11). The full-suite canary runs in Phase F (the change is additive — two interface defaults + two base-class overrides + a provably-equivalent early return — with zero in-tree call sites for the new methods at this point) |
| 7 (P1-7) | blocks 103/0 (10 files) + service 475/0 (55 files) + redis eval 4 cells 0 failures batteries, 2026-12-15 | the touched-module batteries (blocks incl. the new `ProcessorStatisticsFastPathTest` 10; service = the base-class consumer gate) + one A/B eval re-run (the doc's "stats must not be a silent variable" check — B-2 Phase-7 rows, same-phase Δ unchanged). The full-suite canary runs in Phase F |

---

## Decisions log

| # | Date | Decision | Evidence |
|---|------|----------|----------|
| O2-1 | 2026-12-14 | Execution order = PERFORMANCE_IMPROVEMENTS_2.md §5 verbatim (P0-2 → P0-3 → P0-1 → P1-4/5/6/7 → P1-8 → P2-*); baseline (JMH + A/B, all components) is measured BEFORE any optimization commit so every before/after pair is same-machine comparable. | owner directive 2026-12-14 + doc §5 |
| O2-2 | 2026-12-14 | Guardrails inherited from doc §4 unchanged: D-4 FIFO head-requeue, D-12 flush-before-close, D-41/42 InMemory close ordering + four-deque wiring, short-read contract, backpressure gate, PLAN §2 decision rule, D-38 30 s budget scale. Any P-item whose verification touches a guardrail re-runs the pinned regression suite (e.g. `PipelineByteTransportWriteOrderingTest`, `PipelineByteTransportShortReadTest`, `InMemoryByteTransportCloseOrderingTest`) inside the same commit. | doc §4 |
| O2-3 | 2026-12-15 | JMH 1.37 allocation profiling = the built-in `gc` profiler (`--prof gc`; emits `gc.alloc.rate` / `gc.alloc.rate.norm`). There is NO standalone `alloc` profiler in jmh-core 1.37 (the registered names are async, cl, comp, gc, jfr, stack, perf/perfnorm/perfasm, mempool, xperfasm, dtraceasm, pauses, safepoints, perfc2c — verified from the jar's `ProfilerFactory` registry); `--profiler alloc` and `--prof alloc` both fail (`ClassNotFoundException: alloc`). The option flag is `--prof`/`-prof` ("profiler" is only the value's `describedAs` label). | jmh-core 1.37 bytecode + openjdk/jmh@1.37 source; two failed runs |
| O2-4 | 2026-12-15 | JMH group-benchmark tail rule (applies to every group bench in `benchmarks/`): JMH 1.37 exposes NO iteration-end signal to user code — `Control` has only `startMeasurement`/`stopMeasurement` (verified: full class hierarchy dump, no `isDone`), and the peer thread is ALIVE at the tail (parked at the preTearDown barrier or already in the next phase's per-iteration state — verified by thread dump of an 18-minute hang where a peer-liveness check could never fire). Therefore every paced wait in a group bench is bounded (3 × 1 s budget) with a graceful early exit; steady-state waits are µs-scale so the budget bites only at the tail (correct) or after a ≥3 s peer stall (a short iteration is the honest outcome — tail and stall are indistinguishable from user code). No starvation asserts on the paced path. | thread dumps (preTearDown barrier vs in-loop producer); JMH 1.37 `Control.java` source |
| O2-5 | 2026-12-15 | B′ verdicts (see B-2): NONE of the 10 candidate modules extends the A/B approach — the 14 evaluated modules stay the full A/B set. ldap: socket branch removed (1bdd7c9b); stomp/nats/mqtt/xmpp/kafka: headless transport-agnostic cores, service-only TCP; amqp: no socket-branch server; web-services: not a client/server pair; **rtsp/sip: the "service branch" instantiates the SAME socket-branch core** (`RtspServerService.java:35-36` / `SipServerService.java:35-36` = `new *Server(port); start()`; the client-side `*ChannelHandler` is never wired, and `RtspClient` standalone mode performs no wire I/O) — A/B would measure lifecycle glue, not a transport. Per-module evidence in the B-2 table. | code inspection + git history |
| O2-6 | 2026-12-15 | JDK 25 selector wakeup facts (govern the P0-2 design): in JDK 25 the selector impls moved to `sun.nio.ch` (`java/nio/SelectorImpl` no longer exists — verified via the openjdk/jdk@jdk25 tree). On macOS (kqueue), a VIRTUAL thread in unbounded `select()` parks via `Poller.pollSelector(kqfd, 0)` (`KQueueSelectorImpl.doSelect:112-115` → `untimedPoll`); ANY kqueue event — inbound data or the wakeup pipe — wakes it, so `wakeup()` (the byte-write to the interrupt pipe, `wakeup():322-334`) reliably wakes a blocked VT. BUT cross-thread `register()` and `interestOps()` do NOT trigger a wakeup: `setEventOps` (`:315-319`) only queues the key into `updateKeys`, and the kqueue `EV_ADD`/`EV_DELETE` are installed only at the NEXT `doSelect` entry (`processUpdateQueue`, `doSelect:109`). Under unbounded select a registration therefore stays dormant until some other event or an explicit wakeup. Consequence: no-timeout mode REQUIRES an explicit `selector.wakeup()` at every cross-thread registration site — `ServiceGroup` already does (`registerConnector:174`, `registerData:198`); `SelectableChannelManager` does NOT (registerChannel / registerServerChannel / registerAuxiliary(Channel/ServerChannel) / handleAccept) — those latent registration tails are part of what the 50/100 ms poll was masking (the dns p99 ≈ poll window). `PipelineByteTransport.registerOps()` already edge-wakes on OP_WRITE arm (`:215-224`), so the outbound path is wakeup-complete. | openjdk/jdk@jdk25 `sun/nio/ch/{SelectorImpl,KQueueSelectorImpl}.java` (fetched 2026-12-15) |
| O2-7 | 2026-12-15 | P0-2 design (from O2-6): (1) no-timeout mode = `select()` + a backstop scheduler VT that sleeps 1 s and calls `selector.wakeup()` while running (doc §3 P0-2: "slow wakeup scheduler every N ms that only checks running/teardown flags"; 1 s keeps the stop() join(5000) margin and bounds any missed-wakeup tail at 1 s; per-tick cost is one µs-scale idle wake). (2) `SelectableChannelManager`: 3-arg ctor `selectTimeoutMs == 0` = no-timeout (new), `> 0` = bounded legacy (unchanged), `< 0` = IAE; the single-arg ctor becomes no-timeout (the doc's "default for data selectors" — this class's single selector IS the data selector); explicit `selector.wakeup()` added at every registration site (O2-6). (3) `ServiceGroup`: data selectors default to no-timeout + per-selector backstop; the connector selector stays bounded at 100 ms (doc: "keep the bounded timeout for connector/teardown paths"); legacy `selectTimeoutMs(t>0)` pins ALL selectors bounded at t (existing contract, `ServiceGroupTest:62` asserts 0 throws — kept); new `dataSelectTimeoutMs(t)` (0 = no-timeout) exposes the documented ladder via `LATENCY_SENSITIVE_SELECT_TIMEOUT_MS = 10` / default 100. (4) A/B re-runs for the poll-window-tail modules (dns, ftp) use the no-timeout constructor. | doc §3 P0-2 + O2-6 |
| O2-8 | 2026-12-15 | P0-2 exposed a D-38-scale budget in the dns one-shot TCP path: `DnsServerService.DEFAULT_TCP_READ_TIMEOUT_MS` = 5 s doubles as the D-12 flush-before-close budget, and in the 7-module 10-worker parallel-suite run (the CI load regime) the writable-event drain task was starved past 5 s once — the flush expired, the close discarded the still-queued response, and the client saw a bare EOF ("Connection closed before message length", bulk query of run 1). Solo module run: green. This is the documented whole-JVM stall regime (D-38: the 3 s read budgets failed the instrumented second full-suite run in CI 131010741632), NOT a no-timeout wakeup defect — in no-timeout mode an armed OP_WRITE is an immediately-ready key, so the write dispatches within one select iteration; the 5 s hole is VT scheduling latency of the drain task. Fix: default 30 s (the D-38 policy scale). A vanished peer does not hold the budget — the drain's write fails fast, latches the transport closed, and the flush returns false at its open check. Residual risk noted: the CLIENT-side TCP read budget (the user query timeout, default 5 s) must outlive the server's 30 s per-exchange worst case per the D-38 ftp precedent (server 60 s → client 90 s detector) — a follow-up candidate for Phase F if it flakes in the final full-suite runs. | parallel-suite failure 2026-12-15 + solo re-run green + D-38 precedent |
| O2-9 | 2026-12-15 | P0-3 design (implements doc §3 P0-3 with four implementation realities discovered in code): the inbound `available` Semaphore is replaced by a volatile `ready` flag + `LockSupport` park/unpark SPSC signaling. (a) **No `LockSupport.unpark(Object)` exists** — unpark targets a `Thread`, so the reader publishes itself (`volatile readerThread`, set before the first park); stable in practice (one protocol VT per connection for the transport's lifetime), and a stale reference is bounded by the park slice, never a hang. (b) **The wake is UNCONDITIONAL** — a false→true guard on the writer races with the reader's pre-park clear (append→flag→unpark vs clear→park interleaving) and can drop the last wake of a cycle; the doc's "one release per select cycle" batching is instead realized consumer-side: the reader drains the WHOLE ring per wake, so extra wakes in a burst are no-op permit grants. (c) **The post-wake re-check trusts the ring, not the flag alone**: the reader's pre-park `ready=false` clear can erase a writer's flag write before the writer's unpark lands — the data is in the ring either way, so the wake loop checks `ready || count > 0 || open/eof`. (d) **Parked in 10 ms slices** to preserve the old `Semaphore.tryAcquire` interrupt responsiveness (LockSupport park ignores the interrupt flag; the old wait returned on interrupt and restored the flag — the slice makes an interrupted reader exit within ~10 ms, flag preserved). The data section stays `synchronized` (the monitor is the SPSC guard; grow/compact is the doc's fallback) — the B-1 `inboundHandoff` row measures the signaling swap, same op shape before/after. Subclasses adapted: `SslPipelineByteTransport` (onRead delivery + handshake flip → `wakeReader()`; the 0-fetch-on-EOF false-positive semantics preserved) and `MqttPipelineTransport` (one-shot receive → `waitForData()`, same wake/fetch shape). New `PipelineByteTransportSpscHandoffTest` (7): 100k lockstep iterations with per-byte order verification, 64 KB burst through the grow/compact path, paced fires while the reader is parked, markEof/close wake of a parked reader, buffered-then-EOF, interrupt-exits-fast. | compile evidence (the missing `unpark(Object)` overload) + race derivations + 7-test soak |
| O2-11 | 2026-12-15 | Phase-3 full-suite regression exposed a **D-16 regression** (enforce_dpdf WIP D-16, 2026-12-06): the dns one-shot TC→TCP exchange intermittently lost its ENTIRE request — server "Stream read timed out after 30000 ms" + client bare EOF ("Connection closed before message length"), ~1 % per exchange. Per-event trace (74 accepts: 73 healthy, 1 dropped; the dropped one shows the 36-byte query read (`dispatchRead n=36`) but NO `onRead` delivery line): `SelectableChannelManager.handleAccept` registers the accepted channel and calls `selector.wakeup()` BEFORE `pipeline.fireConnect` — so the selector thread can read a fast client's query and dispatch `fireRead` before the accept VT has run `onConnect`; `DnsServerServiceHandler.onRead`'s `transportByChannel.get(channel)` returned null and the bytes were SILENTLY DROPPED; the exchange then parked on an empty ring until the 30 s read budget. D-16 documented exactly this race (observed live in the syslog TLS collector) and prescribed the fix: *service-branch handlers create per-client state through the map's `computeIfAbsent` from BOTH `onConnect` and the first `onRead`* — but the discipline was only ever applied to syslog/ftp/modbus/telnet. P0-2's registration-site wakeup (O2-6/O2-7) widened the pre-existing window from poll-boundary coincidence to systematic co-occurrence (the wake makes the first read land within µs of registration, racing the still-in-flight `fireConnect`); P0-3 is exonerated (bisected: the failure reproduces with P0-1 stashed, i.e. on P0-3-only code, and the mechanism is the accept path). Fixed with the D-16 pattern (idempotent `computeIfAbsent` from both paths; the transport is buffered, never dropped): `DnsServerServiceHandler`, `SshServerServiceHandler`, `AmqpContainerChannelHandler`, `KafkaBrokerChannelHandler`, `StompServerChannelHandler`, `MqttBrokerChannelHandler` (the latter extracts the TLS/pipeline pair factory — the factory wraps TLS initialization in `IllegalStateException` because a `computeIfAbsent` mapping function cannot throw checked exceptions, and throws on a TLS misconfig before registering anything; `onRead` handles an initialization failure exactly as `onConnect` did pre-D-16: log + close). Regression: `DnsOneShotTcpConnectRaceTest` (3000 one-shot TCP exchanges — pre-fix it failed within the first ~100; 3000/3000 green post-fix). Final verification: 6-module battery dns 520 / ssh 940 / amqp 446 / stomp 258 / kafka 1321 / mqtt 363 — 0 failures; full suite `./gradlew test --rerun --no-build-cache` 5 m 51 s, 0 failing tasks. | per-event accept/read/connect/wait trace across 74 exchanges; 5 confirmed failures (full-suite run, isolated eval, tight-loop repro ×2, bisection run); bisection (stash P0-1 → failure persists); D-16 (enforce_dpdf WIP) as the pre-existing rule; final battery + full suite |
| O2-12 | 2026-12-15 | P1-4 design (implements doc §3 P1-4 — pool the outbound send-copy): `PipelineByteTransport.send`'s mandatory enqueue-time copy takes its backing array from `BufferPool` for copies ≤ **64 KiB** (`MAX_POOLABLE_CAPACITY`, new constant); larger copies allocate directly. The bound is a **RAM policy**, not a perf one: parking `maxPoolSize` large buffers in the shared pool holds O(maxPoolSize × message size) for no reuse benefit — a large send copy is rare enough that the fresh allocation is the cheaper memory profile. Release points, at the exact moment the buffer's last byte is consumed: `onWrite` after the full write (a partial write keeps it checked out — the D-4 head requeue already tracks the live buffer), `close()` for whatever is still queued (old `clear()` discarded the arrays; now each is returned under the write lock), and the drain `IOException` path before `close()`. `InMemoryByteTransport` runs the same scheme on both send paths (NONE direct + TCP-semantic chunk split; the intermediate copy is returned after the split) and the receiver returns a buffer on FULL consumption (`receiveWithTimeout`; a partial read keeps it checked out with the head requeue; the zero-length poison marker is skipped by a `capacity > 0` guard). Three POOL correctness defects the variable-size traffic exposed, fixed in the same commit: (a) `getBuffer` VIOLATED its documented `capacity ≥ required` contract (returned whatever it polled — a caller could get a SMALLER buffer and overflow on its first put); (b) the fit-check scan re-offering a too-small buffer mid-scan is an **unbounded livelock** (a concurrent getter polls it right back; the two scans ping-pong it forever — caught live: a test thread spinning in `ConcurrentLinkedQueue.offer` inside `getBufferInternal`); the scan now HOLDS every polled buffer in a lazily-allocated local staging list until it ends (the steady-state hit stays allocation-free); (c) `returnBuffer` must not park zero-capacity buffers (they can never satisfy a positive request → the fit-check re-offers them forever → a `while size > 0 → getBuffer(1)` drain loop spins) or oversized ones (the RAM policy). Two JDK-25 realities: `ByteBuffer.get(ByteBuffer)` is REMOVED (verified: javac lists only `get(int)`/`get(byte[])` — the copy is `put`, exact-fit by construction), and `put(src)` takes ALL of src's remaining → the chunk split needs a bounded `copyBounded` (arraycopy for heap — zero allocation; 3 D-41 close-ordering tests caught the unbounded-put overflow). BENCH shape change: `sendCopyAlloc` now runs the full production round-trip (`send` + `onWrite`) — the Phase-B shape drained via the `getOutboundQueue()` test helper, which bypassed the pool's return path and would starve the pool under the pooled copy; baseline re-measured in the same shape same-day. Result: **1,096 → 24 B/op (−97.8 %)** per 1 KB send; the send copy itself is allocation-free in steady state; the residual 24 B is `ConcurrentLinkedQueue` node bookkeeping in the bench's degenerate single-connection regime (one-element pool queue oscillates empty↔1; multi-connection production keeps it non-empty → 0). Full-suite regression: the phase's first run flaked the upnp GENA NOTIFY latch — the SAME test/assertion as the Phase-B baseline flake (pre-optimization code, "no code involved"); isolated 3/3 green + confirmation full suite green (5 m 46 s). | JMH `sendCopyAlloc` same-shape pair (B-1 row) + `:lego-flow-service` 464/0 (incl. `BufferPoolTest`, D-41 suites, SPSC handoff) + isolated upnp 3/3 + confirmation full suite 5 m 46 s 0 failing + redis A/B (B-2 Phase 4 rows) |
| O2-13 | 2026-12-15 | P1-5 design + **measured rejection of the reader opt-in** (implements doc §3 P1-5): `ByteTransport.receiveUntilIdle(dst, idleMs, timeout, unit)` — the first-byte wait runs the FULL budget; after the first byte, a quiet gap of `idleMs` ends the read; -1 only when nothing arrived and (closed or budget exhausted); `idleMs=0` = single short read. `PipelineByteTransport` overrides it ring-native (direct `fetch` + the P0-3 wait section — the continuation cost is the park slice, not a per-chunk `receiveWithTimeout` re-entry); `SslPipelineByteTransport` mirrors via `observeHandshake()`. `MqttPipelineTransport` deliberately NOT overridden (its one-shot receive contract is specific to the legacy path). 11-test suite (`PipelineByteTransportIdleDrainTest`): the quiet-gap contract, first-byte-full-budget, overall-budget-beats-idle, EOF/close/interrupt exits, dst-full stop, `idleMs=0`, the InMemory default-impl shape. **The opt-in** (smtp/imap stream adapters: `receiveUntilIdle(bb, 1, 5, SECONDS)` instead of `receiveWithTimeout(bb, 5, SECONDS)`) was measured and **REJECTED**: (a) **socket branch, the headline regression** — the SPI default's continuation `receiveWithTimeout(dst, 1ms)` is honored only if the transport honors the slice; `SocketImapTransport.receiveWithTimeout` ignores the parameter (kernel read on the fixed 5 s SO_TIMEOUT) — so the 1 ms gate became a **5 s block per line batch**: the imap socket-server eval ran ≈ 1.67 fetches/s in-flight (fetch #302 at the JUnit 300 s timeout) vs the 8,839.06 baseline row in the same ledger; (b) under the 14:28 concurrent-run load regime the opt-in run failed 3 of 4 imap cells (socket-client 5 s SOTE fetch #35; socket-server the 300 s timeout above; service-client 5 s SOTE during LOGIN) and HUNG the fourth (service-server: 80+ min; forensics — kernel queues 0 both directions, server session VT parked in `waitForData`/`receiveUntilIdle`, client test thread in an interrupt-swallowed read loop: the adapter's 5 s deadline check runs only between `receiveUntilIdle` calls, but one call takes up to TWO 5 s waits (first-byte + continuation) and a delivered-byte return skips the check entirely; JUnit's `@Timeout(300)` SameThread interrupt cannot unblock a socket read, so the flag was never observed); the SAME code without the opt-in (the 12:30 full-suite run) was 4/4 green; (c) the JMH burst pair (B-1) showed the doc's "fewer parks" prediction does not hold in the microbench (park entries 2.004 → 2.990/line; only call re-entry halves, 2.0 → 1.0). **Disposition** (the doc's own decision pattern — measure, and on rejection document-and-close while retaining the mechanism): the two adapter files were reverted to the baseline reader; the mechanism (SPI default + ring-native override + TLS mirror + 11 tests + JMH pair) is RETAINED as a facility for slice-honoring transports, with the idle-gate requirement (the transport's `receiveWithTimeout` must honor the requested slice) documented in the SPI javadoc; the service-branch benefit remains UNRESOLVED — no clean opt-in A/B was ever obtained (every opt-in run was under load and failed or hung), so the service-branch rows of the doc's verification step are not satisfied, only bounded. A future retry needs: a slice-honoring socket transport (per-read SO_TIMEOUT clamp with the IDLE 0 = unbounded interplay) or a quiet-machine A/B of the service-branch-only opt-in (the Pipeline override's 10 ms park slice adds ~10 ms per quiet line batch at `idleMs=1` — a budget-fit question for the D-38 scale). | JMH burst pair (B-1 row) + the 12:30 green baseline run (4/4, EVAL medians in B-2) + the 14:28 opt-in run (in-progress results: 3 SOTE stacks + the 300 s timeout; live forensics: `jcmd Thread.dump_to_file` incl. parked VTs, `netstat` kernel-queue sampling ×6/30 s, thread-state delta across 80 min) + post-revert confirmation suites (B-3 row 5) |
| O2-14 | 2026-12-15 | P1-6 design + **measured allocation-equivalence finding** (implements doc §3 P1-6): `DataProcessor.consumeSingle(ctx, item)` / `submitSingle(ctx, item)` — the one-item forms for protocol cores that read ONE item per call; the `AbstractDataProcessor` overrides build the single-element array exactly once in one place via `Array.newInstance(type, 1)` (`new I[]{item}` is illegal generic array creation — the reflective factory is the only general way) and run the same filter/convert/accept (resp. filter/convert/produce) pipeline with the same statistics; the interface defaults delegate to the varargs forms (custom DPs keep today's behavior; no in-tree DP overrides `consume`/`submit`). `applyFilters` early-returns the caller's array on an empty filter list — provably equivalent (the old code's empty COW iteration returned the same reference), skipping the stage entirely. `DataFilter` class javadoc documents the in-contract pass-through shape: a filter MAY return the input array unchanged and the pipeline reuses the reference without copying; a transforming filter returns a fresh array; null/empty stops the stage. **The doc's "−1..−2 allocs/op" expectation does not materialize — measured, not predicted** (the P1-5 measure-and-report pattern): a 6-cell same-run JMH matrix (the varargs method is unchanged, so same-run is a valid A/B pair) — the escaping (production) shape is time-neutral and alloc-IDENTICAL (`consumeEscaping` 13.181 ±2.609 ns / 24.0 B/op vs `consumeSingleEscaping` 14.779 ±3.295 ns / 24.0 B/op) because the array contract forces exactly one single-element array in either form; the non-escaping shapes read +24 B/op on the single form (11.106/≈ 0 → 14.079/24.0; 13.688/≈ 0 → 14.304/24.0) because `Array.newInstance` is a reflective array factory C2 does not scalar-replace while the caller's varargs array in the bench's tight loop does — the microbench call site is the best case for scalar-replacement, so the gap is smallest exactly where the doc's expectation assumed a win; the transforming shape is alloc-identical (48.0 = 48.0). **Disposition: retained** — the change is an API addition + a provably-equivalent early return + a documented contract (the doc's own scope: "API addition only"), with zero behavioral change to any existing path: the call site no longer builds a varargs array (the allocation moves from the caller into one place in the DP for call sites whose JIT context does not scalar-replace), the no-filter stage skips the iteration, and the pass-through contract is pinned by `SingleItemPathTest`'s array-reference-identity assertion. The null microbench delta is the finding — recorded, not papered over. | JMH 6-cell same-run matrix (B-1 Phase-6 rows) + blocks suite 93/0 (9 files, incl. the new `SingleItemPathTest` 8) + service battery 475/0 (the `AbstractDataProcessor` base-class consumer gate; 475 = the P1-4-era 464 + the P1-5 idle-drain 11 — the service AGENTS.md count line was stale at 464/54 and is fixed in this commit) |
| O2-15 | 2026-12-15 | P1-7 design + measurement (implements doc §3 P1-7): `ProcessorStatistics` gains a per-direction **fast pair** — the `AtomicLong` count/amount pair for the direction's single type, resolved once at first use, holding the VERY SAME instances the `ConcurrentHashMap` maps hold for that type (the doc's "same `AtomicLong`s, same keys"): the fast path and the full path write into the same counters, so when a second type appears and the holder is invalidated, **no merge is needed** — every count recorded so far is already in the counters the full path reads. The per-direction multi-type latch is set when a second type appears (the amqp-performatives shape) and cleared only by `reset()` — a clean, permanent fallback for that direction; the two directions resolve independently (an `AbstractDataProcessor` records exactly one type per direction, so the production shape is fast on both). `statisticsEnabled` flag (default on): guards the production entry points `recordIn`/`recordOut` (the `AbstractDataProcessor` call sites); the public `recordInFull`/`recordOutFull` are the unconditional full path — the fallback and the legacy-shape measurement entry. Hot path: two string-keyed `ConcurrentHashMap.get` per record (hash + bin) → one volatile holder read + a reference compare. **Measured**: same-run pair `recordStats` fast **4.743 ±0.037 ns/op** vs full **11.723 ±0.026 ns/op** — **−59.5 % (2.47×)**; machine sanity: the full-path shape reads 10.99 (B day) / 11.841 (Phase-6 day) / 11.723 (today) — same code at baseline speed, so the pair is valid. **Bound** (the doc's "re-run one suite with stats off to bound its current contribution"): `consumeNoFiltersStatsOff` 1.761 ±0.027 vs `consumeNoFilters` 4.067 ±0.082 ns/op — the statistics section is ≈ 57 % of the no-filter consume at micro scale; a suite-level off-switch would require a production hook, so the JMH shape is the honest bound. **A/B unchanged**: the redis D-6-shape re-run's same-phase Δ is 0.73×/0.73× (Phase 3 0.78×/0.78×, Phase 4 0.70×/0.66×) — stats is not a silent variable in the ledger. | JMH same-run pair + stats-off bound (B-1 Phase-7 rows) + blocks 103/0 (10 files, incl. the new `ProcessorStatisticsFastPathTest` 10: fast-path records, fast+full same-counter combine, multi-type fallback both directions, direction independence, the disabled flag (no-op + re-enable), reset invalidation (incl. clean restart), 8-thread ×100k single-type + alternating-type exactness) + service 475/0 + redis 4 cells 0 failures (B-2 Phase-7 rows) |
| O2-10 | 2026-12-15 | P0-1 design (implements doc §3 P0-1): the outbound drain runs **INLINE on the selector thread** — symmetric with the TCP `fireRead` path, which was already inline (the write path was the only hop in `SelectableChannelManager`; the audit confirmed this before any edit). `SelectableChannelManager.dispatchKey` OP_WRITE: `processingPool.submit(...)` → inline `pipeline.fireWrite(channel)`, try/catch → LOG.error + `pipeline.fireError` (error containment identical to the old pool task). `ServiceGroup` had a **DOUBLE hop** (`processingPool` → `ProcessingThread.processWritable` → static `PROCESSING_POOL`) — both removed; the writable branch is now inline on the loop thread with per-event timing into `ServiceGroupStatistics`. **Coalescing falls out**: one key per select iteration, and a drain that empties the queue disarms OP_WRITE via `registerOps` — a duplicate writable event cannot re-submit a drain while one is in flight; the D-4 FIFO head-requeue invariant is preserved (the drain still runs under the transport's lock and re-inserts partial buffers at the head). No pool opt-out built: the onWrite audit covers ~35 module handlers — all thin channel→transport drain delegates or no-ops (nothing blocks), so the inline drain cannot starve the selector. `ServiceGroup.selectorLoop` gained the D-47 `RuntimeException` guard (ClosedSelector/CancelledKey/IOException were the only catches) — required now that the drain runs in-loop. `ProcessingThread.processWritable` retained for direct use (pinned by `ProcessingThreadTest`), documented as the legacy pool-hop shape. Measurement: pre-P0-1 production shape = the B-1 `drainViaPool` row (6.95 µs/op — the ~6.76 µs task-hop tax), post-P0-1 = `drainInline` (0.19 µs/op); the same-day pair re-measurement is identical to baseline (no machine drift on this pair), so the −6.76 µs/op is pure shape. The A/B signature is below the 5-run-median resolution of the ping-pong workloads (ssh same-phase Δ unchanged at 0.87→0.88×; redis/smtp same-phase Δ improved 0.35×→0.78× and 0.56×→0.76×, cumulative over P0-2/3/1, with the unchanged socket branch running 2.9–5.7× the B day on machine-state variance) — the hop is a JMH-verified removal, not an A/B-visible one at this workload scale. | code audit (all onWrite implementations; TCP fireRead already inline) + service suite 464/0 + ssh suite 940/0 (server-branch E2E — the D-4 flake surface) + JMH drain pair + A/B medians (B-2 Phase 3 rows) |

---

## Phase logs

### Phase B — baseline

- [x] Read the §1 hot-path map, §3 proposals, §4 guardrails
- [x] Locate the 14 existing `TransportEvaluationTest` classes; identify the 10 candidate modules without one (B′)
- [x] Add JMH instruments (P2-11 set + P1-6/P1-7 + P1-8) — measure CURRENT code (4 classes in `benchmarks/`; group-bench tail rule O2-4; `gc` profiler O2-3)
- [x] Run JMH baseline → B-1 table (formal 3×2 s / 5×3 s / fork 1 / `--prof gc`, all rows green)
- [x] B′ applicability check → verdicts O2-5 (all 10 not applicable; the 14 evaluated modules stay the full A/B set)
- [x] Run A/B baseline (14 existing) → B-2 table (2026-12-15, all medians recorded; suite exit 0)
- [x] `./gradlew test` baseline wall → B-3 (5 m 53 s; 1 upnp SSDP discovery-latch flake, passed isolated)

### Phase 1 — P0-2 (select timeout) — DONE 2026-12-15

- [x] No-timeout select mode + slow wakeup scheduler backstop (both managers; O2-6/O2-7; registration-site wakeups)
- [x] Per-ServiceGroup builder timeout ladder (10 ms latency-sensitive, 100 ms default) — `dataSelectTimeoutMs` + `LATENCY_SENSITIVE_SELECT_TIMEOUT_MS`; connector stays bounded
- [x] JMH `selectWakeupLatency` before/after — 2.90 → 2.814 µs (same mechanism); new `schedulerTickCost` 2.731 µs (backstop adds no tail) → B-1 Δ column
- [x] dns A/B re-run (D-14 workload) → ledger row; **target met: service p99 60.87 → 0.59 ms** (103×), throughput 190.75 → 8439.01 q/s (44×); ftp re-run as a second poll-window-tail module (57.04 → 1.55 ms)
- [x] Full service-module suite (457/0) + affected module suites green (dns/ftp/upnp/amqp/nats/xmpp/stomp parallel: 2927/0)
- [x] O2-8 follow-up: the parallel regime exposed the dns 5 s flush-before-close budget → 30 s D-38 scale (`network/dns`)

### Phase 2 — P0-3 (SPSC handoff) — in progress 2026-12-15

- [x] Volatile ready flag + LockSupport park in place of Semaphore; synchronized data section kept (grow/compact fallback) — O2-9 (a–d)
- [x] Batched wake — realized consumer-side (drain-whole-ring per wake; unconditional writer unpark, O2-9 b)
- [x] `PipelineTransportTest` + `PipelineByteTransportShortReadTest` unchanged-green (both 8/8, unmodified sources)
- [x] New 100k-iteration concurrent soak — `PipelineByteTransportSpscHandoffTest` (7 tests, value-verified) green
- [x] Full service-module suite green — 464/0; `MqttPipelineTransport` user verified — mqtt suite 363/0
- [x] JMH spscHandoff vs semaphoreHandoff → B-1 Δ (149,041 → 146,554 ops/s ≈ 0; **32.0 → 16.0 B/op −50 %**; same-code rows sanity-check the machine)
- [x] ssh A/B re-run → ledger row: service **900.34 ex/s / p50 0.32 ms / p99 9.36 ms** (baseline 419.51 / 0.74 / 19.99) — **this machine's ledger criterion met (≤ 0.42 ms)**; the doc's absolute 0.27 ms is NOT met on this machine (socket branch itself runs 0.21 ms here); residual 1.5× gap = P0-1's outbound hop (Phase 3)
- [x] Full-suite regression (`./gradlew test --rerun --no-build-cache`, 5 m 57 s): green except the B-3-logged `MediaServerDeviceSsdpE2ETest` 30 s SSDP discovery-latch flake (same class/test/line, 10-worker regime; isolated upnp re-run 526/0 — multicast timing, no ring code involved)
- [x] DONE 2026-12-15

### Phase 3 — P0-1 (outbound hops)

- [x] `onWrite` drain on the selector thread (common case); pool only for the blocking case — inline in BOTH managers; no pool path retained (the onWrite audit found nothing that blocks — O2-10)
- [x] Coalesce writable events (skip duplicate submission) — falls out: one key per select iteration + the emptying drain disarms OP_WRITE (O2-10)
- [x] `PipelineByteTransportWriteOrderingTest` + ssh server E2E green (D-4 flake) — service 464/0, ssh 940/0 (incl. the server-branch E2E)
- [x] JMH `drainInline`/`drainViaPool` pair → B-1 Δ (0.191 / 6.955 µs/op same-day re-measurement; production switched to the inline shape, −6.76 µs/op)
- [x] redis + smtp A/B re-runs → ledger rows (cumulative P0-2/3/1, first re-run since B; ssh re-run too — same-phase Δ 0.88×, residual 1.5× p50 gap unchanged and JMH-attributed)
- [x] Full-suite regression caught the **D-16 first-read-before-onConnect race** in the dns one-shot TCP path (O2-11): traced, bisected (P0-1 exonerated), fixed in 6 handlers (dns/ssh/amqp/kafka/stomp/mqtt) with the D-16 `computeIfAbsent`-from-both pattern; regression test `DnsOneShotTcpConnectRaceTest` (3000 one-shot exchanges — failed within ~100 pre-fix, green post-fix)
- [x] Phase docs (service ARCHITECTURE "Accept Path Contract (D-16)" + "Outbound Dispatch (inline drain)"; per-module REQUIREMENTS for the 6 D-16 modules + service; top REQUIREMENTS entries) + affected suites re-run (6-module battery: 3,848 tests, 0 failures) + full-suite regression (5 m 51 s, 0 failing tasks, 0 flakes) + commits (D-16 fix + P0-1)

### Phase 4 — P1-4 (send-copy pooling) — DONE 2026-12-15

- [x] `PipelineByteTransport.send` pool-backed array, returned in `onWrite` after the buffer's last byte is on the wire; partial writes keep it checked out (also: `close()` returns the still-queued buffers — the old `clear()` discarded arrays; the drain `IOException` path returns the checked-out buffer)
- [x] `InMemoryByteTransport` same treatment (NONE direct path + TCP-semantic chunk split via bounded `copyBounded`; the receiver's `receiveWithTimeout` returns a buffer on full consumption; poison marker skipped by `capacity > 0`)
- [x] Pool exhaustion → fresh allocation fallback (never block)
- [x] Pool correctness defects fixed in-commit (O2-12): `getBuffer` fit-check contract enforcement + hold-local scan (unbounded livelock otherwise), `returnBuffer` size/zero guards, `MAX_POOLABLE_CAPACITY` = 64 KiB RAM policy
- [x] JMH allocation-rate 1 KB send loop → send copy 0 in steady state (1,096 → 24 B/op, −97.8 %; residual = CLQ node bookkeeping in the single-connection bench regime)
- [x] redis A/B re-run → B-2 Phase 4 rows (same-phase Δ 0.70×/0.66× — P1-4's win is allocation-centric, below A/B time resolution; machine-state variance vs Phase 3)
- [x] Regression: service 464/0; full-suite first run flaked the known upnp SSDP GENA latch (identical to the Phase-B baseline flake — isolated 3/3 green, other upnp E2E tests on the same pooled-send path green in the full run); confirmation full suite 5 m 46 s, 0 failing tasks
- [x] Phase docs (service ARCHITECTURE "Send-copy pooling (opt_2 P1-4)" paragraph; service AGENTS outbound bullet; service REQUIREMENTS entry; top REQUIREMENTS entry) + commit

### Phase 5 — P1-5 (idle-drain receive) — mechanism DONE / opt-in REJECTED 2026-12-15

- [x] `ByteTransport.receiveUntilIdle(dst, idleMs, timeout, unit)` SPI default (first-byte wait = full budget; quiet-gap gate after; -1 contract; `idleMs=0` = single short read); `PipelineByteTransport` ring-native override on `fetch` + the P0-3 wait section (`waitForData` — the doc's `tryAcquire(idleMs)` shape, already in the tree); `receiveWithTimeout` contract untouched; `SslPipelineByteTransport` mirrors via `observeHandshake()`; `MqttPipelineTransport` intentionally not overridden (O2-13)
- [x] `PipelineByteTransportIdleDrainTest` (11) — quiet-gap contract, budget ordering, EOF/close/interrupt exits, dst-full, `idleMs=0`, InMemory default-impl shape — all green
- [x] Line-based protocol readers opt in (smtp/imap) — ATTEMPTED at `DEFAULT_IDLE_MS = 1` and **measured and REJECTED** (O2-13): socket branch 8,839 → ≈1.7 fetches/s + 3 cells SOTE + 1 cell hung under load vs 4/4 green same-code-without-opt-in; the two adapter files reverted to the baseline reader; the idle-gate requirement documented in the SPI javadoc; the mechanism retained as a facility
- [x] JMH `receiveLine` 3-chunk park-cycle count before/after — burst-regime pair added (`receiveLineCurrentBurst`/`receiveLineIdle`): park entries 2.004 → 2.990/line (the doc's "fewer parks" prediction does not hold in the microbench); call re-entry 2.0 → 1.0/line (B-1 row)
- [x] smtp/imap A/B re-runs → ledger rows (B-2 Phase-5 rows: 12:30 baseline, 14:28 opt-in attempt with no medians, 16:54 post-revert confirmation; same-phase Δ recorded on the confirmation rows)
- [x] Regression: service + smtp + imap battery 5 m 22 s, 0 failures (B-3 row 5; full-suite canary deferred to Phase F — the mechanism is additive and the opt-in is reverted)
- [x] Phase docs (service ARCHITECTURE/AGENTS channel-package note; service REQUIREMENTS entry; smtp + imap REQUIREMENTS entries — the attempt + rejection; top REQUIREMENTS entry) + commit

### Phase 6 — P1-6 (single-item DP/DF path) — DONE 2026-12-15

- [x] `DataProcessor.consumeSingle`/`submitSingle` (interface defaults delegate to the varargs forms — custom DPs keep today's behavior); `AbstractDataProcessor` overrides build the single-element array once via `Array.newInstance` (`new I[]{item}` is illegal generic array creation) and run the identical pipeline with the same statistics; `applyFilters` early-return on the empty filter list (provably equivalent — the empty COW iteration returned the caller's reference); the `DataFilter` pass-through contract documented in the class javadoc
- [x] `SingleItemPathTest` (8, new): flow + statistics for both forms, pass-through ARRAY-REFERENCE-IDENTITY (the array that reaches `accept` IS the array the filter saw), transforming, rejecting (no accept/produce call, no `recordOut`), the submit form + a rejecting output filter, varargs-vs-single parity — blocks suite 93/0 (9 files)
- [x] JMH 6-cell same-run matrix → B-1 Phase-6 rows: the escaping (production) shape time-neutral / alloc-identical (24.0 = 24.0 B/op — one mandatory single-element array either way); the non-escaping single form +24 B/op (the reflective factory escapes scalar-replacement); the transforming shape alloc-identical (48.0 = 48.0) — the doc's "−1..−2 allocs/op" expectation does not materialize → O2-14 (measured, retained, documented)
- [x] Regression: blocks 93/0; service battery 475/0 (the base-class consumer gate); the full-suite canary deferred to Phase F (additive API + provably-equivalent early return; zero in-tree call sites for the new methods at this point)
- [x] Phase docs (blocks AGENTS DP lines + test count 93/9; blocks ARCHITECTURE single-item forms + pass-through contract; service AGENTS stale count line 464/54 → 475/55 — the P1-5 idle-drain 11 tests; blocks REQUIREMENTS entry; top REQUIREMENTS entry) + commit

### Phase 7 — P1-7 (statistics fast path) — DONE 2026-12-15

- [x] Per-direction `AtomicLong` pair resolved once at first use — the `FastPair` holds the SAME instances as the CHM entries (no merge on fallback); clean fallback when a 2nd type appears (per-direction latch, cleared only by `reset()`); `statisticsEnabled` flag (default on) guards the production entry points; `recordInFull`/`recordOutFull` are the unconditional full path (O2-15)
- [x] `ProcessorStatisticsFastPathTest` (10, new): fast-path records, fast+full same-counter combine, multi-type fallback (both directions, independently), the disabled flag (no-op + re-enable), reset invalidation (incl. clean restart after reset), 8-thread ×100k single-type + alternating-type exactness — blocks suite 103/0 (10 files)
- [x] JMH recordStats ns/op → B-1 Δ: **4.743 ±0.037 (fast) vs 11.723 ±0.026 (full, same run) — −59.5 % / 2.47×**; machine sanity 10.99/11.841/11.723 on the same full-path code; the post-P1-7 consume re-measurements land in the B-1 rows (the consume shapes carry the statistics section inside them)
- [x] Suite re-run with stats off to bound the current contribution — JMH shape: `consumeNoFiltersStatsOff` 1.761 vs 4.067 ns/op (stats ≈ 57 % of no-filter consume); the A/B numbers are unchanged: redis D-6-shape re-run, same-phase Δ 0.73×/0.73× (within the Phase 3–4 band) → B-2 Phase-7 rows
- [x] Regression: blocks 103/0; service 475/0 (55 files); the full-suite canary deferred to Phase F
- [x] Phase docs (blocks AGENTS `ProcessorStatistics` subsection + count 103/10; blocks ARCHITECTURE thread-safety line; blocks REQUIREMENTS entry; top REQUIREMENTS entry) + commit

### Phase 8 — P1-8 (TLS measurement)

- [ ] JMH `sslWrapUnwrap` vs `sslEngineDirect` → B-1 row
- [ ] Decision gated on measured share (>50% of a TLS round trip → lock refinement, else document-and-close)

### Phase 9 — P2-9 / P2-10

- [ ] P2-9: `network/ftp/doc/USAGE.md` high-rate LIST/NLST → socket branch (branch-status line)
- [ ] P2-10: decide the master-only redis A/B drift detector (ratchet band, per-platform); implement or document the deferral

### Phase F — final

- [ ] `mvn compile` + `./gradlew test` full green
- [ ] JMH suite re-run → final B-1 rows
- [ ] A/B re-runs complete → final B-2 rows; §2 table updated in the document
- [ ] doc/REQUIREMENTS.md (top + service + blocks + touched modules), doc/ARCHITECTURE.md, README per CLAUDE.md rules
- [ ] Commit (no push)
