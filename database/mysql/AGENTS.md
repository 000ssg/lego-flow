# database / mysql — Module-Specific Notes

> **Project-wide conventions**: See [root AGENTS.md](../../AGENTS.md) for requirements documentation, architecture practices, git commit rules, coding conventions, testing practices, JDK 25 features, and dual API design.
>
> This file only covers module-specific details not covered by the root guide.

## Module Purpose

The `mysql` module implements the MySQL client/server wire protocol. It provides both a TCP server (with in-memory database) and a client that can connect to any MySQL-compatible server. Built on the `service` module for TCP transport and `blocks` for data processing primitives.

## Key Interfaces

- `MysqlServer` — socket-branch TCP server: own acceptor + virtual thread per session, handshake, authentication, command dispatch
- `MysqlClient` — high-level client (shared core: both branches attach to it) with connect, query, prepared statements, ping, statistics
- `MysqlConnection` — shared connection core: handshake, auth negotiation, packet send/receive over the `MysqlTransport` seam (bounded stream view; the service branch passes a `PipelineMysqlTransport` + configurable read-wait cap)
- `MysqlClientService` — DP/DF/service-branch client: `TcpDataChannel` → `PipelineMysqlTransport` → shared `MysqlConnection`; bounded connect (default 5 s) and read (default 60 s = socket-branch parity)
- `MysqlServerService` — DP/DF/service-branch server: `ServerDataChannel` on the manager, per-client `ClientState` = `PipelineMysqlTransport` + `ClientSession` on a virtual thread (D-16: state from BOTH onConnect and first onRead)
- `MysqlTransport` — byte-level transport SPI (extends the service module's `ByteTransport`); implementations: socket wrapper, `PipelineMysqlTransport` (DataChannel), `InMemoryMysqlTransport` (in-memory pair)
- `MysqlCodec` — wire protocol codec for all command types and HandshakeResponse41
- `MysqlPacket` — packet framing: 4-byte header (3-byte length LE + 1-byte sequence ID) + payload
- `HandshakeV10` — server greeting packet with protocol version, capabilities, auth data
- `AuthPlugin` — pluggable authentication interface (mysql_native_password, caching_sha2_password)
- `QueryExecutor` — clause-based SQL executor: CREATE, INSERT, SELECT (with JOIN, WHERE, GROUP BY, HAVING, ORDER BY, LIMIT), UPDATE, DELETE, SHOW; supports aggregates (COUNT, SUM, AVG, MIN, MAX), INNER/LEFT JOIN, LIKE, IS NULL, IN
- `ResultSetWriter` — text and binary protocol result set encoding/decoding

## Package Breakdown

| Package | Purpose |
|---------|---------|
| `protocol` | Wire protocol primitives: MysqlPacket framing, MysqlCodec command encoding, HandshakeV10, OkPacket, ErrPacket, EofPacket, LengthEncodedInt/String, CapabilityFlags, StatusFlags, ColumnType |
| `server` | Server implementation: MysqlServer (socket-branch listener), ClientSession per-connection handler (shared core), QueryExecutor SQL engine, InMemoryDatabase storage, ResultSetWriter, PreparedStatement, ColumnDefinition, MysqlServerService + MysqlServerChannelHandler (service branch) |
| `client` | Client implementation: MysqlClient high-level API, MysqlConnection (shared core), MysqlStatement text queries, MysqlPreparedStatement binary protocol, MysqlResult accessor, ConnectionAttributes |
| `client.service` | Service-branch client: MysqlClientService + MysqlClientChannelHandler |
| `transport` | Byte-level transport SPI: MysqlTransport, PipelineMysqlTransport, InMemoryMysqlTransport, MysqlTransportStreamAdapter (bounded stream view) |
| `auth` | Authentication plugins: AuthPlugin interface, MysqlNativePassword (SHA1), CachingSha2Password (SHA256), AuthSwitchRequest |
| `common` | Shared types: Charset/collation IDs, MysqlError codes and SQLSTATE mappings |

## MySQL-Specific Coding Conventions

### Transport Branches (D-25: keep both)
- **One core, two byte paths**: `MysqlConnection`/`MysqlClient` (client) and `ClientSession`/`QueryExecutor`/`InMemoryDatabase` (server) are shared; the socket branch feeds them socket-stream bytes, the service branch feeds them manager-driven channel reads. Never duplicate protocol logic per branch.
- **Why both**: the OLTP-polling A/B (`TransportEvaluationTest`, tag `transport-eval`) measured a consistent socket-branch lead in every run of every metric — synchronous request/response with zero thread hops vs selector → ring → parked-reader wake per exchange (the measurements are in doc/ARCHITECTURE.md, Transport Branches). The socket branch stays as the high-rate alternative; the service branch is the unified default.
- **Bounded reads on both branches, same bound**: socket client 60 s SO_TIMEOUT / adapter cap; service client `readTimeout` (default 60 s); socket session 600 s SO_TIMEOUT; service session `sessionReadWait` (default 600 s). A silent peer is not EOF — reads retry until the cap, then fail with `SocketTimeoutException`.
- **The handshake runs in `doConnect` over the parked ring reader**: the greeting read parks the caller while the selector feeds the ring — no dedicated reader thread.
- **Inbound feeds the ring** (`onRead` → `transport.onRead`); the session's stream view parks in `receiveWithTimeout` — the opposite of the codec-fed-directly shape (modbus server handler); the ring IS the consumer here.
- **`MysqlResult` is a cursor**: call `next()` before column access; a second `next()` on an exhausted result returns false (the eval harness's sanity check asserts `rowCount()`, not a re-advance).
- **TLS gap (R-4)**: only the `CLIENT_SSL` capability flag is defined; no TLS handshake in either branch — a documented gap, not a branch difference (xLib record-probe follow-up).

### Packet Framing
- 4-byte header: 3-byte payload length (little-endian) + 1-byte sequence ID
- Maximum payload per packet: 16 MB (2^24 - 1 = 16,777,215 bytes)
- Large payloads split into multiple packets with incrementing sequence IDs
- Exactly-max-size payloads followed by empty terminator packet

### Command Bytes
- COM_QUIT (0x01), COM_INIT_DB (0x02), COM_QUERY (0x03), COM_FIELD_LIST (0x04)
- COM_STATISTICS (0x09), COM_PING (0x0E)
- COM_STMT_PREPARE (0x16), COM_STMT_EXECUTE (0x17), COM_STMT_SEND_LONG_DATA (0x18)
- COM_STMT_CLOSE (0x19), COM_STMT_RESET (0x1A), COM_SET_OPTION (0x1B)
- COM_RESET_CONNECTION (0x1F)

### Authentication Flow
1. Server sends HandshakeV10 (protocol version 10, capabilities, scramble, auth plugin name)
2. Client sends HandshakeResponse41 (capabilities, username, auth response, database, attributes)
3. Server may send AuthSwitchRequest (0xFE) to switch auth plugin
4. Server may send AuthMoreData (0x01) for caching_sha2_password fast auth
5. Final OK or ERR packet

### Auth Plugins
- **mysql_native_password**: SHA1(password) XOR SHA1(scramble + SHA1(SHA1(password)))
- **caching_sha2_password**: SHA256(password) XOR SHA256(SHA256(SHA256(password)) + scramble)

### Result Set Protocol (Text)
1. Column count (length-encoded integer)
2. Column definitions (one packet per column)
3. EOF marker (or skipped with CLIENT_DEPRECATE_EOF)
4. Row data (length-encoded strings, 0xFB for NULL)
5. Final EOF (or OK with CLIENT_DEPRECATE_EOF)

### Result Set Protocol (Binary — Prepared Statements)
1. Column count
2. Column definitions
3. EOF marker
4. Binary rows: 0x00 header + NULL bitmap + typed column values
5. Final EOF

### Capability Negotiation
- Server advertises capabilities in HandshakeV10 (split across lower/upper 16-bit words)
- Client sends desired capabilities in HandshakeResponse41
- Negotiated capabilities = client AND server
- Key flags: CLIENT_PROTOCOL_41, CLIENT_SECURE_CONNECTION, CLIENT_PLUGIN_AUTH, CLIENT_DEPRECATE_EOF, CLIENT_SESSION_TRACK, CLIENT_CONNECT_ATTRS

## Testing Practices

- Protocol unit tests: encode/decode round-trip for MysqlPacket, HandshakeV10, Ok/Err/Eof packets
- Codec tests: all command encode/decode, HandshakeResponse encode/decode round-trip
- Length-encoded integer/string tests: boundary values, NULL markers, multi-byte encodings
- Capability and status flags tests: bitmask operations, toString formatting
- Column type tests: numeric/string/blob/temporal classification, fromCode lookup
- Auth plugin tests: mysql_native_password and caching_sha2_password generate/verify/storedHash
- Stream adapter tests: zero-length sentinel read, silent-peer bounded timeout,
  closed-peer EOF, delayed-data retry (`MysqlTransportStreamAdapterTest`)
- Integration tests (WHERE/JOIN/aggregate/ORDER BY/transactions/prepared
  statements) run an in-process `MysqlServer` over loopback sockets with a
  `MysqlClient` — fast (~5s for the whole module) since the socket transports
  block in the kernel instead of busy-waiting
- Service-branch unit suites: `MysqlClientServiceTest` / `MysqlServerServiceTest` (builder, state, descriptor; bounded-failure covered by the E2E rig)
- L3 E2E: `MysqlServiceBranchE2ETest` — service client ↔ service server over loopback (query, ping/statistics, prepared statements, aggregates, concurrent sessions, session teardown, bounded auth + connect failure); the session-teardown test drives the removal deterministically through the handler's public `onDisconnect` on the rig's accepted channel — the FIN round-trip through the manager is load-coupled (it starved the sibling pg latch at both the 30 s [run 134701147783] and 90 s [run 136515663532] scales on the loaded macos agent), and the handler's first-caller-wins idempotency makes the background FIN a no-op while the 30 s latch stays the race fallback; manager rig torn down with clients BEFORE the rig
- A/B transport evaluation: `TransportEvaluationTest` (tag `transport-eval`) — evidence for D-25, asserts correctness/sanity only, never an A/B ordering
