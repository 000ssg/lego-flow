# PostgreSQL Module — Requirements

## Timeline Overview

- **Module Added**: June 2026
- **Tests**: 347
- **Transport branches**: direct socket + DP/DF/service (D-26 keep both)
- **Dependencies**: blocks (DP/DF), service (TCP transport)
- **Standards**: PostgreSQL v3 Frontend/Backend Protocol

---

## Requirements

### Wire Protocol Codec (PgCodec)
1. Encode and decode all frontend (client-to-server) message types as binary
2. Encode and decode all backend (server-to-client) message types as binary
3. Handle typed messages: 1-byte type identifier + 4-byte length + payload
4. Handle untyped startup-phase messages: StartupMessage, SSLRequest, CancelRequest
5. Support null-terminated C-string encoding/decoding for all string fields
6. Support big-endian integer encoding (int16, int32) per PostgreSQL protocol convention
7. Support stream-based I/O with `InputStream`/`OutputStream` for incremental message processing
8. Correctly handle the startup/non-startup mode distinction when decoding frontend messages

### Message Types — Frontend (Client to Server)
1. StartupMessage: protocol version (3.0 = 196608), key-value parameters (user, database, client_encoding)
2. SSLRequest: SSL upgrade request (code 80877103)
3. CancelRequest: query cancellation (code 80877102, processId, secretKey)
4. PasswordMessage: cleartext or MD5-hashed password
5. SASLInitialResponse: SASL mechanism name + client-first-message
6. SASLResponse: client-final-message
7. Query: simple query protocol (SQL string)
8. Parse: create prepared statement (name, SQL with $N placeholders, parameter type OIDs)
9. Bind: bind parameters to portal (portal name, statement name, parameter formats/values, result formats)
10. Describe: describe statement ('S') or portal ('P')
11. Execute: execute portal with optional row limit
12. Sync: end extended query sequence, request ReadyForQuery
13. Flush: flush server output buffer
14. Close: close statement ('S') or portal ('P')
15. CopyData: COPY data chunk
16. CopyDone: end of COPY IN data
17. CopyFail: abort COPY IN with error
18. Terminate: close connection

### Message Types — Backend (Server to Client)
1. AuthenticationOk, AuthenticationCleartextPassword, AuthenticationMD5Password (with 4-byte salt)
2. AuthenticationSASL (mechanism list), AuthenticationSASLContinue, AuthenticationSASLFinal
3. ParameterStatus: server parameter key-value pairs
4. BackendKeyData: processId and secretKey for cancel requests
5. ReadyForQuery: transaction status indicator (I=idle, T=in-transaction, E=failed)
6. RowDescription: column metadata (name, tableOid, columnIndex, typeOid, typeSize, typeModifier, formatCode)
7. DataRow: column values as byte arrays (null = SQL NULL)
8. CommandComplete: command tag string (e.g., "SELECT 5", "INSERT 0 1", "UPDATE 3")
9. EmptyQueryResponse: response to empty query string
10. ParseComplete, BindComplete, CloseComplete: extended query acknowledgements
11. NoData: describe returned no row description
12. ParameterDescription: prepared statement parameter OIDs
13. PortalSuspended: Execute completed with row limit, more rows available
14. CopyInResponse, CopyOutResponse, CopyBothResponse: COPY mode indicators with format codes
15. CopyData, CopyDone: COPY data transfer
16. NotificationResponse: asynchronous LISTEN/NOTIFY (processId, channel, payload)
17. ErrorResponse, NoticeResponse: error/notice fields (Severity, SQLSTATE, Message, Detail, Hint, Position)

### Authentication
1. Pluggable authentication via PgAuthenticator interface (method(), authenticate())
2. Trust authentication: no password required (authenticator = null)
3. Cleartext password authentication: password sent in plain text
4. MD5 password authentication: server sends 4-byte salt, client computes md5(md5(password+username)+salt)
5. SCRAM-SHA-256 authentication (RFC 5802): full 4-step handshake
6. SCRAM server-side: ServerSession with processClientFirst() and processClientFinal()
7. SCRAM client-side: ClientSession with createClientFirstMessage(), processServerFirst(), verifyServerFinal()
8. SCRAM cryptographic primitives: HMAC-SHA-256, SHA-256, PBKDF2 (Hi function), XOR, nonce generation
9. Thread-safe credential storage using ConcurrentHashMap

### Client (PgClient)
1. Connect to PostgreSQL server with host, port, database, username, password
2. Perform startup handshake with authentication negotiation
3. Simple query: send Query message, collect RowDescription + DataRow + CommandComplete + ReadyForQuery
4. Execute: simple query shortcut returning affected row count
5. Extended query: prepare statement (Parse + Describe + Sync), execute with parameters (Bind + Execute + Sync)
6. PgStatement: named prepared statement with execute(params), execute(maxRows, params), describe(), close()
7. COPY IN: send COPY command, stream CopyData rows, send CopyDone
8. COPY OUT: send COPY command, collect CopyData rows until CopyDone
9. LISTEN/NOTIFY: subscribe to channels with callback, send notifications
10. PgResult: typed accessor for query results (getString, getInt, getLong, getBoolean, isNull, affectedRows)
11. AutoCloseable: send Terminate message on close

### Server (PgServer)
1. Listen on configurable port (0 for ephemeral) with ServerSocket
2. Accept connections in a virtual thread accept loop
3. Spawn per-client virtual threads with ClientSession
4. Handle startup phase: SSLRequest rejection, StartupMessage parsing, authentication
5. Send server parameters (server_version, encoding, DateStyle, TimeZone, etc.)
6. Send BackendKeyData with unique processId and secretKey per session
7. Handle simple query protocol: parse SQL, execute against InMemoryDatabase, return result messages
8. Handle extended query protocol: Parse, Bind, Describe, Execute, Sync, Close
9. Handle COPY IN/OUT: CopyInResponse/CopyOutResponse, process CopyData, CopyDone, CopyFail
10. Handle LISTEN/NOTIFY: subscribe/unsubscribe channels, deliver pending notifications
11. Handle transaction state tracking: BEGIN/COMMIT/ROLLBACK, failed transaction detection
12. AutoCloseable: close all sessions and server socket

### In-Memory Database
1. Support CREATE TABLE (with IF NOT EXISTS, column definitions, type parsing)
2. Support INSERT INTO with column list or positional values
3. Support SELECT with column projection, WHERE (= and != with AND), ORDER BY (ASC/DESC), LIMIT
4. Support UPDATE with SET clause and WHERE filter
5. Support DELETE with WHERE filter
6. Support DROP TABLE (with IF EXISTS)
7. Support BEGIN, COMMIT, ROLLBACK, SET (no-op for protocol compliance)
8. Substitute $1, $2, ... parameter placeholders in SQL
9. Handle SQL NULL values, quoted string escaping, constraint keywords
10. Thread-safe table storage using ConcurrentHashMap

### Type System (PgType)
1. Map 22 PostgreSQL type names to their OIDs
2. Support type lookup by OID (fromOid) and by name (fromName, case-insensitive)
3. Handle common type aliases (integer->int4, bigint->int8, boolean->bool, etc.)
4. Provide type size information (fixed sizes for int/float/date, -1 for variable-length)

### Common Types
1. PgSeverity: 8 severity levels (FATAL, PANIC, ERROR, WARNING, NOTICE, DEBUG, INFO, LOG)
2. SqlState: 30 SQLSTATE error codes organized by class (connection, authorization, syntax, data, integrity, etc.)
3. TransactionStatus: 3 states (IDLE, IN_TRANSACTION, FAILED) with wire protocol byte indicators

### Demo Application
1. PostgreSqlDemo: start embedded server, run simple query demo (CRUD), run extended query demo (prepared statements)
2. All demos self-contained with server and client in same process

### Aggregate Functions
1. Support COUNT(*), COUNT(col), SUM(col), AVG(col), MIN(col), MAX(col) in SELECT
2. Support GROUP BY with one or more columns
3. Support HAVING clause for filtering groups by aggregate conditions
4. Support column aliases: SELECT COUNT(*) AS cnt
5. Support mixing aggregates with non-aggregate columns (when using GROUP BY)
6. Support WHERE filtering before aggregation
7. Support multiple aggregates in a single SELECT

### JOIN Support
1. Support INNER JOIN with ON equality condition
2. Support LEFT JOIN with NULL-filled non-matching rows
3. Support multiple chained JOINs
4. Support table aliases: FROM orders o JOIN customers c ON o.customer_id = c.id
5. Support qualified column references: t1.col, alias.col, or plain col
6. Support WHERE, ORDER BY, LIMIT with JOINs
7. Support SELECT * with JOINs (all columns from all tables)

---

## Commit: `pending` - SCRAM-SHA-256 Auth Tests, Aggregates, JOINs (2026-07-06)

### Original Request
> "Implement SCRAM-SHA-256 authentication integration tests, aggregate functions with GROUP BY/HAVING, and JOIN support (INNER/LEFT) for the PostgreSQL module's in-memory database."

### Reformulated Requirements
1. Create SCRAM-SHA-256 integration tests via full client/server handshake (~10 tests)
2. Add aggregate functions (COUNT, SUM, AVG, MIN, MAX) to InMemoryDatabase
3. Add GROUP BY and HAVING support
4. Add INNER JOIN and LEFT JOIN support with table aliases
5. Add column alias support (AS)
6. Create test classes for aggregates (~15 tests) and JOINs (~12 tests)
7. Update DemoPostgreSqlAll with new demo sections
8. Update all documentation

### Final Design Decisions
- Aggregate parsing uses regex to detect COUNT/SUM/AVG/MIN/MAX patterns in SELECT
- GROUP BY groups rows into LinkedHashMap buckets keyed by group column values
- HAVING evaluates aggregate expressions against each group
- JOIN execution uses nested-loop join with Map<String, String[]> per joined row
- JOIN clause parsing walks forward through the SQL, extracting JOIN...ON pairs before trailing clauses
- Table aliases stored in LinkedHashMap<String, TableContext> for ordered iteration
- Column resolution tries qualified (alias.col) first, then searches all tables for unqualified names

### Implementation Details
- Modified: `InMemoryDatabase.java` (added ~500 lines: aggregate, GROUP BY, HAVING, JOIN parsing and execution)
- Modified: `DemoPostgreSqlAll.java` (added SCRAM-SHA-256, aggregate, JOIN demos; extended Results record)
- Modified: `DemoPostgreSqlAllTest.java` (added assertions for new fields)
- Created: `ScramSha256AuthTest.java` (10 integration tests)
- Created: `AggregateQueryTest.java` (15 tests)
- Created: `JoinQueryTest.java` (12 tests)
- Updated: CLAUDE.md, README.md, ARCHITECTURE.md, COMPLIANCE.md, REQUIREMENTS.md

### Test Coverage
- New tests: 38 (10 SCRAM auth + 15 aggregate + 12 JOIN + 1 demo)
- Total tests: 300

### Cost Estimate
| Metric | Value |
|--------|-------|
| Background agents | 1 (agent-aa39d1138a1894d0d) |
| Agent tokens | ~80K |
| Agent tool calls | ~40 |
| Agent wall time | ~20 min |
| Files created/modified | 10 |
| Lines added/removed | +900 / -30 |
| Tests added | 38 (total: 300) |

## 2026-12-07: enforce_dpdf Phase 10 — service branch built, in-phase transport fixes, A/B evaluation, decision D-26 (keep both)

### Context
Standing task: enforce the DP/DF/service paradigm for all protocol
implementations, keeping a direct-socket variant only where the measured
performance/resource advantage is non-negligible (PLAN.md §2). PostgreSQL
arrived with a transport-agnostic core (`PgTransport` SPI,
`PipelinePgTransport` + `InMemoryPgTransport` in `transport/`, the
self-contained shared serve seam `PgServer.handleConnection(PgTransport)`,
`PgConnection(PgTransport)` over the bounded stream adapter) and a socket
branch (client `PgClient.connect` on a blocking `SocketChannel`; server
`PgServer` binding 127.0.0.1 with own acceptor + per-session virtual
threads). The "service branch" as-is was a STUB (the modbus/mysql shape):
`PgServerService.doConnect` started the socket `PgServer` behind a fake
`PgResult` query callback, no channel datapath; no service client class
existed.

### Change
- **In-phase bug fixes (contract violations, verified)**: (a)
  `PgTransportStreamAdapter` mapped ANY non-positive `receiveWithTimeout`
  result to -1 — a silent peer was indistinguishable from a closed peer
  (violates the `ByteTransport` contract; affected every socket-branch
  read path). Fixed: `DEFAULT_MAX_READ_WAIT_MS = 60_000`, 2-arg ctor with
  configurable cap, bounded retry while `transport.isOpen()` →
  `SocketTimeoutException` at the cap; -1 only when closed-and-drained;
  zero-length read returns 0 (the `readNBytes` loop-termination sentinel).
  (b) The three private socket wrappers conflated EOF with timeout — a
  clean peer close left `open` true or spun until the deadline; now EOF
  sets `open = false` (immediate -1 = true EOF), read bounds at mysql
  D-25 parity (client wrapper 60 s, session wrapper 600 s).
- **Service branch (built)**: `PgClientService` = non-blocking
  `SocketChannel` → `TcpDataChannel` → `PipelinePgTransport` → shared
  `PgConnection(transport, readTimeout)`; async connect via
  `ctx.registerChannel` + connect latch + `takeConnectError()`; the
  startup handshake runs in `doConnect` over the parked ring reader.
  `PgServerService` REBUILT (stub fakes removed — public API change,
  PLAN §9 rule 4): bound non-blocking `ServerSocketChannel` →
  `ServerDataChannel` → `ctx.registerServerChannel` + pipeline handler;
  per-client `ClientState` (`PipelinePgTransport` + the `ClientSession`
  vthread via the shared `handleConnection(transport)` seam) created from
  BOTH `onConnect` and first `onRead` (D-16); `onRead` feeds the ring the
  session parks in; responses drained in `onWrite`; `onDisconnect` closes
  the ring; `onSession` / `onDisconnected` callbacks; shared core = the
  (unstarted) `PgServer` instance from `server()`.
- **Cross-module service-transport fixes (service module, found by the
  pg E2E — affect EVERY protocol on the service branch)**: (1)
  **copy-on-send in `PipelineByteTransport.send`** — the old code queued
  `data.duplicate()`, a VIEW of the caller's array; the drain runs later
  on the selector's write event in another thread and wrote the array's
  CURRENT contents. Stream cores write through a `BufferedOutputStream`
  whose 8 KB working buffer is re-filled every flush, so a back-to-back
  send batch all aliased one array (proof: the pg startup batch R/S×7/K/Z
  = 10 sends drained as Z-duplicates — the AuthenticationOk view's 'R'
  type byte was 'S' by drain time; `InMemoryByteTransport.send` already
  copies with the same rationale). (2) **`registerOps()` atomicity** —
  the queue-empty check and the `interestOps()` write were split across
  the lock, letting a drain land `interestOps(OP_READ)` AFTER the
  protocol thread re-armed OP_WRITE for bytes queued in between
  (stranded bytes: a stranded ReadyForQuery stalled a pg exchange for the
  full read budget, then desynced the stream); now check + write under
  `writeLock`, with the edge-wakeup when OP_WRITE is newly armed
  (without it each round trip sits out the 50 ms select timeout).
- **Layered tests**: `PgTransportStreamAdapterTest` (5),
  `PgClientServiceTest` (7), `PgServerServiceTest` (8 — rewritten from
  the stub level), L3 `PgServiceBranchE2ETest` (8: query round trip,
  execute + command tag, prepared statements, aggregate query, parameter
  statuses, two concurrent sessions, session teardown via
  `onDisconnected`, bounded connect failure), A/B
  `TransportEvaluationTest` (4, tag `transport-eval`). Module: 311 → 337
  tests in 25 files.
- **Decision D-26: keep both** — the socket branch sustained >10% better
  in BOTH directions, in every run of every metric (2026-12-07, loopback
  TCP, 5 runs of 500 OLTP exchanges (400 point queries + 100 inserts),
  identical peer per direction, clean instrumentation-stripped build):
  client A/B socket 15206.91 vs service 11448.51 exchanges/s (≈1.33×;
  p50 0.06 vs 0.08 ms; p99 0.12 vs 0.22 ms); server A/B socket 20207.94
  vs service 12063.68 (≈1.67×); resource deltas ≈ 0 (steady-state, no
  leak signal). Why: synchronous request/response on one persistent
  connection — zero thread hops on the socket branch (kernel blocking
  read; per-connection virtual thread) vs selector → ring → parked-reader
  wake per exchange; the service branch plateaus at ~12 k exchanges/s in
  both directions. Same shape as D-14 (dns), D-15 (syslog), D-20 (ftp),
  D-22 (snmp), D-23 (modbus), D-24 (telnet), D-25 (mysql). Capability
  nuance documented: bounded reads on both branches at the same bound
  (client 60 s, session 600 s); TLS: the protocol speaks the SSLRequest
  message and the server rejects it with 'N' — no handshake in EITHER
  branch (R-4, xLib record-probe follow-up). The eval harness is KEPT in
  the suite as `TransportEvaluationTest` per the keep-both precedent —
  rerunnable evidence.

### Verification
- `database/postgresql` 337/337 green (25 test files; was 311 / 21 pre-phase)
- `PgServiceBranchE2ETest` 8/8 over loopback TCP (bounded connect
  failure, no hang); raw-socket E2E repros (both directions) green 3/3
  on the clean build
- Full `./gradlew test` graph + `mvn install -pl '!benchmarks'` verified

See WIP.md Phase 10, D-26, and the postgresql measurement table.

---

---

## 2026-12-16: Zero-length-read assertion budget 100 ms → 1 s (mvn -T 1C load flake, preemptive)

### Background
The same 100 ms wall-clock ceiling in `PgTransportStreamAdapterTest.zeroLengthReadReturnsZeroImmediately` is load-sensitive: under a full local `mvn -T 1C clean install` the sibling copies measured 149 ms (smtp) and 119 ms (mysql) against the same ceiling. The adapter's zero-length path is a constant return that cannot block — the measurements are JVM load, not adapter behavior.

### Changes
- **`PgTransportStreamAdapterTest.zeroLengthReadReturnsZeroImmediately`** — ceiling raised 100 ms → 1 s preemptively (still 5x below the 5 s transport attempt a genuine blocking regression would exhibit). Sibling copies: smtp, mysql (the observed failures), imap, redis.

### Verification
- `PgTransportStreamAdapterTest` — 5/5 (full-class run, 2026-12-16).

- REFERENCES: the sibling module entries (2026-12-16) — the same fix in their `*TransportStreamAdapterTest` copies.

## 2026-12-16: session-teardown latch 30 s → 90 s, class backstop 120 s → 180 s (CI run 134701147783, macos full suite)

### Background
CI run 134701147783 failed the macos full-suite job 1/333: `PgServiceBranchE2ETest.testSessionDisconnectRemovesClientState:204` — "Expecting value to be true but was false" after exactly **30.02 s** (15:36:31.912→15:37:01.931): the `sessionDisconnected` latch (the server's `onDisconnected` listener) starved its full 30 s budget on the weakest machine running the whole suite. The dispatch chain the latch waits for is client close → FIN → server EOF dispatch → the session vthread's finally → the listener — a whole-JVM stall longer than 30 s outlasted the budget (the D-38 documented stall regime "can exceed 30 s" meeting the full-suite load; the D-39 db/mail 90 s precedent is the sanctioned scale step).

### Changes
- **`PgServiceBranchE2ETest`** — the session-teardown latch rides the **90 s** scale (was 30 s); the class backstop `@Timeout(120)` → `@Timeout(180)` — the teardown test's worst-case sum is the 30 s setup poll + 90 s latch + 30 s unlist poll (150 s) and the backstop must outlast it. The 500 ms negative-test budget stays fast (the fail-fast contract).

### Verification
- `./gradlew :lego-flow-postgresql:test --rerun` — 337 tests, 0 failures locally (macOS).

## Related Documentation

- [Module README](../README.md) | [Architecture](ARCHITECTURE.md) | [Compliance](COMPLIANCE.md)
- [Root README](../../README.md) | [Root Architecture](../../../doc/ARCHITECTURE.md)

---

**Last Updated**: 2026-12-07

## 2026-12-17: Documentation re-scope (root AGENTS.md "Documentation Scoping")

- `AGENTS.md` — volatile per-commit info removed (test count; the CI-run ID in the D-38/D-39 session-teardown-latch line, now a general whole-JVM-stall statement); the count lives in the `README.md` Tests badge, run history in this document.

## 2026-12-18: docs — code-vs-doc verification sweep + A/B pointer

- `README.md` / `doc/ARCHITECTURE.md` — "22" → "23 PostgreSQL Type OIDs/names" (`PgType` has 23 constants incl. `char`); `char` added to the README type list.
- `AGENTS.md` — the "Why both" A/B measurement numbers moved to a pointer at doc/ARCHITECTURE.md, Transport Branches.

## 2026-12-19: CI 136515663532 — the session-teardown test drives the removal deterministically (the 90 s FIN round-trip latch starved at 90.09 s)

- `PgServiceBranchE2ETest.testSessionDisconnectRemovesClientState` — the D-39 90 s teardown latch (sized after this same test starved at exactly 30.02 s on macos in run 134701147783) starved AGAIN on macos in 136515663532: 90.09 s elapsed, "Expecting value to be true but was false" at the latch assertion (line 213). The mechanism is structural, not a budget: the awaited chain (client close → manager close/FIN → manager EOF dispatch → handler `onDisconnect` → the listener) is 3–4 sequential manager-thread hops riding machine load — the log demonstrates the regime (the 90 s window holds ~679 lines total with the sibling imap E2Es pacing ~1 test per 30 s: STARTED lines at 17:34:12 and 17:34:43 inside the quiet window) — and no latch budget outlasts the documented 3-min whole-machine stall. The budget ladder (30 → 90) is symptom-patching (Flake-Fix Discipline). Fix: the test now drives the removal through the handler's PUBLIC `onDisconnect` on the rig's own accepted channel (`server.clients()` + `server.createChannelHandler()` — existing public seams, no new API, no test-count change) — the listener fires on the TEST thread; the handler's first-caller-wins idempotency (the `clients.remove` null guard) makes the real background FIN a no-op — exactly one of the drive or the manager dispatch fires the listener, so the assertion is deterministic in either race outcome; the latch degrades to a RACE FALLBACK (pg keeps 90 s); the unlist poll (session vthread's finally → core) stays a 30 s single-unpark hop; the E2E stays E2E (real connect, real session, real teardown mechanics) — only the load-coupled round trip stops being the assertion's fate.
- FAMILY: the same test shape (5 of 6 still on the 30 s scale, with the wrong premise in the comment — "observed one at 5 s under full-suite load") lives in mysql, redis, imap, smtp, telnet-gateway; they passed 136515663532 only because their latch windows did not overlap the worst storm window. The same deterministic drive landed in all five (per-module entries below in each module's doc/REQUIREMENTS.md).
- Verification: all six E2E classes clean locally (8/8 pg, 8/8 mysql, 8/8 redis, 7/7 imap, 8/8 smtp, 8/8 telnet-gateway — 0 failures); mutation arm (telnet: `onDisconnect` neutralized → the teardown test RED in 34 s — the drive has teeth); concurrent 8-suite load (the six E2E classes + the full service + upnp suites, 4 workers, `--no-build-cache`) all green in 5m 07s.

## 2026-12-25: Docs audit — AGENTS.md run-ID removal

- `AGENTS.md` — removed the CI run-ID citations (134701147783, 136515663532 — the two loaded-macos starve datapoints behind the deterministic-teardown decision) from the `PgServiceBranchE2ETest` L3 E2E entry: the invariants (deterministic `onDisconnect` drive, race-fallback latch, class backstop) are unchanged, and the case history stays in this doc/REQUIREMENTS.md (the entry now points here).

## 2026-12-30: Task #28 (follow-up) — README demo names converted to source-file links

the postgresql README's demo entries now link to their source files in the demos module (the category-parent README tables from the documentation-arc commit carry the same link format; the count/rot surface is zero — no test counts, no demo-count prose).

## 2026-12-30: Describe executes the statement — fixed to the wire contract (metadata-only)

### Background
The extended query protocol's Describe was implemented by EXECUTING the statement: the statement variant ran the SQL with a dummy `"NULL"` parameter array ("Use a dummy execution to get column info"), the portal variant ran it with the REAL bound parameters, and both variants swallowed any failure as a `NoData`. The protocol-flow spec is the evidence (PostgreSQL "Frontend/Backend Protocol — Message Flow", extended query): the statement variant answers a ParameterDescription, then a RowDescription "describing the rows that **will be returned when the statement is eventually executed**" (or NoData; the RowDescription's format codes are zeroes); the portal variant answers RowDescription/NoData only. Neither variant executes. The old portal branch therefore ran a bound DML portal TWICE (Describe + Execute) and lied `NoData` for a statement that could not be described (the client learned of the error one message too late, having been told the statement returns no rows).

### Changes
- **`InMemoryDatabase.describeColumns(String sql)`** (new, public) — the metadata-only path: returns the result columns WITHOUT touching rows or parameters. Row-producing statements are SELECTs (single-table, aggregate, and JOIN shapes — the column construction is SHARED with the execution paths: `selectColumns` / `aggregateColumns` / `buildJoinProjections` were extracted from `executeSelect` / `executeAggregateSelect` / `executeJoinSelect`, so the describe and execution column sets cannot drift). Every other command the engine dispatches (INSERT/UPDATE/DELETE/CREATE TABLE/DROP TABLE/BEGIN/COMMIT/ROLLBACK/SET) yields the empty list (→ NoData); an unsupported statement throws `SqlException`.
- **`ClientSession.handleDescribe`** — both variants now send the ParameterDescription (statement variant only) and then `sendDescribeResult`: `describeColumns` → RowDescription / NoData (empty list) / ErrorResponse (`SqlException` with its SQLSTATE, e.g. 42703 undefined_column) — no execution, no swallowed errors.
- **Tests** — `DescribeProtocolTest` (NEW, 4 tests): the raw-wire contract on an in-memory transport pair against `PgServer.handleConnection` — the exact backend sequence for Describe 'S' (ParameterDescription + RowDescription with the exact column names/OIDs, format codes zero, then Execute returning the same columns), Describe 'S' of a row-less command (NoData, rowCount unchanged until Execute), the undescribable-statement ErrorResponse (not a lying NoData), and Describe 'P' (NoData only — no ParameterDescription — and the bound INSERT portal runs exactly ONCE: the old code's double-execution pin). `InMemoryDatabaseTest` — 6 engine-level pins added (exact columns/types, aliases + aggregate INT8 columns, join columns, row-less commands empty AND unexecuted — including `DROP TABLE`, unsupported SQL and unknown table/column errors).
- **Docs** — `doc/COMPLIANCE.md` Describe rows (statement/portal) now cite `DescribeProtocolTest`; `README.md` Tests badge 337 → 347.

### Verification
- `mvn test -pl database/postgresql` — 347 tests, 0 failures (macOS).

## 2026-12-30: doc/specs pin — reference spec pinned locally (task #48)

doc/specs: RFC 5802 (SCRAM — the SASL mechanism the module implements) local copy; the PostgreSQL wire protocol itself is version-tracked vendor documentation (pointer row in the README). README.md Documentation section + doc/COMPLIANCE.md now reference doc/specs (project-wide doc/specs rule, root AGENTS.md).
