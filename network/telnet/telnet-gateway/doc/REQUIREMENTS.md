# Telnet Gateway — Requirements

## Requirements

### Gateway Core
1. Bridge TelnetConnection to Terminal
2. Strip IAC commands from inbound data before feeding terminal
3. Escape IAC bytes in outbound data from terminal
4. Automatic flush after each feed

### Option Negotiation
1. Auto-negotiate ECHO (enabled by default)
2. Auto-negotiate SUPPRESS_GO_AHEAD (enabled by default)
3. TTYPE negotiation — respond with terminal type
4. NAWS negotiation — update terminal dimensions

### Echo Control
1. Echo enabled by default
2. setEchoEnabled(false) to disable
3. Echo responds to DO/DONT negotiation

### Events
1. GatewayListener for CONNECTED, NEGOTIATED, RESIZED, TTYPE_EXCHANGED, DISCONNECTED

### Configuration
1. Custom OptionNegotiator via builder
2. Custom writer via builder

## Test Coverage
- TelnetGatewayTest — feed/echo, negotiation, TTYPE, NAWS, send, IAC escape (62)
- TelnetConnectionPairTest — L2 in-memory pair: IAC round trip, negotiation, subnegotiation (3)
- TelnetClientServiceTest / TelnetServerServiceTest — service-class unit suites (7 + 8)
- TelnetServiceBranchE2ETest — L3 service branch over loopback (8)
- TransportEvaluationTest — A/B transport evaluation, tag `transport-eval` (4)
- Total tests: 92 (6 files)

### Cost Estimate
| Metric | Value |
|--------|-------|
| Background agents | 1 (terminal-framework agent) |
| Agent tokens | ~45K |
| Agent tool calls | ~35 |
| Agent wall time | ~18 min |
| Files created/modified | 5 |
| Lines added/removed | +350 / -0 |
| Tests added | 9 (total: 9) |

## 2026-12-07: enforce_dpdf Phase 8 — service branch built, A/B evaluation, decision D-24 (keep both)

### Context
Standing task: enforce the DP/DF/service paradigm for all protocol
implementations, keeping a direct-socket variant only where the measured
performance/resource advantage is non-negligible (PLAN.md §2). Telnet
arrived with a socket branch (`TelnetClient` reader thread, `TelnetServer`
virtual thread per session) and the transport-agnostic shared core
(`TelnetConnection` byte[] feed + `Consumer<byte[]>` writer;
`TelnetGateway` feed/send). **No core extraction was needed** — the
phase was a pure service-branch build.

### Change
- **Service branch (built)**: `TelnetClientService` = non-blocking
  `SocketChannel` → `TcpDataChannel` → `PipelineByteTransport` → own
  `TelnetConnection` wired exactly like the socket client (auto-
  negotiation, data/command/subnegotiation callbacks; bounded connect
  default 5 s, bounded read default 30 s). `TelnetServerService` =
  `ServerSocketChannel` → `ServerDataChannel` → `ctx.registerServerChannel`
  + pipeline handler; per-client `ClientState` (transport + per-client
  `TelnetGateway` over a fresh `TerminalFactory` terminal + active flag)
  created from BOTH `onConnect` and first `onRead` (D-16); responses via
  `transport.send` drained in `onWrite`; `onSession`/`onDisconnected`
  callbacks mirror the socket server. New `lego-flow-service` dependency
  (pom + build.gradle in sync).
- **In-phase bug fixes (documented, behavior-only)**: (1) the socket
  `TelnetClient` reader loop called `connection.feed` without
  `connection.flush` — `TelnetParser` accumulates data until flush/IAC,
  so pure-text data never reached the `onData` callbacks; feed+flush
  added. (2) `TelnetServerService.doConnect` validates the terminal type
  up front (`TerminalFactory.lookup`) — terminal modules self-register in
  a static initializer, and the socket branch's silent per-session death
  on an unregistered type is not replicated.
- **Layered tests**: L2 `TelnetConnectionPairTest` (3), service-class
  unit suites (7+8), L3 `TelnetServiceBranchE2ETest` (8: echo incl. the
  RFC 856 CRLF→LF text-mode normalization, IAC survival, DM sync, TTYPE
  subnegotiation, concurrent sessions, teardown, bounded connect failure,
  4 KB chunk), A/B `TransportEvaluationTest` (4, tag `transport-eval`).
  Module: 62 → 92 tests in 6 files.
- **Decision D-24: keep both** — the socket branch sustained >10% better
  in BOTH directions, in every run of every metric (2026-12-07, loopback
  TCP, 5 runs of 400 × 256-byte echo round trips, identical peer per
  direction): client A/B socket 31501.33 vs service 18876.61 exchanges/s
  (≈1.67×; p50 0.03 vs 0.05 ms; p99 0.06 vs 0.10 ms); server A/B socket
  31385.27 vs service 17353.55 (≈1.81×, run ranges non-overlapping);
  resource deltas ≈ 0 (steady-state, no leak signal). Why: the socket
  branch's per-session reader thread does a blocking read straight into
  the parser (zero thread hops) vs selector → onRead → parser → callback
  per exchange plus a longer JIT-warm path (service-client throughput
  ramps 9845 → 19045 over r1–r5). Same shape as D-14 (dns), D-15
  (syslog), D-20 (ftp), D-22 (snmp), D-23 (modbus). The eval harness is
  KEPT in the suite as `TransportEvaluationTest` per the keep-both
  precedent — rerunnable evidence.

### Verification
- `network/telnet/telnet-gateway` 92/92 green (6 test files; was 62 / 1
  pre-phase)
- `TelnetServiceBranchE2ETest` 8/8 over loopback TCP (bounded connect
  failure <5 s, no hang)
- `TelnetConnectionPairTest` 3/3 (L2 over the in-memory transport pair);
  service-class unit suites 15/15
- Full `./gradlew test` graph + `mvn install -pl '!benchmarks'` verified

See WIP.md Phase 8, D-24, and the telnet measurement table.

---

## 2026-12-08: enforce_dpdf CI fix (WIP.md D-31) — `testEchoRoundTrip` double-send bug, overfill-tolerant Collector

### Context
CI run 129734488109: `TelnetServiceBranchE2ETest.testEchoRoundTrip`
failed on ubuntu+windows at the data latch. The test sent the payload
twice, so both 13-byte echoes were delivered to one Collector with a
fixed 13-byte sink — whenever TCP coalesced the two echoes into one
segment (26 bytes), the first callback call overflowed
(`ArrayIndexOutOfBoundsException` in `arraycopy`), the callback died
on the selector thread, and the latch could never fire.
Segmentation-dependent → flaky (≈37 % when rerun in a loop locally;
the instrumented repro shows the 26-byte chunk + the AIOOBE). This
was a test bug, not a load stall.

### Change
- One send per collector — the register→send shape of the sibling
  tests (`testIacByteSurvivesEcho`, `testMultipleConcurrentSessions`,
  `testLargeEchoChunk`).
- The test `Collector` is overfill-tolerant: copies up to capacity,
  ignores the excess, counts down at capacity — the class of bug
  cannot recur in this rig.
- The data-path awaits run a 30 s load-tolerant budget (a budget is a
  hang detector; the class-level `@Timeout(90)` bounds a stuck test).

### Verification
- telnet-gateway module suite 92/92 green; the fixed class rerun 10×
  in a loop — 0 failures (≈37 % before the fix)

See WIP.md D-31.

---

**Last Updated**: 2026-12-08

## 2026-12-13: doc — AGENTS.md test count refreshed (104)

### Summary

Full local suite run (2026-12-13, all green) regenerated the module's
test-results: 104 tests (7 files), vs the 100 recorded in AGENTS.md —
two E2E test methods added with the D-38 30 s budget-scale work were not
reflected in the count. AGENTS.md refreshed to the run-verified number.

### Verification

- `network/telnet/telnet-gateway` suite green; per-class test-results sum to 104.

## 2026-12-17: Documentation re-scope (root AGENTS.md "Documentation Scoping")

- `AGENTS.md` — volatile per-commit info removed (test count); the 'Why both' A/B number now points to doc/ARCHITECTURE.md (D-24); README Tests badge 100 → 104 (the badge is the count's home); run history in this document.

## 2026-12-18: docs — code-vs-doc verification sweep

- `AGENTS.md` / `README.md` / `doc/ARCHITECTURE.md` — sessions run on PLATFORM threads (`new Thread` in `TelnetServer`), not virtual threads; the option table corrected to `TelnetOption` values (TERMINAL_SPEED = 42, NEW_ENV = 39); STATUS/TIMING_MARK are rejected (DONT/WONT) by the default negotiator, not "negotiated but not processed"; NAWS fires `ResizeEvent(cols, rows)` — the terminal itself is not resized (no resize API).

## 2026-12-19: CI 136515663532 family fix — the session-teardown test drives the removal deterministically

- `TelnetServiceBranchE2ETest.testSessionDisconnectRemovesClientState` — this module's 30 s teardown latch was the SAME shape as the pg one that starved both the 30 s scale (run 134701147783, macos: exactly 30.02 s) and the 90 s scale (run 136515663532, macos: 90.09 s): the awaited FIN round-trip (client close → manager EOF dispatch → handler `onDisconnect` → listener) is 3–4 sequential manager-thread hops riding machine load, and no latch budget outlasts the documented 3-min whole-machine stall — this module passed 136515663532 only because its latch window did not overlap the worst storm window (the pg entry in database/postgresql/doc/REQUIREMENTS.md carries the mechanism + the log evidence). Fix: the test now drives the removal through the handler's public `onDisconnect` on the rig's own accepted channel (`server.clients()` + `server.createChannelHandler()` — existing public seams, no new API, no test-count change); the listener fires on the test thread, the handler's first-caller-wins idempotency (the `clients.remove` null guard) makes the real background FIN a no-op, and the 30 s latch degrades to a race fallback.
- Verification: the E2E class clean locally (8/8, 0 failures); the FAMILY MUTATION ARM ran here (a neutralized `onDisconnect` — `var state = null` — turned the teardown test RED in 34 s: the drive has teeth); concurrent 8-suite load (the six family E2E classes + the full service + upnp suites, 4 workers, `--no-build-cache`) all green.

## 2026-12-25: Docs audit — AGENTS.md run-ID removal

- `AGENTS.md` — removed the CI run-ID citations (134701147783, 136515663532 — the two loaded-macos starve datapoints behind the deterministic-teardown decision) from the `TelnetServiceBranchE2ETest` L3 E2E entry: the invariants (deterministic `onDisconnect` drive, race-fallback latch, class backstop) are unchanged, and the case history stays in this doc/REQUIREMENTS.md (the entry now points here).

## 2026-12-30: Task #28 (follow-up) — README demo names converted to source-file links

the telnet-gateway README's demo list now links each demo to its source file in the demos module (the category-parent README tables from the documentation-arc commit carry the same link format; the count/rot surface is zero — no test counts, no demo-count prose).

## 2026-12-30: doc/specs pin — spec reference pinned (pointer-only) (task #48)

doc/specs/README.md is pointer-only: the gateway bridges the telnet-base/telnet-negotiation spec set (RFC 854 + the option RFCs, pinned in those modules' doc/specs) — the README points at them. README.md Documentation section + doc/COMPLIANCE.md now reference doc/specs (project-wide doc/specs rule, root AGENTS.md).
