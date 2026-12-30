# IMAP Module -- Requirements

## Timeline Overview

- **Module Added**: June 2026
- **Tests**: 370 (31 files)
- **Dependencies**: blocks (DP/DF), service (TCP transport), email-common (MIME parsing)
- **Standards**: IMAP4rev2 (RFC 9051), IDLE (RFC 2177), CONDSTORE (RFC 7162), NAMESPACE (RFC 2342), SORT/THREAD (RFC 5256), MOVE (RFC 6851), LIST-EXTENDED (RFC 5258), LITERAL+ (RFC 7888), UNSELECT (RFC 3691)

---

## Requirements

### Protocol Codec
1. Encode tagged commands for the wire: `TAG COMMAND args\r\n`
2. Parse command lines into tag, command name, and argument components
3. Handle IMAP quoting rules: atoms, quoted strings with escape sequences, NIL
4. Encode and parse literal strings with synchronizing `{N}\r\n` and non-synchronizing `{N+}\r\n` headers
5. Parse parenthesized lists with nested grouping and quoted string handling
6. Parse sequence sets with ranges (`1:5`), individual numbers, wildcards (`*`), and comma separation
7. Format and parse flag lists `(\Seen \Flagged \Deleted)`
8. Parse IMAP response lines: tagged (with status and optional response code), untagged (`*`), continuation (`+`)

### Command Set (27 commands across 4 states)
1. **Any State**: CAPABILITY, NOOP, LOGOUT
2. **Not Authenticated**: LOGIN, AUTHENTICATE, STARTTLS
3. **Authenticated**: SELECT, EXAMINE, CREATE, DELETE, RENAME, SUBSCRIBE, UNSUBSCRIBE, LIST, NAMESPACE, STATUS, APPEND, IDLE
4. **Selected**: FETCH, STORE, COPY, MOVE, SEARCH, SORT, THREAD, EXPUNGE, CLOSE, UNSELECT, UID
5. Each command declares its required connection state for server-side enforcement
6. UID prefix mode for FETCH, STORE, SEARCH, COPY, MOVE commands

### IMAP Server
1. Accept TCP connections and send greeting with capabilities
2. Dispatch each client to its own virtual thread via `ImapSession`
3. Process commands line-by-line with state validation before dispatch
4. Transition between connection states as commands execute
5. Support ephemeral port binding (port 0) for testing
6. Graceful shutdown with socket close and executor shutdown

### Mail Store
1. Pluggable storage backend via `MailStore` interface
2. `InMemoryMailStore`: thread-safe, ConcurrentHashMap-based, auto-creates INBOX per user
3. Authenticate users with username/password
4. CRUD operations for mailboxes (create, delete, rename, get, list)
5. Wildcard mailbox listing with `*` (any) and `%` (non-delimiter) patterns
6. Hierarchy delimiter configuration (default `/`)
7. INBOX cannot be deleted or renamed per RFC

### Mailbox Operations
1. Append messages with content, flags, and internal date; assign monotonically increasing UIDs
2. Retrieve messages by UID or 1-based sequence number
3. Store flags with SET, ADD, REMOVE operations and optional .SILENT modifier
4. Copy messages between mailboxes preserving content and flags
5. Move messages atomically (copy + delete from source)
6. Expunge messages marked with `\Deleted` flag
7. Track permanent flags (`\Seen`, `\Answered`, `\Flagged`, `\Deleted`, `\Draft`, `\*`)
8. Maintain UIDVALIDITY per mailbox
9. Report EXISTS, RECENT, UNSEEN counts and first unseen sequence number

### FETCH Command
1. Support all standard data items: FLAGS, INTERNALDATE, RFC822.SIZE, ENVELOPE, BODYSTRUCTURE, BODY, UID
2. Support BODY[section] and BODY.PEEK[section] with HEADER, TEXT, HEADER.FIELDS, HEADER.FIELDS.NOT, MIME part numbers
3. Support partial fetches with `<offset.length>` syntax
4. Expand fetch macros: ALL, FAST, FULL
5. BODY.PEEK does not set `\Seen` flag; BODY[] does (when mailbox is read-write)
6. Format ENVELOPE from message headers (Date, Subject, From, Sender, Reply-To, To, Cc, Bcc, In-Reply-To, Message-ID)
7. Format BODYSTRUCTURE with content type, charset, encoding, size, line count

### SEARCH Command
1. Sealed `SearchCriteria` interface with 20+ record implementations
2. Flag criteria: SEEN, UNSEEN, ANSWERED, UNANSWERED, FLAGGED, UNFLAGGED, DELETED, UNDELETED, DRAFT, UNDRAFT, NEW, OLD, RECENT
3. Address/header criteria: FROM, TO, CC, BCC, SUBJECT, HEADER field, BODY text, TEXT
4. Date criteria: BEFORE, ON, SINCE (internal date), SENTBEFORE, SENTON, SENTSINCE (Date header)
5. Size criteria: LARGER, SMALLER
6. Keyword criteria: KEYWORD, UNKEYWORD
7. Identifier criteria: UID set, sequence set
8. CONDSTORE criteria: MODSEQ
9. Composite criteria: AND (implicit juxtaposition), OR, NOT
10. Return sequence numbers or UIDs depending on UID mode

### SORT and THREAD (RFC 5256)
1. Sort keys: ARRIVAL (internal date), CC, DATE, FROM, SIZE, SUBJECT, TO
2. REVERSE modifier for descending sort order
3. Combined sort criteria with tie-breaking priority
4. Subject base stripping: remove Re:, Fw:, Fwd:, mailing list tags `[...]`
5. THREAD ORDEREDSUBJECT: group by base subject, sort by date within groups
6. THREAD REFERENCES: thread by References and In-Reply-To headers with parent-child tree construction

### IDLE (RFC 2177)
1. Server sends `+ idling` continuation, waits for `DONE`
2. Sessions register for mailbox notifications during IDLE
3. Push untagged responses for EXISTS (new messages), EXPUNGE, FLAG changes
4. Client `IdleManager` runs IDLE/DONE loop on virtual thread with configurable timeout

### CONDSTORE (RFC 7162)
1. Monotonically increasing modification sequence per mailbox
2. Every flag change and message append increments mod-seq and associates with affected message
3. `UNCHANGEDSINCE` precondition for conditional STORE
4. `MODSEQ` search criterion for finding messages changed since a given value
5. Report `HIGHESTMODSEQ` in SELECT/EXAMINE response

### NAMESPACE (RFC 2342)
1. Personal, other users, and shared namespace entries with prefix and delimiter
2. Default configuration: single personal namespace with empty prefix
3. Wire format: `(("" "/")) NIL NIL` for default

### Client API
1. Fluent `ImapClientConfig` builder: host, port, credentials, TLS, connect/read/idle timeouts
2. `ImapConnection`: TCP lifecycle, tag generation, command send/collect, capability tracking
3. `ImapClient`: typed methods for all IMAP operations returning domain objects
4. `FolderView`: selected mailbox metadata (message count, UID validity/next, flags, highest mod-seq, read-only status)
5. `FetchResult`: parse `* N FETCH (...)` into key-value data item map
6. `IdleManager`: virtual-thread-based IDLE loop with notification callback

### Demo Application
1. ImapDemo: start in-memory server, seed INBOX with 3 messages, create Sent/Drafts/Trash folders
2. Client workflow: connect, login, list, select, fetch, search unseen, flag, copy, delete, expunge, logout

## 2026-12-08: enforce_dpdf Phase 13 — core seam (Design A), service branch built, IDLE accommodation (RFC 2177), in-phase adapter rewrite, A/B evaluation, decision D-29 (keep both)

### Context
Standing task: enforce the DP/DF/service paradigm for all protocol
implementations, keeping a direct-socket variant only where the measured
performance/resource advantage is non-negligible (PLAN.md §2). IMAP
arrived like smtp: the protocol core (`ImapClient` / `ImapSession`) was
complete and the socket CLIENT was already bounded (30 s SO_TIMEOUT), but
the socket-coupled core had no transport seam, the server had no serve
seam (a virtual-thread executor) and UNBOUNDED session reads (a silent
client pinned the session thread), and the "service branch" classes were
STUBS (`ImapService`: Mode enum + hidden internal `InMemoryMailStore` +
fake `Consumer<ByteBuffer>` callback; `ImapClientService`: socket client
behind a fake `Consumer<ImapResult>` + a hardcoded INBOX select in
`processInboundData`, no login — covered by 12 stub-level tests). The
`transport/` package carried the known adapter bug shape (ANY `n <= 0` →
-1 after a hardcoded 5 s, no zero-length guard) and the `InMemoryImapTransport`
createPair two-queue shared-queue reordering hazard (D-5). Unlike smtp,
the module had NO in-path TLS in EITHER branch — the socket client's
`useTls` config flag was an unused no-op (no SSL anywhere in the module) —
so the socket field was cleanly removable (Design A, the redis/pg/mysql
shape, vs smtp's Design B).

### Change
- **Core seam (Design A)**: new `SocketImapTransport` wraps the socket for
  the socket branch (`CLIENT_SO_TIMEOUT_MS = 30_000`,
  `SESSION_SO_TIMEOUT_MS = 600_000`); `ImapConnection(ImapTransport,
  config)` is the seam (the socket branch's `connect()` creates the
  `SocketImapTransport`; the service branch passes its
  `PipelineImapTransport` — the greeting is read in the ctor over the
  parked ring); the socket field is REMOVED from `ImapConnection`; new
  `ImapClient(ImapConnection)`. `ImapSession` is stream-based over the
  bounded stream view with a SINGLE-READER architecture — command lines
  AND APPEND literals read on the same `BufferedReader`
  (`ImapCodec.readLiteral(reader, size)`), so no smtp-style `LineReader`
  over-read hazard. `ImapServer.handleConnection(ImapTransport,
  sessionReadWaitMs[, onSessionEnd])` is the branch-neutral serve seam —
  the socket accept loop drops the executor entirely (a dedicated
  `imap-accept` vthread), sessions run on `imap-session-N` vthreads the
  seam spawns, the session registry is keyed by adapter, and `close()`
  ends live sessions.
- **IDLE accommodation (RFC 2177)** — the phase-defining issue: a new
  `ImapTransport.setReadWaitMs(long)` (0 = unbounded) re-arms the silence
  bound at runtime. Server: while idling the bound is raised from the
  600 s session cap to the 29-min force-termination cap
  (`ImapSession.IDLE_FORCE_TERMINATION_MS`, RFC 2177 §3 SHOULD); a
  timeout ends the IDLE exchange GRACEFULLY (`tag OK IDLE terminated` —
  the client re-issues, the session SURVIVES), unlike a non-IDLE timeout
  which ends the session. Client: `IdleManager` saves the bound, sets 0
  for the wait (the 25-min re-issue timer dominates), restores in
  `finally` — which also fixes the latent pre-phase bug (the 30 s SOTE
  killed the IDLE loop silently; the 25-min re-issue was unreachable).
- **In-phase adapter rewrite**: `ImapTransportStreamAdapter` now has the
  pg/mysql/redis bounded-read contract — retry while
  `transport.isOpen()` → `SocketTimeoutException` at the cap, -1 only
  closed-and-drained, 0 for the zero-length sentinel, with the MUTABLE
  cap (`setReadWaitMs`) that powers the IDLE accommodation.
- **Read bounds**: the socket SERVER session read was NEW-bounded (600 s
  — was UNBOUNDED); service client `readTimeout` default 30 s
  (`ImapClientService.DEFAULT_READ_TIMEOUT_MS` = socket-branch parity,
  the tighter budget of the two email modules) and service session
  `sessionReadWait` default 600 s (parity); connect budget 5 s.
- **D-5 fix**: `InMemoryImapTransport.createPair` → four-queue shape (the
  smtp/pg/redis/mysql precedent).
- **Service branch rebuilt**: `ImapService` deleted; `ImapClientService`
  rebuilt to the real channel datapath (greeting + LOGIN in `doConnect`
  when credentials are configured); new `ImapServerService` (mail store
  REQUIRED at build — the stub's hidden store is gone) +
  `ImapServerChannelHandler` (per-client `ClientState`, state from BOTH
  onConnect and the first onRead — D-16) + `ImapClientChannelHandler`
  (public API change, PLAN §9 rule 4). The self-closed-channel teardown
  gap (a LOGOUT self-closes the channel — the manager never dispatches
  `onDisconnect` for an invalid selection key) is fixed with the
  session-end callback threaded `ImapSession` → `handleConnection` → the
  handler's idempotent teardown on `ClientState.active` (the D-28(e)
  smtp shape).
- **Docs**: README (transport-seam overview, service-branch quick start,
  Transport Branches section, the phantom `demo/` row + "Demo
  Application" section removed — no demo package exists on disk),
  AGENTS.md (Transport Branches D-29 + IDLE conventions), ARCHITECTURE
  (transport branches + serve seam), COMPLIANCE (RFC 2177 §3 rows, 370
  tests).
- **Test additions**: `ImapTransportStreamAdapterTest` (6 — bounded
  reads, the re-armable IDLE bound), `ImapClientServiceTest` (10, the
  stale stub test rewritten), `ImapServerServiceTest` (12),
  `ImapServiceBranchE2ETest` (7 — login in the connect handshake,
  SELECT/FETCH round trip with verified data, verified flags, the IDLE
  push path with the accommodation — the E2E waits for the session's
  push-listener registration before notifying, a notify before
  registration is lost —, concurrent sessions, session teardown, bounded
  LOGIN failure, bounded non-listening-server failure), A/B
  `TransportEvaluationTest` (4, tag `transport-eval`). 17 stub-level
  tests removed (the `ImapService` stub suite + the old
  `ImapClientServiceTest`).

### Decision D-29: keep both
The A/B evaluation (`TransportEvaluationTest`, tag `transport-eval`;
2026-12-08; workload = 500 single-message FETCHes per run with verified
data; 5 measured runs + 20 warmup; loopback TCP; identical peer per
direction — client A/B: socket `ImapClient` vs service
`ImapClientService` against the same socket-branch `ImapServer`; server
A/B: socket `ImapServer` vs service `ImapServerService` answering the
same socket-branch `ImapClient`): client A/B — socket 21288.64 vs
service 11018.15 fetches/s (≈1.93× at the median; p50 0.04 vs 0.08 ms;
p99 0.09 vs 0.18 ms); server A/B — socket 24321.38 vs service 16798.79
(≈1.45×; p50 0.04 vs 0.06 ms; p99 0.09 vs 0.11 ms). The socket branch
leads in every run of every metric in both directions, with two
sub-millisecond exceptions inside the noise band (client p99 r1 tied at
0.27 ms; server p99 r5 inverted 0.09 vs 0.08 ms). Resource deltas ≈ 0
(vthreads/os-threads Δ 0 steady — service-client r1 +8 = the manager's
processing-pool spin-up; heap +3.67–4.72 MB socket vs +7.34–11.53 MB
service steady — the pipeline ring + stream-adapter state per channel,
no growth trend = no leak). Why the socket branch wins: the same
synchronous request/response shape as mysql/pg/redis/smtp — the client
parks in a kernel blocking read (zero thread hops) and the server answers
each command on its per-connection virtual thread — while the service
branch pays selector → ring → parked-reader wake per exchange; a FETCH is
a SINGLE round trip, so the fixed per-hop handoff cost is paid once per
exchange — a narrower margin than smtp's D-28 (2.21/2.04×, ≥4-command
send) but the identical shape. Keep-both threshold (>10% sustained in the
socket branch's favor): MET in both directions. Same shape as D-14 (dns),
D-15 (syslog), D-20 (ftp), D-22 (snmp), D-23 (modbus), D-24 (telnet),
D-25 (mysql), D-26 (postgresql), D-27 (redis), D-28 (smtp). The eval
harness is KEPT in the suite — rerunnable evidence. Capability nuance
(documented, not a regression): TLS is a gap in BOTH branches (R-4 — the
socket client's `useTls` flag is an unused no-op; the service-module
`SslByteFilter` TLS data filter is the future adoption path — TLS as a DF
on the byte pipeline, the smtp route).

### Verification
- `email/imap` 370/370 green (31 test files; was 348 / 28 pre-phase:
  348 baseline re-verified through the new seam, +39 layered additions,
  −17 stub tests, +4 new files, −1 stub file)
- `ImapServiceBranchE2ETest` 7/7 over loopback TCP (bounded failures, no
  hang)
- Full `./gradlew test` graph + `mvn install -pl '!benchmarks'` verified

See WIP.md Phase 13, D-29, and the imap measurement table.

---

## 2026-12-16: Zero-length-read assertion budget 100 ms → 1 s (mvn -T 1C load flake, preemptive)

### Background
The same 100 ms wall-clock ceiling in `ImapTransportStreamAdapterTest.zeroLengthReadReturnsZeroImmediately` is load-sensitive: under a full local `mvn -T 1C clean install` the sibling copies measured 149 ms (smtp) and 119 ms (mysql) against the same ceiling. The adapter's zero-length path is a constant return that cannot block — the measurements are JVM load, not adapter behavior.

### Changes
- **`ImapTransportStreamAdapterTest.zeroLengthReadReturnsZeroImmediately`** — ceiling raised 100 ms → 1 s preemptively (still 5x below the 5 s transport attempt a genuine blocking regression would exhibit). Sibling copies: smtp, mysql (the observed failures), redis, postgresql.

### Verification
- `ImapTransportStreamAdapterTest` — 6/6 (full-class run, 2026-12-16).

- REFERENCES: the sibling module entries (2026-12-16) — the same fix in their `*TransportStreamAdapterTest` copies.

## Related Documentation

- [Module README](../README.md) | [Architecture](ARCHITECTURE.md) | [Compliance](COMPLIANCE.md)
- [Root README](../../README.md) | [Root Architecture](../../../doc/ARCHITECTURE.md)

---

---

## Commit: Idle-Drain Reader Opt-In Attempt — Measured Rejection (2026-12-15, opt_2 P1-5)

### Context
opt_2 P1-5 (doc/plans/opt_2): the `ByteTransport.receiveUntilIdle(dst, idleMs, timeout, unit)` SPI quiet-gap read (after the first byte, a quiet gap of `idleMs` ends the read) was measured against the imap stream reader — `ImapTransportStreamAdapter` switched from `receiveWithTimeout(bb, 5, SECONDS)` to `receiveUntilIdle(bb, 1, 5, SECONDS)` at `DEFAULT_IDLE_MS = 1`. The re-armable IDLE read bound (`setReadWaitMs`, 0 = unbounded) was left untouched — the gate paces delivery, never the first-byte wait.

### Outcome — rejected and reverted (the rejection evidence for the module)
- The same code WITHOUT the opt-in: 4/4 eval cells green in the 12:30 full-suite run (socket-server 8,839.06 fetches/s p50 0.10 ms; service-server 4,596.97 fetches/s p50 0.17 ms — D-38 full-suite load regime).
- The 14:28 opt-in run (concurrent-run load regime): socket-client 5 s SOTE at fetch #35; socket-server JUnit 300 s timeout — in-flight rate ≈ 1.67 fetches/s (fetch #302/500) vs the 8,839.06 baseline: the SPI default's continuation `receiveWithTimeout(dst, 1ms)` is ignored by `SocketImapTransport` (kernel read on the fixed 5 s `SO_TIMEOUT`), so the 1 ms gate became a 5 s block per line batch; service-client 5 s SOTE during LOGIN; service-server HUNG 80+ min (kernel queues 0 both directions; server session parked in the ring wait; the client test thread in an interrupt-swallowed read loop — the adapter's 5 s deadline check runs only between `receiveUntilIdle` calls, one call takes up to two 5 s waits, and a delivered-byte return skips the check; JUnit's SameThread timeout interrupt cannot unblock a socket read). The worker was killed; the run is the rejection basis.
- JMH burst pair (opt_2 WIP B-1): park entries per line 2.004 → 2.990 (the "fewer parks" prediction does not hold at microbench level); call re-entry halved (2.0 → 1.0).
- Post-revert quiet-machine confirmation: 4/4 cells green with the baseline reader restored (socket-server 12,244.11 fetches/s p50 0.08 ms; service-server 8,983.52 fetches/s p50 0.11 ms; same-phase Δ vs this run's socket server 0.73×/0.8×/1.2× — the D-29 keep-both regime).

### Change in this commit
None to the adapter — `ImapTransportStreamAdapter` keeps the baseline `receiveWithTimeout(bb, 5, SECONDS)` read and the re-armable IDLE read bound. The facility (SPI default + ring-native `PipelineByteTransport` override + `SslPipelineByteTransport` mirror) lives in the service module (service doc/REQUIREMENTS.md, 2026-12-15 entry), with the idle-gate requirement (a transport's `receiveWithTimeout` must honor the requested slice) documented in the SPI javadoc.

See doc/plans/opt_2/WIP.md (Phase 5, O2-13).

---

**Last Updated**: 2026-12-16

## 2026-12-17: Documentation re-scope (root AGENTS.md "Documentation Scoping")

- `AGENTS.md` — volatile per-commit info removed (test count); the count lives in the `README.md` Tests badge, run history in this document.

## 2026-12-18: docs — code-vs-doc verification sweep

- `AGENTS.md` — the `ImapClient` bullet: the client has no `sort` method (SORT/THREAD is server-side, `SortEngine`); the per-suite counts removed from Testing Practices (scoping convention).

## 2026-12-19: CI 136515663532 family fix — the session-teardown test drives the removal deterministically

- `ImapServiceBranchE2ETest.testSessionDisconnectRemovesClientState` — this module's 30 s teardown latch (comment carried the wrong premise: "the pg E2E observed one under full-suite load at 5 s") was the SAME shape as the pg one that starved both the 30 s scale (run 134701147783, macos: exactly 30.02 s) and the 90 s scale (run 136515663532, macos: 90.09 s) — and this module's E2E suite was the pacing evidence inside the failed window (test STARTED lines ~30 s apart at 17:34:12 / 17:34:43 while the pg latch starved): the awaited FIN round-trip (client close → manager EOF dispatch → handler `onDisconnect` → listener) is 3–4 sequential manager-thread hops riding machine load, and no latch budget outlasts the documented 3-min whole-machine stall — this module passed 136515663532 only because its teardown latch window did not overlap the worst storm window (the pg entry in database/postgresql/doc/REQUIREMENTS.md carries the mechanism + the log evidence). Fix: the test now drives the removal through the handler's public `onDisconnect` on the rig's own accepted channel (`server.clients()` + `server.createChannelHandler()` — existing public seams, no new API, no test-count change); the listener fires on the test thread, the handler's first-caller-wins idempotency (`clients.remove` + the `active` CAS in `teardown` — the LOGOUT self-close path shares it) makes the real background FIN a no-op, and the 30 s latch degrades to a race fallback (the `sessionCount` unlist poll stays a 30 s single-unpark hop).
- Verification: the E2E class clean locally (7/7, 0 failures); concurrent 8-suite load (the six family E2E classes + the full service + upnp suites, 4 workers, `--no-build-cache`) all green; the mutation arm was verified on the telnet sibling (neutralized `onDisconnect` → red in 34 s).

## 2026-12-25: Docs audit — AGENTS.md run-ID removal

- `AGENTS.md` — removed the CI run-ID citations (134701147783, 136515663532 — the two loaded-macos starve datapoints behind the deterministic-teardown decision) from the `ImapServiceBranchE2ETest` L3 E2E entry: the invariants (deterministic `onDisconnect` drive, race-fallback latch, class backstop) are unchanged, and the case history stays in this doc/REQUIREMENTS.md (the entry now points here).

## 2026-12-30: Source-comment audit (task #46) — javadoc history parenthetical trimmed to invariant + pointer

`ImapTransportStreamAdapter`'s javadoc carried the Phase 13 rewrite narrative
("previously mapped ANY non-positive timeout result to -1 after a hardcoded
5 s") inline. The history is already recorded in doc/REQUIREMENTS.md (the
2026-12-08 Phase 13 entry); the javadoc keeps the CONTRACT (a timeout is
never EOF; only a closed-and-drained peer is) plus a pointer. No behavior
change.

## 2026-12-30: doc/specs pin — reference specs pinned locally (task #48)

doc/specs: the module's spec set — RFC 3501-core era RFCs + the extensions it implements (RFC 2177, 2342, 3691, 5256, 5258, 6851, 7162, 7888, 9051) local copies. doc/COMPLIANCE.md: the LITERAL+ row rephrased to name the RFC 7888 feature (non-synchronizing literals). README.md Documentation section + doc/COMPLIANCE.md now reference doc/specs (project-wide doc/specs rule, root AGENTS.md).
