# database / postgresql — Module-Specific Notes

> **Project-wide conventions**: See [root AGENTS.md](../../AGENTS.md) for requirements documentation, architecture practices, git commit rules, coding conventions, testing practices, JDK 25 features, and dual API design.
>
> This file only covers module-specific details not covered by the root guide.

## Module Purpose

The `postgresql` module implements the PostgreSQL v3 frontend/backend wire protocol. It provides both server and client implementations with an in-memory database for testing, built from scratch without external PostgreSQL driver dependencies.

## Key Interfaces

- `PgServer` — socket-branch wire protocol server: own acceptor + virtual thread per session, delegates to `ClientSession`; the branch-neutral serve seam `handleConnection(PgTransport)` builds the `ClientSession`, tracks it, and spawns its virtual thread
- `PgClient` — high-level client (shared core: both branches attach to it) supporting simple query, extended query (prepared statements), COPY, and LISTEN/NOTIFY
- `PgConnection` — shared client connection core: startup/auth handshake + message I/O over the `PgTransport` seam (bounded stream view; the service branch passes a `PipelinePgTransport` + configurable read-wait cap)
- `PgClientService` — DP/DF/service-branch client: `TcpDataChannel` → `PipelinePgTransport` → shared `PgConnection`; bounded connect (default 5 s) and read (default 60 s = socket-branch parity)
- `PgServerService` — DP/DF/service-branch server: `ServerDataChannel` on the manager, per-client `ClientState` = `PipelinePgTransport` + `ClientSession` on a virtual thread (D-16: state from BOTH onConnect and first onRead)
- `PgTransport` — byte-level transport SPI (extends the service module's `ByteTransport`); implementations: socket wrapper, `PipelinePgTransport` (DataChannel), `InMemoryPgTransport` (in-memory pair)
- `PgCodec` — encoder/decoder for all PostgreSQL v3 wire protocol messages (frontend + backend)
- `PgMessage` — sealed interface hierarchy: `FrontendMessage` (client-to-server) and `BackendMessage` (server-to-client)
- `PgAuthenticator` — pluggable authentication interface with cleartext, MD5, and SCRAM-SHA-256 implementations
- `InMemoryDatabase` — minimal SQL engine for testing (CREATE TABLE, INSERT, SELECT, UPDATE, DELETE, DROP TABLE)
- `QueryExecutor` — executes queries against the in-memory database and produces backend messages
- `NotificationManager` — manages LISTEN/NOTIFY pub/sub channels

## Package Breakdown

| Package | Purpose |
|---------|---------|
| `auth` | Authentication mechanisms: `PgAuthenticator` interface, `CleartextAuth`, `Md5Auth`, `ScramSha256` (RFC 5802) with `ScramUtils` crypto utilities |
| `client` | Client implementation: `PgClient` (shared high-level API), `PgConnection` (shared connection core), `PgStatement` (prepared statements), `PgCopyStream` (COPY IN/OUT), `PgResult` (result accessor — RANDOM-ACCESS row/column) |
| `client.service` | Service-branch client: `PgClientService` + `PgClientChannelHandler` |
| `common` | Shared types: `PgSeverity` (error severity levels), `SqlState` (SQLSTATE error codes) |
| `protocol` | Wire protocol: `PgMessage`/`FrontendMessage`/`BackendMessage` (sealed record hierarchy), `PgCodec` (encode/decode), `PgType` (type OIDs), `TransactionStatus` |
| `server` | Server implementation: `PgServer` (socket-branch acceptor + the branch-neutral `handleConnection(PgTransport)` seam), `ClientSession` (per-client lifecycle, shared), `QueryExecutor`, `InMemoryDatabase` (with aggregates, GROUP BY, HAVING, JOINs), `PreparedStatement`, `Portal`, `ResultSet`, `CopyHandler`, `NotificationManager`, `PgServerService` + `PgServerChannelHandler` (service branch) |
| `transport` | Byte-level transport SPI: `PgTransport`, `PipelinePgTransport` (DataChannel), `InMemoryPgTransport` (in-memory pair), `PgTransportStreamAdapter` (bounded stream view) |

Demo applications (`DemoPostgreSqlAll`, `PostgreSqlDemo`) live in the top-level `demos` module (`ssg.legoflow.database.postgresql.demo`), not in this module.

## PostgreSQL-Specific Coding Conventions

### Transport Branches (D-26: keep both)
- **One core, two byte paths**: `PgConnection`/`PgClient` (client) and `ClientSession`/`QueryExecutor`/`InMemoryDatabase` (server) are shared; the socket branch feeds them socket-stream bytes, the service branch feeds them manager-driven channel reads. Never duplicate protocol logic per branch.
- **Why both**: the OLTP-polling A/B (`TransportEvaluationTest`, tag `transport-eval`) measured a consistent socket-branch lead in every run of every metric — synchronous request/response with zero thread hops vs selector → ring → parked-reader wake per exchange (the measurements are in doc/ARCHITECTURE.md, Transport Branches). The socket branch stays as the high-rate alternative; the service branch is the unified default.
- **Bounded reads on both branches, same bound**: socket client 60 s SO_TIMEOUT / adapter cap; service client `readTimeout` (default 60 s); socket session 600 s SO_TIMEOUT; service session `sessionReadWait` (default 600 s). A silent peer is not EOF — the adapter retries until the cap, then fails with `SocketTimeoutException` (`PgTransportStreamAdapter`); -1 only when the peer is closed and drained.
- **The handshake runs in `doConnect` over the parked ring reader**: the startup read parks the caller while the selector feeds the ring — no dedicated reader thread.
- **Inbound feeds the ring** (`onRead` → `transport.onRead`); the session's stream view parks in `receiveWithTimeout` — the ring IS the consumer here.
- **`PgResult` is random-access**: column/row access without advancing a cursor (unlike `MysqlResult`) — no cursor pitfalls in tests or the eval harness.
- **TLS gap (R-4)**: the protocol speaks the `SSLRequest` message and the server rejects it with 'N'; no TLS handshake in either branch — a documented gap, not a branch difference (xLib record-probe follow-up).

## PostgreSQL Wire Protocol Conventions

### Message Structure
All typed messages consist of:
1. 1-byte type identifier
2. 4-byte length (including self, excluding type byte)
3. Payload bytes

Untyped messages (StartupMessage, SSLRequest, CancelRequest) omit the type byte and start with the 4-byte length.

### Frontend Messages (Client to Server)
- `StartupMessage` (untyped) — initiates connection with protocol version 3.0 (196608) and parameters
- `SSLRequest` (untyped, code 80877103) — requests SSL upgrade
- `CancelRequest` (untyped, code 80877102) — requests query cancellation
- `PasswordMessage` ('p') — cleartext or MD5 password
- `SASLInitialResponse` ('p') — SCRAM-SHA-256 client-first-message
- `SASLResponse` ('p') — SCRAM-SHA-256 client-final-message
- `Query` ('Q') — simple query protocol
- `Parse` ('P'), `Bind` ('B'), `Describe` ('D'), `Execute` ('E'), `Sync` ('S'), `Flush` ('H'), `Close` ('C') — extended query protocol
- `CopyData` ('d'), `CopyDone` ('c'), `CopyFail` ('f') — COPY protocol
- `Terminate` ('X') — connection close

### Backend Messages (Server to Client)
- `AuthenticationOk/CleartextPassword/MD5Password/SASL*` ('R') — authentication
- `ParameterStatus` ('S'), `BackendKeyData` ('K'), `ReadyForQuery` ('Z') — startup
- `RowDescription` ('T'), `DataRow` ('D'), `CommandComplete` ('C'), `EmptyQueryResponse` ('I') — query results
- `ParseComplete` ('1'), `BindComplete` ('2'), `CloseComplete` ('3'), `NoData` ('n'), `ParameterDescription` ('t'), `PortalSuspended` ('s') — extended query
- `CopyInResponse` ('G'), `CopyOutResponse` ('H'), `CopyBothResponse` ('W'), `CopyData` ('d'), `CopyDone` ('c') — COPY
- `NotificationResponse` ('A') — LISTEN/NOTIFY
- `ErrorResponse` ('E'), `NoticeResponse` ('N') — errors/notices with field codes (S, V, C, M, D, H, P)

### Authentication Methods
- **Trust** — no authentication (authenticator = null)
- **Cleartext** — password sent in plain text
- **MD5** — `"md5" + md5(md5(password + username) + salt)`
- **SCRAM-SHA-256** — RFC 5802 four-step handshake: client-first -> server-first -> client-final -> server-final

### Transaction Status Indicators
- `I` — idle (not in a transaction)
- `T` — in a transaction block
- `E` — in a failed transaction block

## Testing Practices

- Unit tests for codec: encode -> decode round-trip for all message types
- Authentication tests: cleartext, MD5, SCRAM-SHA-256 handshakes
- Server integration tests: simple query, extended query, COPY, LISTEN/NOTIFY
- In-memory database tests: CREATE TABLE, INSERT, SELECT, UPDATE, DELETE, WHERE, ORDER BY, LIMIT, aggregates, GROUP BY, HAVING, INNER JOIN, LEFT JOIN
- Stream adapter tests: zero-length sentinel read, silent-peer bounded timeout (SOTE at the cap), closed-peer EOF, delayed-data retry (`PgTransportStreamAdapterTest`)
- Service-branch unit suites: `PgClientServiceTest` / `PgServerServiceTest` (builder, state, descriptor; bounded-failure covered by the E2E rig)
- L3 E2E: `PgServiceBranchE2ETest` — service client ↔ service server over loopback (query round trip, execute + command tag, prepared statements, aggregates, parameter statuses, concurrent sessions, session teardown, bounded connect failure); the in-memory engine needs a FROM clause (bare `SELECT 1` returns 0 rows) — seed a table for row-returning assertions; manager rig torn down with clients BEFORE the rig. **Load-tolerance budgets (D-38/D-39)**: the E2E clients run the 30 s read scale and a 90 s connect latch because the startup exchange runs INSIDE `doConnect` (the latch must outlast the contained 30 s reads); the session-teardown test drives the removal DETERMINISTICALLY — the handler's public `onDisconnect` on the rig's own accepted channel (the listener fires on the test thread; the first-caller-wins idempotency makes the real background FIN a no-op; the latch is a race fallback, 90 s here): the FIN round-trip chain (client close → manager EOF dispatch → `onDisconnect`) is 3–4 sequential manager-thread hops riding machine load and starved BOTH the 30 s scale (30.02 s) and the 90 s scale (90.09 s) on the loaded macos agent (case history: `doc/REQUIREMENTS.md`) — no budget outlasts the documented 3-min whole-machine stall; the class backstop is 180 s (the test's 30 s setup poll + 90 s latch + 30 s unlist poll sum); the 500 ms negative-test budget is the fail-fast contract and stays fast
- A/B transport evaluation: `TransportEvaluationTest` (tag `transport-eval`) — evidence for D-26, asserts correctness/sanity only, never an A/B ordering
- All tests use loopback transport (no external PostgreSQL required)
