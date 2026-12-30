# email / imap — Module-Specific Notes

> **Project-wide conventions**: See [root AGENTS.md](../../AGENTS.md) for requirements documentation, architecture practices, git commit rules, coding conventions, testing practices, JDK 25 features, and dual API design.
>
> This file only covers module-specific details not covered by the root guide.

## Module Purpose

The `imap` module implements IMAP4rev2 (RFC 9051) for email mailbox access. It provides both server and client implementations with extensions for IDLE (RFC 2177), CONDSTORE (RFC 7162), NAMESPACE (RFC 2342), SORT/THREAD (RFC 5256), MOVE (RFC 6851), and LIST-EXTENDED (RFC 5258). Built on the `service` module for TCP transport and `blocks` for data processing primitives.

## Key Interfaces

- `ImapServer` -- socket-branch acceptor + the branch-neutral serve seam `handleConnection(ImapTransport, sessionReadWaitMs[, onSessionEnd])` (builds the stream `ImapSession`, tracks it, spawns the session's virtual thread); shared core = mail store + namespace config + session registry, exposed from build time (the service branch reuses it unstarted)
- `ImapSession` -- per-client session managing connection state, command dispatch, and mailbox operations; stream-based over the bounded stream view; the IDLE accommodation re-arms the read bound from inside `handleIdle`
- `ImapClient` -- the shared client core both branches attach to: login, select, fetch, store, search, copy, move, IDLE (the client has no sort method — SORT/THREAD is server-side, `SortEngine`); all I/O through the transport seam (`ImapClient(ImapClientConfig)` socket branch; `ImapClient(ImapConnection)` service branch)
- `ImapConnection` -- the shared connection seam: tag generation, command sending, response collection; socket branch `connect()` wraps a `SocketImapTransport`, service branch `ImapConnection(ImapTransport, config)` reads the greeting over the channel transport; `setReadWaitMs`/`readWaitMs` for the IDLE toggle
- `MailStore` -- pluggable mail storage backend interface (authentication, mailbox CRUD, listing)
- `ImapCodec` -- text-based codec for IMAP wire format (commands, responses, literals, sequences)
- `SearchEngine` -- evaluates SEARCH criteria against stored messages
- `SortEngine` -- server-side SORT and THREAD (ORDEREDSUBJECT, REFERENCES) per RFC 5256
- `FetchHandler` -- processes FETCH data items (FLAGS, ENVELOPE, BODY sections, partials)
- `ImapClientService` -- DP/DF/service-branch client: `TcpDataChannel` → `PipelineImapTransport` → shared `ImapClient`; greeting + LOGIN in `doConnect` (bounded connect 5 s / read 30 s = socket-branch parity)
- `ImapServerService` -- DP/DF/service-branch server: `ServerDataChannel` on the manager (no self-owned acceptor), per-client `ClientState` = `PipelineImapTransport` + the session the seam spawns on a virtual thread (D-16: state from BOTH onConnect and first onRead); mail store required at build; `sessionReadWait` (default 600 s = socket-branch session parity)
- `ImapTransport` -- byte-level transport SPI (extends the service module's `ByteTransport`); implementations: `PipelineImapTransport` (DataChannel), `SocketImapTransport` (socket branch), `InMemoryImapTransport` (in-memory pair); `ImapTransportStreamAdapter` is the bounded stream view with the re-armable IDLE read bound (`setReadWaitMs`, 0 = unbounded)

## Package Breakdown

| Package | Purpose |
|---------|---------|
| `protocol` | IMAP wire format: commands with state validation, responses (tagged/untagged/continuation), status codes (OK/NO/BAD/BYE/PREAUTH), codec, tags, literals, fetch data items, search criteria (sealed interface with 20+ record variants), sort criteria, thread algorithms |
| `server` | Server implementation: `ImapServer` (socket-branch acceptor + the branch-neutral `handleConnection` seam, virtual threads), `ImapSession` (full command set, stream-based), `MailStore`/`InMemoryMailStore` (storage backend), `Mailbox` (messages, flags, UIDs, mod-sequences), `StoredMessage` (content, headers, flags), `MessageIndex` (seq-num/UID mapping), `FetchHandler`, `SearchEngine`, `SortEngine`, `IdleNotifier` (push notifications), `NamespaceConfig` |
| `client` | Client implementation: `ImapClient` (high-level API, both branches), `ImapConnection` (the transport seam, capability negotiation), `ImapClientConfig` (builder with connect/read/idle timeouts; `useTls` = documented R-4 no-op), `FolderView` (selected mailbox state), `FetchResult` (parsed FETCH response), `IdleManager` (IDLE loop on virtual thread, read bound disabled for the wait) |
| `service` | Service-branch client and server: `ImapClientService` + `ImapClientChannelHandler`, `ImapServerService` + `ImapServerChannelHandler` |
| `transport` | Byte-level transport SPI: `ImapTransport`, `PipelineImapTransport` (DataChannel), `SocketImapTransport` (socket branch), `InMemoryImapTransport` (in-memory pair), `ImapTransportStreamAdapter` (bounded stream view + IDLE read-bound toggle) |
| `condstore` | CONDSTORE extension (RFC 7162): `ConditionalStore` (UNCHANGEDSINCE flag updates, MODSEQ search), `ModSequence` (atomic mod-seq tracker) |

## IMAP-Specific Coding Conventions

### Connection States (RFC 9051 Section 3)
- **Not Authenticated** -- LOGIN, AUTHENTICATE, STARTTLS allowed
- **Authenticated** -- SELECT, EXAMINE, CREATE, DELETE, RENAME, SUBSCRIBE, UNSUBSCRIBE, LIST, NAMESPACE, STATUS, APPEND, IDLE allowed
- **Selected** -- FETCH, STORE, COPY, MOVE, SEARCH, SORT, THREAD, EXPUNGE, CLOSE, UNSELECT, UID allowed
- **Any State** -- CAPABILITY, NOOP, LOGOUT always allowed

### Command Tag Protocol
- Client sends: `TAG COMMAND args\r\n` (e.g., `A001 LOGIN user pass`)
- Server responds with untagged `* data` lines, then tagged `TAG STATUS text` (e.g., `A001 OK LOGIN completed`)
- Tags are generated with prefix + zero-padded counter: A001, A002, A003...
- Special tags: `*` (untagged), `+` (continuation)

### Search Criteria (Sealed Interface)
- `SearchCriteria` is a sealed interface with 20+ record implementations
- Leaf criteria: `All`, `Flagged`, `Header`, `AddressField`, `Body`, `Text`, `Subject`, `Before`/`On`/`Since`, `SentBefore`/`SentOn`/`SentSince`, `Larger`/`Smaller`, `Keyword`/`Unkeyword`, `Uid`, `SequenceSet`, `ModSeq`
- Composite criteria: `And`, `Or`, `Not`
- Pattern matching in `SearchEngine.matches()` uses exhaustive switch on sealed types

### UID vs Sequence Number Addressing
- Sequence numbers are 1-based, dense, change on expunge
- UIDs are unique, monotonically increasing, persist across sessions
- `UID FETCH`/`UID STORE`/`UID SEARCH`/`UID COPY`/`UID MOVE` use UID addressing
- `MessageIndex` maintains bidirectional seq-num/UID mapping

### Capabilities Advertised
```
IMAP4rev2 IDLE NAMESPACE CONDSTORE SORT THREAD=ORDEREDSUBJECT
THREAD=REFERENCES MOVE LIST-EXTENDED LITERAL+ UNSELECT
```

### Transport Branches (D-29: keep both)
- **One core, two byte paths**: `ImapClient`/`ImapConnection` (client) and the `ImapSession` command set + `MailStore` (server) are shared; the socket branch feeds them socket-stream bytes through the bounded stream view, the service branch feeds them manager-driven channel reads. Never duplicate protocol logic per branch.
- **Design A (full transport unification)**: unlike smtp's Design B, imap has NO in-path TLS on either branch (the socket client's `useTls` flag is a documented no-op gap, R-4) — so `ImapConnection` carries no socket field and both branches run on the `ImapTransport` SPI. The service module's TLS data filter (`SslByteFilter`) is the adoption path if the protocol ever grows TLS — as a DF on the byte pipeline, not a separate branch.
- **Why both**: the single-message FETCH A/B (`TransportEvaluationTest`, tag `transport-eval`) measured a consistent socket-branch lead in every run of every metric — a FETCH is ONE round trip, so the service branch's per-round-trip handoff cost (selector → ring → parked-reader wake) is the whole cost; the ranges are narrower than smtp's because the workload has fewer round trips per exchange. Two sub-millisecond exceptions (a tied client p99 run, an inverted server p99 run) sit in the noise band — recorded, not exceptions to the decision (the measurements are in doc/ARCHITECTURE.md, Transport Branches). The socket branch stays as the high-rate alternative; the service branch is the unified default.
- **Bounded reads on both branches, same bound**: socket client 30 s SO_TIMEOUT (`ImapClientConfig.readTimeout` / `SocketImapTransport.CLIENT_SO_TIMEOUT_MS`); service client `readTimeout` (default 30 s, `ImapClientService.DEFAULT_READ_TIMEOUT_MS`); socket session 600 s SO_TIMEOUT (`ImapServer.SESSION_SO_TIMEOUT_MS`); service session `sessionReadWait` (default 600 s, `ImapServerService.DEFAULT_SESSION_READ_WAIT_MS`); connect budget 5 s. A silent peer is not EOF — `ImapTransportStreamAdapter` retries while `transport.isOpen()`, fails with `SocketTimeoutException` at the cap, and returns -1 only when the peer is closed and drained.
- **IDLE accommodation (RFC 2177)**: the read bound is RE-ARMABLE at runtime — `ImapTransport.setReadWaitMs(0)` = unbounded. The client `IdleManager` saves `connection.readWaitMs()`, sets 0 for the wait (the 25-min re-issue timer is the active bound), and restores it in `finally`; the server session raises its bound to `IDLE_FORCE_TERMINATION_MS` (29 min, RFC 2177 §3) inside `handleIdle` and restores it after. A timeout while idling ends the IDLE exchange gracefully (`tag OK IDLE terminated`; the client re-issues; the session SURVIVES); a silent client OUTSIDE IDLE still ends the session at 600 s.
- **The serve seam spawns the session thread** (`ImapServer.handleConnection` builds the stream session, spawns its virtual thread, and returns — the socket accept loop and the service selector thread both return immediately; the socket accept loop runs on a dedicated `imap-accept` vthread).
- **Session-end callback**: a LOGOUT makes the session close the channel it owns, and the channel manager never dispatches `onDisconnect` for a self-closed channel (invalid selection key) — so `handleConnection` takes an `onSessionEnd` callback and `ImapServerChannelHandler` tears down idempotently on `ClientState.active` (idempotent across the LOGOUT path, the client-closes-first path, and `stopAll`).
- **Single-reader architecture**: the session reads command lines AND literals (APPEND bodies) through the SAME `BufferedReader` over the adapter stream (`ImapCodec.readLiteral(reader, size)`) — there is no separate raw stream, so no over-read hazard (differs from smtp's BDAT `LineReader`, same principle).
- **Inbound feeds the ring** (`onRead` → `transport.onRead`); the session's stream view parks in the bounded read — the ring IS the consumer here. Per-client service state is created idempotently from BOTH `onConnect` and the first `onRead` (WIP.md D-16).
- **IDLE push race (E2E)**: a server-side notify before the session's `IdleNotifier` registration is LOST — E2E tests wait for `listenerCount(mailbox) > 0` before pushing.
- **In-memory pair close contract** (`InMemoryImapTransport` over the service module's `InMemoryByteTransport`): `close()` drains the queued outbound into the peer's inbound IN ORDER before the EOF marker (data-then-EOF, TCP FIN semantics), so a session that LOGOUTs delivers BYE + tagged OK before the client sees EOF. The queues are deques so a partial read re-queues its tail at the HEAD. A session test must close BOTH ends of the pair (the session closes only the end it owns) or the client's delivery thread leaks — see `service/AGENTS.md` (WIP.md D-41).

## Testing Practices

- Unit tests for protocol layer: command parsing, tag generation, state validation
- `ImapCommandTest`: parse all commands case-insensitive, unknown command rejection, state requirements per command category
- `ImapTagTest`: default/custom prefix, sequential generation, reset, counter inspection, constant values
- Stream adapter tests: zero-length sentinel read, line-by-line parse, delayed-data retry, silent-peer bounded timeout (SOTE at the cap), closed-peer EOF, the re-armable IDLE read bound (`ImapTransportStreamAdapterTest`)
- `ImapSessionCommandTest` — full command surface over a live session on the in-memory pair: every handler, the UID-prefix dispatch, state validation, the APPEND literal path, IDLE registration/termination, the LOGOUT end-of-session path (BYE + tagged OK, then client EOF), the session-end callback, the accessors. The test-side `Rig.exchange()` FAILS on EOF before the tagged response
- `ImapCodecParseTest` — codec parse arms: literal reads across short reads + EOF failure, sequence-set forms, paren-list forms, command-line shapes, quote/unquote escape forms, non-ASCII literal encoding
- `ImapResponseParseTest` — tagged/untagged/continuation factory + parse arms, status predicates, the wire/value contract
- `FetchResultParseTest` + `FetchHandlerItemsTest` — the FETCH parse side and the server FETCH render side (all data items, BODY sections incl. HEADER.FIELDS[.NOT], partials, BODYSTRUCTURE variants, the [FLAGS] mark-seen arm)
- Service-branch unit suites: `ImapClientServiceTest` / `ImapServerServiceTest` (builder, state, descriptor; mail-store-required at build; bounded-failure covered by the E2E rig)
- L3 E2E: `ImapServiceBranchE2ETest` — service client ↔ service server over loopback (LOGIN in the connect handshake, SELECT/FETCH round trip with verified data, verified flags, the IDLE push path with the RFC 2177 accommodation, concurrent sessions, session teardown via the onDisconnected listener, bounded LOGIN failure and bounded non-listening-server failure); the session-teardown test drives the removal deterministically through the handler's public `onDisconnect` on the rig's accepted channel — the FIN round-trip through the manager is load-coupled (it starved the sibling pg latch at both the 30 s and 90 s scales on the loaded macos agent — case history: `doc/REQUIREMENTS.md`), and the handler's first-caller-wins idempotency (`clients.remove` + the `active` CAS in `teardown`) makes the background FIN a no-op while the 30 s latch stays the race fallback; manager rig torn down with clients BEFORE the rig
- A/B transport evaluation: `TransportEvaluationTest` (tag `transport-eval`) — evidence for D-29, asserts correctness/sanity only, never an A/B ordering
- All tests use loopback transport (no external IMAP server required)
- All tests use JUnit 5 + AssertJ
