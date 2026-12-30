# database / redis — Module-Specific Notes

> **Project-wide conventions**: See [root AGENTS.md](../../AGENTS.md) for requirements documentation, architecture practices, git commit rules, coding conventions, testing practices, JDK 25 features, and dual API design.
>
> This file only covers module-specific details not covered by the root guide.

## Module Purpose

The `redis` module implements the Redis RESP2/RESP3 wire protocol. It provides a complete Redis-compatible server (in-memory key-value store with virtual threads) and client library, built on the `service` module for TCP transport and `blocks` for data processing primitives.

## Key Interfaces

- `RedisServer` — socket-branch wire protocol server: own acceptor + virtual thread per session, delegates to the branch-neutral serve seam `handleConnection(RedisTransport[, sessionReadWaitMs])` (builds the `ClientConnection`, tracks it, spawns the session's virtual thread); shared core = 16 databases + command registry + pub/sub, exposed from build time (the service branch reuses it unstarted)
- `RedisClient` — the shared client core both branches attach to: convenience methods (SET/GET/DEL/PING), pipelining, pub/sub; all I/O through the `RedisTransport` seam via the bounded stream view (`RedisClient(transport[, maxReadWaitMs])`; the socket branch's `connect()` wraps a `SocketRedisTransport`)
- `RedisClientService` — DP/DF/service-branch client: `TcpDataChannel` → `PipelineRedisTransport` → shared `RedisClient`; bounded connect (default 5 s) and read (default 60 s = socket-branch parity); optional AUTH in `doConnect`
- `RedisServerService` — DP/DF/service-branch server: `ServerDataChannel` on the manager (no self-owned acceptor), per-client `ClientState` = `PipelineRedisTransport` + the session the seam spawns on a virtual thread (D-16: state from BOTH onConnect and first onRead); `sessionReadWait` (default 600 s = socket-branch session parity)
- `RedisTransport` — byte-level transport SPI (extends the service module's `ByteTransport`); implementations: `SocketRedisTransport` (socket branch), `PipelineRedisTransport` (DataChannel), `InMemoryRedisTransport` (in-memory pair); `RedisTransportStreamAdapter` is the bounded stream view
- `RespCodec` — RESP2/RESP3 encoder for all 15 wire types
- `RespParser` — streaming RESP parser from InputStream, handles partial reads
- `RespType` — sealed interface with 15 record types (SimpleString, Error, Integer, BulkString, Array, Null, RespDouble, RespBoolean, BigNumber, BlobError, VerbatimString, RespMap, RespSet, Attribute, Push)
- `CommandRegistry` — maps command names to `CommandHandler` implementations
- `Database` — in-memory key-value store with TTL expiration (lazy + active)
- `ClusterClient` — cluster-aware client with MOVED/ASK redirect handling

## Package Breakdown

| Package | Purpose |
|---------|---------|
| `protocol` | RESP wire protocol: `RespType` (sealed interface, 15 record types), `RespCodec` (encoder), `RespParser` (streaming decoder), `RespVersion` (RESP2/RESP3), `RespParseException` |
| `command` | Command framework: `RedisCommand` enum (arity + flags), `CommandArgs` (parsed arguments), `CommandHandler` (functional interface), `CommandRegistry` (dispatch) |
| `codec` | `RedisCodec` — legacy command array encode (real, pooled buffer); decode is a SIMPLIFIED STUB (returns UNKNOWN) — the production RESP stack is the `protocol` package |
| `channel` | `RedisChannelHandler` — channel handler for protocol messages (forwarding + error routing) |
| `server` | Server core: `RedisServer` (socket-branch acceptor + the branch-neutral `handleConnection(RedisTransport)` seam), `ClientConnection` (per-client state, stream-based, auth tracking), `Database` (key-value store), `KeyExpiration` (TTL), `DataType` enum, `PubSubManager`, `StreamStore`, `TransactionExecutor`, `HyperLogLog` |
| `server.impl` | Command handlers by category: `StringCommands`, `ListCommands`, `SetCommands`, `SortedSetCommands`, `HashCommands`, `KeyCommands`, `PubSubCommands`, `StreamCommands`, `TransactionCommands`, `ServerCommands`, `HyperLogLogCommands`, `GeoCommands` |
| `client` | Client library: `RedisClient` (shared core — sync commands), `RedisPipeline` (batch execution), `RedisSubscriber` (pub/sub listener), `ClusterClient` (cluster-aware routing) |
| `cluster` | Cluster support: `HashSlot` (CRC16-CCITT, hash tag extraction), `ClusterInfo` (topology, MOVED/ASK redirect parsing) |
| `service` | Service-branch client and server: `RedisClientService` + `RedisClientChannelHandler`, `RedisServerService` + `RedisServerChannelHandler` |
| `transport` | Byte-level transport SPI: `RedisTransport`, `SocketRedisTransport` (socket branch), `PipelineRedisTransport` (DataChannel), `InMemoryRedisTransport` (in-memory pair), `RedisTransportStreamAdapter` (bounded stream view) |

Demo applications (`DemoRedisAll`, `RedisCacheDemo`, `RedisPubSubDemo`, `RedisStreamDemo`) live in the top-level `demos` module (`ssg.legoflow.database.redis.demo`), not in this module.

## Redis-Specific Coding Conventions

### Transport Branches (D-27: keep both)
- **One core, two byte paths**: `RedisClient` (client) and the command registry + `Database[16]` + `PubSubManager` (server) are shared; the socket branch feeds them socket-stream bytes, the service branch feeds them manager-driven channel reads. Never duplicate protocol logic per branch.
- **Why both**: the OLTP-polling A/B (`TransportEvaluationTest`, tag `transport-eval`) measured a consistent socket-branch lead in every run of every metric — synchronous request/response with zero thread hops vs selector → ring → parked-reader wake per exchange (the measurements are in doc/ARCHITECTURE.md, Transport Branches). The socket branch stays as the high-rate alternative; the service branch is the unified default.
- **Bounded reads on both branches, same bound**: socket client 60 s SO_TIMEOUT / adapter cap; service client `readTimeout` (default 60 s); socket session 600 s SO_TIMEOUT; service session `sessionReadWait` (default 600 s). A silent peer is not EOF — the adapter retries until the cap, then fails with `SocketTimeoutException` (`RedisTransportStreamAdapter`); -1 only when the peer is closed and drained.
- **The serve seam spawns the session thread** (`RedisServer.handleConnection` runs the command loop on a virtual thread it spawns — the socket accept loop and the service selector thread both return immediately; the loop gate is `transport.isOpen()`, not the server's started state, because the service branch's shared core is never "started").
- **Inbound feeds the ring** (`onRead` → `transport.onRead`); the session's stream view parks in `receiveWithTimeout` — the ring IS the consumer here. Per-client service state is created idempotently from BOTH `onConnect` and the first `onRead` (WIP.md D-16).
- **Bulk nil decodes to `BulkString.NULL`** (a `$-1` reply) — `client.get()` surfaces it as `null` via `extractString`; `RespType.Null` (the `RESP3 _` prefix) is a different wire shape. Assert the protocol shape, not the convenience accessor, when testing nils.
- **TLS gap (R-4)**: no TLS in the protocol path in either branch — redis TLS is a transport concern wrapped out of band in the real world; documented gap, xLib record-probe follow-up if ever needed.

### Data Types
- **STRING** — byte arrays stored in `Database.data` via `setString`/`getString`
- **LIST** — `ConcurrentLinkedDeque<byte[]>` via `getOrCreateList`
- **SET** — `ConcurrentHashMap.newKeySet()` (Set<String>) via `getOrCreateSet`
- **ZSET** — `TreeMap<Double, Set<String>>` + reverse index `Map<String, Double>` via `getOrCreateZSet`
- **HASH** — `ConcurrentHashMap<String, byte[]>` via `getOrCreateHash`
- **STREAM** — `StreamStore` with `ConcurrentSkipListMap` entries, consumer groups
- **HYPERLOGLOG** — `HyperLogLog` with 16384 registers, MurmurHash3, harmonic mean estimation

### Authentication
- `RedisServer(String password)` constructor enables password authentication
- `ClientConnection.isAuthenticated()` tracks per-client auth state
- AUTH command validates password, sets authenticated=true
- When password set, all commands except AUTH/PING/QUIT rejected from unauthenticated clients with NOAUTH error

### HyperLogLog
- `HyperLogLog` class: 2^14 registers, MurmurHash3-style 64-bit hash, bias-corrected harmonic mean
- Small range correction (linear counting) when many registers are zero
- Commands: PFADD, PFCOUNT (single + multi-key union), PFMERGE

### Geo Commands
- Stored as sorted sets with 52-bit geohash scores (26 bits lon + 26 bits lat, interleaved)
- Haversine formula for distance calculation
- Commands: GEOADD (NX/XX), GEODIST (m/km/mi/ft), GEOPOS, GEOSEARCH (FROMMEMBER/FROMLONLAT BYRADIUS COUNT ASC/DESC)

### Command Implementation Pattern
Each command category follows the same pattern:
1. A `static void register(CommandRegistry)` method registers all handlers
2. Each handler is a `private static RespType method(CommandArgs, ClientConnection)`
3. Handlers extract the `Database` from `client.database()`, perform operations, return `RespType`
4. Write operations call `client.server().transactionExecutor().touchKey(key)` for WATCH support

### Transaction Model
- `MULTI` begins queuing; queued commands return `+QUEUED`
- `EXEC` validates WATCHed key versions, then executes atomically
- `WATCH` records key versions; if any change before `EXEC`, transaction aborts (returns null array)
- Transaction-bypass commands: EXEC, DISCARD, MULTI, WATCH

### Expiration Model
- **Lazy**: checked on every key access via `Database.exists()` -> `expiration.isExpired()`
- **Active**: `expireActiveKeys()` sweeps all expired keys (called from `size()`, `keys()`, `scan()`, `randomKey()`)
- Timestamps stored as absolute milliseconds in `ConcurrentHashMap<String, Long>`

### Protocol Negotiation
- Default: RESP2 per client
- HELLO command switches to RESP3, returns a Map (RESP3) or flat Array (RESP2)
- `ClientConnection.respVersion` tracks per-client protocol version

## Testing Practices

- Codec tests: encode -> decode round-trip for all 15 RESP types (RESP2 + RESP3)
- Parser tests: streaming parse from byte arrays, inline commands, edge cases
- Command tests: per-category integration tests using real RedisServer + RedisClient
- Each test class starts a server on ephemeral port, connects a client, runs commands, asserts responses
- All tests use loopback transport (no external Redis required)
- Stream adapter tests: zero-length sentinel read, silent-peer bounded timeout (SOTE at the cap), closed-peer EOF, delayed-data retry (`RedisTransportStreamAdapterTest`)
- Service-branch unit suites: `RedisClientServiceTest` / `RedisServerServiceTest` (builder, state, descriptor; bounded-failure covered by the E2E rig)
- L3 E2E: `RedisServiceBranchE2ETest` — service client ↔ service server over loopback (PING, SET/GET/DEL + bulk-nil, typed list commands, AUTH round trip + bounded AUTH failure against a password-protected second server, concurrent sessions, session teardown, bounded connect failure); the session-teardown test drives the removal deterministically through the handler's public `onDisconnect` on the rig's accepted channel — the FIN round-trip through the manager is load-coupled (it starved the sibling pg latch at both the 30 s and 90 s scales on the loaded macos agent — case history: `doc/REQUIREMENTS.md`), and the handler's first-caller-wins idempotency makes the background FIN a no-op while the 30 s latch stays the race fallback; manager rig torn down with clients BEFORE the rig
- A/B transport evaluation: `TransportEvaluationTest` (tag `transport-eval`) — evidence for D-27, asserts correctness/sanity only, never an A/B ordering
- D-41 contract suites (self-started loopback servers, same pattern as above): `StreamCommandsTest` (XADD auto/explicit/partial IDs, MAXLEN/NOMKSTREAM arms, XRANGE/XREVRANGE/COUNT, XREAD 0/$/multi+COUNT, XGROUP CREATE/MKSTREAM/DESTROY/DELCONSUMER, XREADGROUP >/0 delivery + pending, XPENDING summary/per-consumer counts, XCLAIM, XTRIM MAXLEN/MINID/`~`), `ServerCommandsTest` (PING/ECHO/INFO sections/DBSIZE/FLUSH*/SELECT 16-db range/CLIENT/CONFIG/DEBUG/HELLO RESP2 flat array + RESP3 map/RESET/EVAL* errors/COMMAND listing/CLUSTER surface incl. KEYSLOT hash tags/QUIT), `PubSubTest` (confirmation count semantics: a confirmation carries the client's TOTAL remaining subscriptions; bare unsubscribe/punsubscribe answer one message per remaining channel/pattern in order; PUBLISH counts exact + pattern subscribers), `TransactionsTest` (MULTI/EXEC/DISCARD, WATCH optimistic-locking abort across two clients, UNWATCH, nested-MULTI/WATCH-in-MULTI errors), `ClientPipelinesTest` (RedisPipeline ordering/reuse/discard, RedisCodec exact RESP array bytes + decode stub, RedisChannelHandler forwarding + error routing over a fake `DataChannel`), `ClusterClientTest` (seed topology + slot mapping, key-routed and keyless execute, MOVED/ASK redirect loop against a scripted self-redirecting responder → `Too many redirects` after MAX_REDIRECTS, plain-error passthrough, idempotent close)
