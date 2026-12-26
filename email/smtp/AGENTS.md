# email / smtp — Module-Specific Notes

> **Project-wide conventions**: See [root AGENTS.md](../../AGENTS.md) for requirements documentation, architecture practices, git commit rules, coding conventions, testing practices, JDK 25 features, and dual API design.
>
> This file only covers module-specific details not covered by the root guide.

## Module Purpose

The `smtp` module implements the Simple Mail Transfer Protocol (RFC 5321) with ESMTP extensions. It provides both client and server implementations with SASL authentication, STARTTLS, pipelining, chunked transfer (BDAT), and Delivery Status Notifications (DSN). Built on the `service` module for TCP transport and `blocks` for data processing primitives.

## Key Interfaces

- `SmtpClient` — the shared client core both branches attach to: connect, send (DATA/BDAT), STARTTLS, SASL auth, extension negotiation; all I/O through streams built on the transport seam (`SmtpClient(SmtpConnection)`; the socket branch's `connect()` wraps a `Socket`, the service branch passes a `PipelineSmtpTransport`)
- `SmtpConnection` — the shared connection seam: greeting + EHLO + optional STARTTLS/AUTH handshake; socket branch `connect()` (TCP or IMPLICIT TLS, 60 s SO_TIMEOUT), service branch `SmtpConnection(SmtpTransport, config)` (plaintext-only — TLS mode ≠ NONE throws)
- `SmtpServer` — socket-branch acceptor + the branch-neutral serve seam `handleConnection(SmtpTransport[, sessionReadWaitMs[, onSessionEnd]])` (builds the stream `SmtpSession`, tracks it, spawns the session's virtual thread); shared core = handler + message store + relay config, exposed from build time (the service branch reuses it unstarted)
- `SmtpSession` — per-client state machine (GREETING -> READY -> MAIL -> RCPT -> DATA -> QUIT); command lines AND BDAT chunks read through one shared byte source (`LineReader`); stream-based (in/out re-pointed on the STARTTLS swap, socket-branch only)
- `SmtpClientService` — DP/DF/service-branch client: `TcpDataChannel` → `PipelineSmtpTransport` → shared `SmtpClient`; bounded connect (default 5 s) and read (default 60 s = socket-branch parity); optional AUTH in `doConnect`
- `SmtpServerService` — DP/DF/service-branch server: `ServerDataChannel` on the manager (no self-owned acceptor), per-client `ClientState` = `PipelineSmtpTransport` + the session the seam spawns on a virtual thread (D-16: state from BOTH onConnect and first onRead); message store required at build; `sessionReadWait` (default 600 s = socket-branch session parity)
- `SmtpTransport` — byte-level transport SPI (extends the service module's `ByteTransport`); implementations: `PipelineSmtpTransport` (DataChannel), `InMemorySmtpTransport` (in-memory pair); `SmtpTransportStreamAdapter` is the bounded stream view (the socket branch feeds the core through socket streams directly)
- `SmtpCodec` — text-based codec for command/reply encoding and decoding
- `SmtpHandler` — pluggable delivery policy (accept/reject senders, recipients, messages, auth)
- `MessageStore` — pluggable message persistence with `StoreResult`
- `SmtpAuthenticator` — SASL mechanism interface (PLAIN, LOGIN, CRAM-MD5, XOAUTH2)

## Package Breakdown

| Package | Purpose |
|---------|---------|
| `protocol` | SMTP command/reply codec, ESMTP extension parsing, dot-stuffing (RFC 5321 section 4.5.2), enhanced status codes (RFC 3463) |
| `auth` | SASL authentication mechanisms: PLAIN (RFC 4616), LOGIN (non-standard), CRAM-MD5 (RFC 2195), XOAUTH2 (Google extension) |
| `server` | SMTP server: socket-branch acceptor + the branch-neutral `handleConnection(SmtpTransport)` seam, session state machine, relay config, message store, handler interface |
| `client` | SMTP client: connection seam, STARTTLS, SASL auth, DATA and BDAT transfers, extension negotiation, `MessageSubmission` high-level API |
| `service` | Service-branch client and server: `SmtpClientService` + `SmtpClientChannelHandler`, `SmtpServerService` + `SmtpServerChannelHandler` |
| `transport` | Byte-level transport SPI: `SmtpTransport`, `PipelineSmtpTransport` (DataChannel), `InMemorySmtpTransport` (in-memory pair), `SmtpTransportStreamAdapter` (bounded stream view) |
| `dsn` | Delivery Status Notifications: `DeliveryStatus` (RFC 3464 report model), `DsnGenerator` (multipart/report MIME generation for bounce/delay/success) |

Demo applications (`DemoSmtpAll`, `SimpleSmtpDemo`, `MultiRecipientDemo`, `AuthSmtpDemo`) live in the top-level `demos` module (`ssg.legoflow.email.smtp.demo`), not in this module.

## SMTP-Specific Coding Conventions

### Transport Branches (D-28: keep both)
- **One core, two byte paths**: `SmtpClient`/`SmtpConnection` (client) and the `SmtpSession` state machine + `SmtpHandler` + `MessageStore` (server) are shared; the socket branch feeds them socket-stream bytes, the service branch feeds them manager-driven channel reads. Never duplicate protocol logic per branch.
- **Design B (differs from redis/pg/mysql)**: the socket branch keeps real in-path TLS — the mid-stream STARTTLS socket swap and IMPLICIT are unique across the branch-protocol modules — so the socket field STAYS and the seam is at the STREAM level, not a full transport unification. The service branch is plaintext-only (R-4 nuance: the mid-stream upgrade is not the whole-channel TLS data filter shape — a documented gap, not a regression; the service-branch server never advertises STARTTLS).
- **Why both**: the full-send A/B (`TransportEvaluationTest`, tag `transport-eval`) measured a consistent socket-branch lead in every run of every metric — a full send is ≥4 command round trips plus a multi-line EHLO reply, so the service branch's per-round-trip handoff cost (selector → ring → parked-reader wake) is multiplied per exchange (the measurements are in doc/ARCHITECTURE.md, Transport Branches). The socket branch stays as the high-rate alternative; the service branch is the unified default.
- **Bounded reads on both branches, same bound**: socket client 60 s SO_TIMEOUT / adapter cap; service client `readTimeout` (default 60 s); socket session 600 s SO_TIMEOUT (`SmtpServer.SESSION_SO_TIMEOUT_MS`); service session `sessionReadWait` (default 600 s). A silent peer is not EOF — the adapter retries until the cap, then fails with `SocketTimeoutException` (`SmtpTransportStreamAdapter`); -1 only when the peer is closed and drained.
- **The serve seam spawns the session thread** (`SmtpServer.handleConnection` runs the command loop on a virtual thread it spawns — the socket accept loop and the service selector thread both return immediately).
- **Session-end callback**: a QUIT makes the session close the channel it owns, and the channel manager never dispatches `onDisconnect` for a self-closed channel (invalid selection key) — so `handleConnection` takes an `onSessionEnd` callback and `SmtpServerChannelHandler` tears down idempotently on `ClientState.active` (idempotent across the QUIT path, the client-closes-first path, and `stopAll`).
- **BDAT reads share the line reader**: command lines and BDAT chunk reads go through ONE shared byte source (`SmtpSession.LineReader`) — a buffered line reader plus a separate raw stream read strands the chunk's bytes in the reader's buffer and stalls.
- **Inbound feeds the ring** (`onRead` → `transport.onRead`); the session's stream view parks in `receiveWithTimeout` — the ring IS the consumer here. Per-client service state is created idempotently from BOTH `onConnect` and the first `onRead` (WIP.md D-16).

### Session State Machine
- `GREETING` -- initial state, awaiting client EHLO/HELO
- `READY` -- after EHLO, ready for MAIL FROM or AUTH
- `MAIL` -- after MAIL FROM, expecting RCPT TO
- `RCPT` -- after at least one RCPT TO, expecting DATA/BDAT or more RCPT TO
- `DATA` -- receiving message data (dot-stuffed or BDAT chunks)
- `AUTH` -- in authentication challenge-response exchange
- `QUIT` -- session ending

### ESMTP Extensions Supported
- `SIZE` (RFC 1870) -- message size declaration
- `8BITMIME` (RFC 6152) -- 8-bit MIME transport
- `STARTTLS` (RFC 3207) -- TLS upgrade (socket branch only; the service branch is plaintext-only)
- `AUTH` (RFC 4954) -- SASL authentication
- `PIPELINING` (RFC 2920) -- command pipelining
- `CHUNKING` (RFC 3030) -- BDAT chunked transfer
- `DSN` (RFC 3461) -- Delivery Status Notifications
- `ENHANCEDSTATUSCODES` (RFC 2034) -- enhanced status codes (X.Y.Z format)
- `SMTPUTF8` (RFC 6531) -- internationalized email addresses

### Authentication Mechanism Selection
Auto-selection priority: CRAM-MD5 > PLAIN > LOGIN (based on server EHLO capabilities). Can also be explicitly set via `SmtpClientConfig.Builder.authMechanism()`.

### TLS Modes
- `NONE` -- plaintext only (the only mode the service branch supports)
- `STARTTLS` -- upgrade after initial plaintext connection (RFC 3207; socket branch only)
- `IMPLICIT` -- TLS from the start (port 465 style; socket branch only)

### Relay Configuration
- Allowed/blocked sender lists
- Allowed recipient domains
- Required authentication flag
- Maximum message size (default 10 MB)

## Testing Practices

- Protocol codec tests: command encoding/decoding, reply parsing (single-line and multi-line), enhanced status codes
- Dot-stuffing tests: stuff/unstuff round-trips, end-of-data detection, edge cases
- Authentication tests: PLAIN credential encode/decode, LOGIN challenge-response steps
- Extension parsing tests: EHLO response parsing, mechanism list extraction, SIZE limit parsing
- Command enum tests: parse from string, wire form, all 14 commands
- Reply tests: code classification (success/intermediate/transient/permanent), factory methods
- Stream adapter tests: zero-length sentinel read, multi-line reply line-by-line, silent-peer bounded timeout (SOTE at the cap), closed-peer EOF, delayed-data retry (`SmtpTransportStreamAdapterTest`)
- Service-branch unit suites: `SmtpClientServiceTest` / `SmtpServerServiceTest` (builder, state, descriptor; message-store-required; bounded-failure covered by the E2E rig)
- L3 E2E: `SmtpServiceBranchE2ETest` — service client ↔ service server over loopback (send round trip + store verification, EHLO extension negotiation asserting STARTTLS absent on the service branch, chunked BDAT send, AUTH round trip + bounded AUTH failure against a second rejecting server, concurrent sessions, session teardown via the onDisconnected listener, bounded connect failure); the session-teardown test drives the removal deterministically through the handler's public `onDisconnect` on the rig's accepted channel — the FIN round-trip through the manager is load-coupled (it starved the sibling pg latch at both the 30 s and 90 s scales on the loaded macos agent — case history: `doc/REQUIREMENTS.md`), and the handler's first-caller-wins idempotency (`clients.remove` + the `active` CAS in `teardown`) makes the background FIN a no-op while the 30 s latch stays the race fallback; manager rig torn down with clients BEFORE the rig
- A/B transport evaluation: `TransportEvaluationTest` (tag `transport-eval`) — evidence for D-28, asserts correctness/sanity only, never an A/B ordering
- All tests use loopback transport (no external SMTP server required)
