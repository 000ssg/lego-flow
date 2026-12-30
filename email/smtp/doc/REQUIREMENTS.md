# SMTP Module -- Requirements

This document tracks the requirements, design decisions, and evolution of the SMTP module.

---

## Commit: Initial Implementation -- SMTP Client, Server, and Protocol (2026-07-04)

### Original Request

> Implement SMTP (RFC 5321) module with complete client and server implementations, ESMTP extensions, SASL authentication, STARTTLS, and Delivery Status Notifications.

### Reformulated Requirements

1. Implement SMTP command/reply codec per RFC 5321 text-based format
2. Support all core SMTP commands: EHLO, HELO, MAIL, RCPT, DATA, RSET, QUIT, NOOP, VRFY, EXPN, HELP
3. Support ESMTP extensions: SIZE (RFC 1870), 8BITMIME (RFC 6152), STARTTLS (RFC 3207), AUTH (RFC 4954), PIPELINING (RFC 2920), CHUNKING/BDAT (RFC 3030), DSN (RFC 3461), ENHANCEDSTATUSCODES (RFC 2034), SMTPUTF8 (RFC 6531)
4. Implement SASL authentication mechanisms: PLAIN (RFC 4616), LOGIN, CRAM-MD5 (RFC 2195), XOAUTH2
5. Implement dot-stuffing transparency per RFC 5321 section 4.5.2
6. Implement enhanced status codes per RFC 3463 (X.Y.Z format with class/subject/detail)
7. Implement SMTP server with virtual threads, pluggable handler, pluggable message store, relay restrictions
8. Implement SMTP client with STARTTLS, SASL auth, DATA and BDAT transfer modes
9. Implement high-level `MessageSubmission` API for one-shot sends
10. Implement Delivery Status Notifications (RFC 3464) for bounce, delay, and success reports
11. Provide demo applications for common SMTP scenarios
12. JDK-only implementation -- no external dependencies beyond SLF4J
13. Comprehensive test coverage for protocol, authentication, and codec layers

### Final Design Decisions

- **Text-based codec**: SMTP is line-oriented text; `SmtpCodec` utility class with static methods for encode/decode (no instance state needed)
- **Enum-based commands**: `SmtpCommand` enum for all 14 commands; `SmtpExtension` enum for all 9 ESMTP extensions with keyword mapping
- **Record for enhanced codes**: `EnhancedStatusCode` as a record with validation, predefined constants for common codes, and parse/wireForm methods
- **Session state machine**: `SmtpSession` with explicit `State` enum tracking the protocol state; command dispatch via switch expression
- **Virtual threads for server**: `Executors.newVirtualThreadPerTaskExecutor()` for one-thread-per-connection model, matching the blocking I/O style of SMTP sessions
- **Builder pattern for config**: `SmtpClientConfig.Builder` and `RelayConfig.Builder` for immutable configuration with sensible defaults
- **Interface segregation**: `SmtpHandler` for delivery policy, `MessageStore` for persistence, `SmtpAuthenticator` for auth mechanisms -- all independently pluggable
- **DSN as MIME generation**: `DsnGenerator` produces complete multipart/report messages per RFC 3464 format

### Implementation Details

- **Files created**: 31 Java source files across 6 packages (protocol, auth, server, client, dsn, demo)
- **Protocol package** (6 classes): `SmtpCommand` (14 commands), `SmtpReply` (3-digit codes + enhanced codes + multi-line), `SmtpCodec` (encode/decode commands and replies), `SmtpExtension` (9 extensions with EHLO parsing), `EnhancedStatusCode` (RFC 3463 record with 18 predefined constants), `DotStuffing` (stuff/unstuff with end-of-data detection)
- **Auth package** (6 classes): `SmtpAuthenticator` (interface), `PlainAuth`, `LoginAuth`, `CramMd5Auth`, `XOAuth2Auth`, `SmtpAuthException`
- **Server package** (8 classes): `SmtpServer`, `SmtpSession` (state machine), `SmtpHandler` (interface with `acceptAll()` and `forDomains()` factories), `MessageStore` (interface with `StoreResult` record), `InMemoryMessageStore`, `MailEnvelope` (sender + recipients + data + params), `RelayConfig` (builder with domain/sender/auth restrictions), `MessageStoreException`
- **Client package** (5 classes): `SmtpClient` (high-level AutoCloseable), `SmtpConnection` (lifecycle management), `SmtpClientConfig` (builder with TlsMode enum), `SmtpException`, `MessageSubmission` (static one-shot API with `DeliveryResult` record)
- **DSN package** (2 classes): `DeliveryStatus` (report model with `Action`, `NotifyType`, `ReturnType` enums and `RecipientStatus` record), `DsnGenerator` (multipart/report MIME builder)
- **Demo package** (3 classes): `SimpleSmtpDemo`, `MultiRecipientDemo`, `AuthSmtpDemo`

### Test Coverage

- Protocol tests: `SmtpCommandTest`, `SmtpReplyTest`, `SmtpCodecTest`, `SmtpExtensionTest`, `EnhancedStatusCodeTest`, `DotStuffingTest`
- Auth tests: `PlainAuthTest`, `LoginAuthTest`
- Total tests: 201 (148 @Test annotations in module + inherited from email/common)

### Cost Estimate

| Metric | Value |
|--------|-------|
| Background agents | 1 |
| Agent tokens | ~50,000 |
| Agent tool calls | ~40 |
| Agent wall time | ~15 min |
| Files created/modified | 31 created |
| Lines added/removed | +3,200 / -0 |
| Tests added | 201 (total: 201) |

---

## 2026-12-08: enforce_dpdf Phase 12 — core seam (Design B), service branch built, in-phase adapter fix, cross-module D-5 fixes, A/B evaluation, decision D-28 (keep both)

### Context
Standing task: enforce the DP/DF/service paradigm for all protocol
implementations, keeping a direct-socket variant only where the measured
performance/resource advantage is non-negligible (PLAN.md §2). SMTP
arrived lighter than redis: the protocol core (`SmtpClient` / `SmtpSession`)
was complete, the socket CLIENT was already bounded (60 s SO_TIMEOUT),
and it is the only protocol in the effort whose socket branch has real
in-path TLS (mid-stream STARTTLS swap + IMPLICIT). But: the server had NO
serve seam and UNBOUNDED session reads (a silent client pinned the session
thread), the `transport/` package was ORPHANED (SPI + in-memory pair + an
adapter with the known bug shape — ANY `n <= 0` mapped to -1, hardcoded 5 s),
and both "service branch" classes were STUBS (`SmtpService`: Mode enum +
fake `Consumer<ByteBuffer>` callback + a latent no-store bug — its doConnect
called `start()` without a MessageStore; `SmtpClientService`: socket client
behind a fake callback that sent a hardcoded `default@example.com` mail).

### Change
- **Core seam (Design B)**: because the socket branch keeps real in-path
  TLS, the socket field STAYS and the seam is at the STREAM level (unlike
  redis/pg/mysql, where the socket field was cleanly removable):
  `SmtpConnection(SmtpTransport, config)` (TLS mode ≠ NONE →
  IllegalStateException — the service branch is plaintext-only); the
  socket branch's `connect()` (TCP or IMPLICIT) and the service branch
  both run the same greeting → EHLO → optional STARTTLS/AUTH handshake
  over whichever streams are attached. `SmtpSession` gained a stream
  ctor (`in`/`out` re-pointed on the STARTTLS swap, reader rebuilt);
  `SmtpServer.handleConnection(SmtpTransport, sessionReadWaitMs[,
  onSessionEnd])` is the branch-neutral serve seam — builds the stream
  session, tracks it, spawns the session vthread; the socket accept loop
  calls `handleClient` directly (the per-task executor was removed
  entirely).
- **In-phase adapter fix**: `SmtpTransportStreamAdapter` now has the
  pg/mysql/redis bounded-read contract: bounded retry while
  `transport.isOpen()` → `SocketTimeoutException` at the cap
  (`DEFAULT_MAX_READ_WAIT_MS = 60_000`), -1 only closed-and-drained,
  zero-length sentinel returns 0.
- **Read bounds**: NEW socket-branch server bound — `SESSION_SO_TIMEOUT_MS
  = 600_000` (was UNBOUNDED); service client `readTimeout` default 60 s;
  service `sessionReadWait` default 600 s (the socket client was already
  bounded at 60 s).
- **Service branch**: stub `SmtpService` DELETED (public API change,
  PLAN §9 rule 4); `SmtpClientService` rebuilt — non-blocking
  `SocketChannel` → `TcpDataChannel` → `PipelineSmtpTransport` → the
  channel manager's selector; the shared core attaches in `doConnect`
  (greeting + EHLO + optional AUTH over the parked ring); bounded
  connect (5 s) / read (60 s = socket-branch parity);
  `SmtpClientChannelHandler` rebuilt (connect latch, `takeConnectError`,
  `markEof` on disconnect). New `SmtpServerService` (message store
  REQUIRED at build — closes the stub's latent bug; `localPort()` before
  connect throws) + `SmtpServerChannelHandler` (per-client `ClientState`
  created idempotently from BOTH `onConnect` and the first `onRead` —
  D-16; session-end callback + idempotent teardown).
- **Tests**: `SmtpTransportStreamAdapterTest` (5), `SmtpClientServiceTest`
  rewritten to the real API (7), new `SmtpServerServiceTest` (9), L3
  `SmtpServiceBranchE2ETest` (8 — send round trip + store verification,
  EHLO extension negotiation asserting STARTTLS absent on the service
  branch, chunked BDAT send, AUTH round trip + bounded AUTH failure,
  concurrent sessions, session teardown via the onDisconnected listener,
  bounded connect failure), A/B `TransportEvaluationTest` (4, tag
  `transport-eval`). Module: 461 → 478 tests in 33 files (17 stub-level
  tests removed).
- **Fixes found by the layered suite** (each root-caused with
  file/line evidence): (1) `InMemorySmtpTransport.createPair`'s two-queue
  shared-queue reordering hazard (D-5 — a multi-line reply arrived out of
  order) → four-queue; the SAME latent wiring was carried by
  `InMemoryPgTransport` and `InMemoryRedisTransport` (mysql already had
  the four-queue shape) — fixed in both; (2) the BDAT over-read — the
  session's BufferedReader fill buffers the next chunk's bytes and a
  separate raw read stalls on them (live on the service-branch E2E; the
  socket branch had the identical latent shape) → command lines and BDAT
  chunks now share one byte source (`SmtpSession.LineReader`); (3) the
  session-disconnect latch — a QUIT makes the session close the channel it
  owns, and the channel manager never dispatches `onDisconnect` for a
  self-closed channel (invalid selection key) → session-end callback
  threaded `SmtpSession` → `handleConnection` → the handler's idempotent
  teardown on `ClientState.active`.
- **Decision D-28: keep both** — the socket branch sustained >10% better
  in BOTH directions, in every run of every metric (2026-12-08, loopback
  TCP, 5 runs of 500 full send transactions, identical peer per direction):
  client A/B socket 7598.21 vs service 3436.97 sends/s (≈2.21×; p50 0.13
  vs 0.28 ms; p99 0.21 vs 0.45 ms); server A/B socket 8066.95 vs service
  3946.36 (≈2.04×; p50 0.12 vs 0.25 ms; p99 0.21 vs 0.34 ms); run ranges
  non-overlapping; resource deltas ≈ 0 (vthreads/os-threads Δ 0 steady;
  heap +6.8–11.0 MB socket vs +27.7–34.6 MB service — ring/state, no
  growth trend). Why: a full send is ≥4 command round trips + a multi-line
  EHLO reply, so the service branch's per-round-trip handoff cost
  (selector → ring → parked-reader wake) is multiplied per exchange — the
  widest ratio of the sync req/resp keep-both decisions. Same shape as
  D-14/D-15/D-20/D-22/D-23/D-24/D-25/D-26/D-27. Capability nuance
  (deferred, documented): the service branch is plaintext-only (R-4 — the
  mid-stream STARTTLS upgrade is the socket branch's in-path shape, not
  the whole-channel TLS data filter). The eval harness is KEPT in the
  suite per the keep-both precedent — rerunnable evidence.

### Verification
- `email/smtp` 478/478 green (33 test files; was 461 / 30 pre-phase)
- `SmtpServiceBranchE2ETest` 8/8 over loopback TCP (bounded connect
  failure, no hang)
- Full `./gradlew test` graph + `mvn install -pl '!benchmarks'` verified

See WIP.md Phase 12, D-28, and the smtp measurement table.

---

---

## Commit: Idle-Drain Reader Opt-In Attempt — Measured Rejection (2026-12-15, opt_2 P1-5)

### Context
opt_2 P1-5 (doc/plans/opt_2): the `ByteTransport.receiveUntilIdle(dst, idleMs, timeout, unit)` SPI quiet-gap read (after the first byte, a quiet gap of `idleMs` ends the read) was measured against the smtp stream reader — `SmtpTransportStreamAdapter` switched from `receiveWithTimeout(bb, 5, SECONDS)` to `receiveUntilIdle(bb, 1, 5, SECONDS)` at `DEFAULT_IDLE_MS = 1` (the doc's loopback floor).

### Outcome — rejected and reverted
- JMH burst-regime pair (opt_2 WIP B-1): park entries per line equal-or-worse (2.004 → 2.990), call re-entry halved (2.0 → 1.0) — the doc's "fewer parks" prediction does not hold at microbench level.
- A/B (opt_2 WIP B-2 Phase-5 rows, O2-13): the same code WITHOUT the opt-in was 4/4 green in the 12:30 full-suite run (service cells in the D-38 full-suite load regime — 183.28/183.40 sends/s, p50 5.46–5.47 ms); the 14:28 opt-in run under concurrent load never produced a clean cell median (the run was killed while the imap module's opt-in cell hung — the imap evidence below is the rejection basis); the post-revert quiet-machine confirmation is 4/4 green with the baseline reader restored (service-client 3925.62 sends/s p50 0.24 ms, same-phase Δ vs this run's socket client 1.04×/1.1×/0.76×; service-server 5506.20 sends/s p50 0.18 ms, Δ 1.40×/1.4×/0.74×).

### Change in this commit
None to the adapter — `SmtpTransportStreamAdapter` keeps the baseline `receiveWithTimeout(bb, 5, SECONDS)` read. The facility (SPI default + ring-native `PipelineByteTransport` override) lives in the service module (service doc/REQUIREMENTS.md, 2026-12-15 entry), with the idle-gate requirement (a transport's `receiveWithTimeout` must honor the requested slice) documented in the SPI javadoc.

See doc/plans/opt_2/WIP.md (Phase 5, O2-13).

## 2026-12-16: Zero-length-read assertion budget 100 ms → 1 s (mvn -T 1C load flake)

### Background
A local `mvn -T 1C clean install` (full parallel load) failed `SmtpTransportStreamAdapterTest.zeroLengthReadReturnsZeroImmediately`: the wall-clock measurement of the zero-length `read()` came back **149 ms** against the 100 ms ceiling. The adapter's zero-length path is a constant return (`len == 0 → 0`) that cannot block — the 149 ms is JVM scheduling/GC load from 10+ parallel forks, not adapter behavior (isolated run: 5/5 green).

### Changes
- **`SmtpTransportStreamAdapterTest.zeroLengthReadReturnsZeroImmediately`** — the "zero-length read must not block" ceiling raised 100 ms → 1 s (a wall-clock sanity ceiling, not a latency contract): 1 s stays 5x below the 5 s transport attempt a genuine blocking regression would exhibit (no peer data — the read waits out the full `receiveWithTimeout` before failing). The same change went to the four sibling copies (mysql, imap, redis, postgresql — see their entries).

### Verification
- `SmtpTransportStreamAdapterTest` — 5/5 (isolated and full-class runs, 2026-12-16).

- REFERENCES: the sibling module entries (2026-12-16) — the same fix in their `*TransportStreamAdapterTest` copies.

---

**Last Updated**: 2026-12-16

## 2026-12-17: Documentation re-scope (root AGENTS.md "Documentation Scoping")

- `AGENTS.md` — volatile per-commit info removed (test count); the count lives in the `README.md` Tests badge, run history in this document.

## 2026-12-18: docs — A/B pointer re-scope

- `AGENTS.md` — the "Why both" A/B measurement numbers moved to a pointer. `doc/ARCHITECTURE.md` — the A/B evidence bullet added (Transport Branches, D-28).

## 2026-12-19: CI 136515663532 family fix — the session-teardown test drives the removal deterministically

- `SmtpServiceBranchE2ETest.testSessionDisconnectRemovesClientState` — this module's 30 s teardown latch (comment carried the wrong premise: "the pg E2E observed one under full-suite load at 5 s") was the SAME shape as the pg one that starved both the 30 s scale (run 134701147783, macos: exactly 30.02 s) and the 90 s scale (run 136515663532, macos: 90.09 s): the awaited FIN round-trip (client close → manager EOF dispatch → handler `onDisconnect` → listener) is 3–4 sequential manager-thread hops riding machine load, and no latch budget outlasts the documented 3-min whole-machine stall — this module passed 136515663532 only because its latch window did not overlap the worst storm window (the pg entry in database/postgresql/doc/REQUIREMENTS.md carries the mechanism + the log evidence). Fix: the test now drives the removal through the handler's public `onDisconnect` on the rig's own accepted channel (`server.clients()` + `server.createChannelHandler()` — existing public seams, no new API, no test-count change); the listener fires on the test thread, the handler's first-caller-wins idempotency (`clients.remove` + the `active` CAS in `teardown` — the QUIT self-close path shares it) makes the real background FIN a no-op, and the 30 s latch degrades to a race fallback (the `sessionCount` unlist poll stays a 30 s single-unpark hop).
- Verification: the E2E class clean locally (8/8, 0 failures); concurrent 8-suite load (the six family E2E classes + the full service + upnp suites, 4 workers, `--no-build-cache`) all green; the mutation arm was verified on the telnet sibling (neutralized `onDisconnect` → red in 34 s).

## 2026-12-25: Docs audit — AGENTS.md run-ID removal

- `AGENTS.md` — removed the CI run-ID citations (134701147783, 136515663532 — the two loaded-macos starve datapoints behind the deterministic-teardown decision) from the `SmtpServiceBranchE2ETest` L3 E2E entry: the invariants (deterministic `onDisconnect` drive, race-fallback latch, class backstop) are unchanged, and the case history stays in this doc/REQUIREMENTS.md (the entry now points here).

## 2026-12-30: Source-comment audit (task #46) — javadoc rebuild narrative trimmed to invariant + pointer

`SmtpClientService`'s javadoc carried the Phase 12 rebuild narrative inline
("from the stub shape — a hardcoded default@example.com mail — to the real
channel datapath"). The history is already in doc/REQUIREMENTS.md (the
2026-12-08 Phase 12 entry); the javadoc keeps the invariant (real channel
datapath) plus a pointer. No behavior change.

## 2026-12-30: Task #28 (follow-up) — README demo names converted to source-file links

the smtp README's demo list now links each demo to its source file in the demos module (the category-parent README tables from the documentation-arc commit carry the same link format; the count/rot surface is zero — no test counts, no demo-count prose).

## 2026-12-30: doc/specs pin — reference specs pinned locally (task #48)

doc/specs: the module's spec set — RFC 5321 core + the extensions it implements (PIPELINING, 8BITMIME, DSN, ESMTP, STARTTLS, AUTH PLAIN/CRAM-MD5, SMTPUTF8, ID, message-size, return-path) local copies; 8 docs added in this pass. README.md Documentation section + doc/COMPLIANCE.md now reference doc/specs (project-wide doc/specs rule, root AGENTS.md).
