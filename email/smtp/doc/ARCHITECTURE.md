# SMTP Module -- Architecture

This document describes the architectural decisions for the SMTP module.

---

## Protocol Overview

SMTP (Simple Mail Transfer Protocol) is the standard protocol for email message transfer between mail servers and from clients to servers. The Lego Flow implementation covers RFC 5321 (core protocol) with ESMTP extensions for authentication, TLS, chunked transfer, and delivery status notifications. The module provides both client-side and server-side implementations.

## Layered Architecture

```mermaid
graph TD
    L1["SmtpClient / SmtpServer<br/>(connection management, API surface, configuration)"]
    L2["SASL Authentication<br/>(PLAIN, LOGIN, CRAM-MD5, XOAUTH2)"]
    L3["ESMTP Extension Negotiation<br/>(EHLO parsing, capability detection,<br/>SIZE, 8BITMIME, PIPELINING, CHUNKING, DSN)"]
    L4["Protocol Codec<br/>(command/reply text encoding, dot-stuffing,<br/>enhanced status codes, BDAT framing)"]
    L5["SmtpTransport byte seam<br/>(direct-socket branch: socket streams incl. in-path<br/>STARTTLS/IMPLICIT; service branch: PipelineSmtpTransport)"]
    L6["service module<br/>(SelectableChannelManager, DataChannel,<br/>SslByteFilter, virtual threads)"]
    L7["blocks module<br/>(DP&lt;I,O&gt;, DF&lt;T&gt;, Context, State, Statistics)"]

    L1 --> L2 --> L3 --> L4 --> L5 --> L6 --> L7
```

## Session State Machine

The server models each client connection as a state machine:

```mermaid
stateDiagram-v2
    [*] --> GREETING : TCP connect
    GREETING --> READY : EHLO / HELO
    READY --> MAIL : MAIL FROM
    READY --> AUTH : AUTH command
    AUTH --> READY : success / failure
    MAIL --> RCPT : RCPT TO
    RCPT --> RCPT : more RCPT TO
    RCPT --> DATA : DATA / BDAT
    DATA --> READY : message delivered / RSET
    READY --> QUIT : QUIT
    GREETING --> GREETING : STARTTLS (re-EHLO required)
    QUIT --> [*]
```

### State Descriptions

| State | Description | Valid Commands |
|-------|-------------|----------------|
| GREETING | Initial state after TCP connect | EHLO, HELO, STARTTLS |
| READY | Identified, ready for transactions | MAIL, AUTH, RSET, NOOP, VRFY, QUIT |
| MAIL | Sender accepted | RCPT |
| RCPT | At least one recipient accepted | RCPT, DATA, BDAT |
| DATA | Receiving message body | (dot-stuffed lines or BDAT chunks) |
| AUTH | Authentication exchange in progress | (challenge-response lines) |
| QUIT | Connection closing | -- |

## SMTP Transaction Flow

```mermaid
sequenceDiagram
    participant C as Client
    participant S as Server

    S->>C: 220 hostname ESMTP ready
    C->>S: EHLO client.example.com
    S->>C: 250-hostname Hello client.example.com<br/>250-SIZE 10485760<br/>250-AUTH PLAIN LOGIN CRAM-MD5<br/>250-STARTTLS<br/>250 PIPELINING

    Note over C,S: Optional: STARTTLS
    C->>S: STARTTLS
    S->>C: 220 Ready to start TLS
    Note over C,S: TLS handshake
    C->>S: EHLO client.example.com
    S->>C: 250 (extensions re-advertised)

    Note over C,S: Optional: Authentication
    C->>S: AUTH PLAIN dXNlcgBwYXNz
    S->>C: 235 Authentication successful

    Note over C,S: Mail transaction
    C->>S: MAIL FROM:&lt;sender@example.com&gt;
    S->>C: 250 Sender OK
    C->>S: RCPT TO:&lt;recipient@example.com&gt;
    S->>C: 250 Recipient OK
    C->>S: DATA
    S->>C: 354 Start mail input
    C->>S: (dot-stuffed message body)
    C->>S: .
    S->>C: 250 OK id=message-id

    C->>S: QUIT
    S->>C: 221 hostname closing connection
```

## Authentication Architecture

```mermaid
graph LR
    A["SmtpAuthenticator<br/>(interface)"] --> B["PlainAuth<br/>(RFC 4616)"]
    A --> C["LoginAuth<br/>(non-standard)"]
    A --> D["CramMd5Auth<br/>(RFC 2195)"]
    A --> E["XOAuth2Auth<br/>(Google)"]

    F["SmtpConnection"] -->|"selectAuthenticator()"| A
    G["SmtpSession"] -->|"handleAuth()"| A
```

### Mechanism Details

| Mechanism | RFC | Initial Response | Challenge Steps | Security |
|-----------|-----|------------------|-----------------|----------|
| PLAIN | 4616 | Base64(authzid + NUL + authcid + NUL + passwd) | 0 | Cleartext (requires TLS) |
| LOGIN | -- | None | 2 (username, password) | Cleartext (requires TLS) |
| CRAM-MD5 | 2195 | None | 1 (HMAC-MD5 of challenge) | Challenge-response (no cleartext password) |
| XOAUTH2 | -- | Base64(user=email SOH auth=Bearer token SOH SOH) | 0 | OAuth 2.0 bearer token |

## Server Architecture

```mermaid
graph TD
    SS["SmtpServer<br/>(direct-socket acceptor +<br/>branch-neutral handleConnection seam)"]
    VT["Virtual threads<br/>(smtp-accept + one per session)"]
    SN["SmtpSession<br/>(per-connection state machine)"]
    SH["SmtpHandler<br/>(pluggable delivery policy)"]
    MS["MessageStore<br/>(pluggable persistence)"]
    RC["RelayConfig<br/>(sender/recipient/domain restrictions)"]
    ME["MailEnvelope<br/>(sender + recipients + data + params)"]

    SS -->|"accept loop"| VT
    VT -->|"one thread per client"| SN
    SN -->|"acceptSender/Recipient/Message"| SH
    SN -->|"store(envelope)"| MS
    SN -->|"isSenderAllowed/isRecipientAllowed"| RC
    SN -->|"builds"| ME
```

### Design Decisions

- **Virtual threads**: The accept loop runs on a dedicated virtual thread (`smtp-accept`) and `serve()` spawns one session virtual thread per connection (`smtp-session-N`). Straight-line blocking I/O per session; no executor pool.
- **Branch-neutral serve seam**: `handleConnection(SmtpTransport, sessionReadWaitMs[, onSessionEnd])` builds the stream-based session, tracks it, and spawns its virtual thread — the direct-socket accept loop and the DP/DF service branch's channel handler both call it, so the session code is written once (see [Transport Branches](#transport-branches)).
- **Bounded session reads**: the direct-socket branch sets a 600 s session SO_TIMEOUT (`SESSION_SO_TIMEOUT_MS`) and the service branch caps the adapter read at `sessionReadWait` (default 600 s) — a silent client fails the read at the bound instead of pinning the session thread.
- **Pluggable handler**: `SmtpHandler` interface with default methods for sender/recipient/message acceptance and authentication. Factory methods: `acceptAll()`, `forDomains(...)`.
- **Pluggable store**: `MessageStore` interface decouples message persistence from protocol handling. `InMemoryMessageStore` provided for testing; production implementations can persist to disk or forward to another MTA.
- **Relay config**: `RelayConfig` with builder pattern controls allowed senders, recipient domains, auth requirements, and message size limits.
- **Session isolation**: Each `SmtpSession` holds its own reader/writer, state, and transaction data. Sessions are tracked in a `ConcurrentHashMap` for management and cleanup.

## Client Architecture

```mermaid
graph TD
    SC["SmtpClient<br/>(AutoCloseable, high-level API)"]
    CN["SmtpConnection<br/>(TCP, greeting, EHLO, STARTTLS, AUTH)"]
    MS["MessageSubmission<br/>(one-shot static send methods)"]
    CC["SmtpClientConfig<br/>(builder: host, port, TLS, auth, timeouts)"]

    SC -->|"uses"| CN
    MS -->|"creates"| SC
    SC -->|"configured by"| CC
    CN -->|"configured by"| CC
```

### Client Design

- **Two-level API**: `SmtpClient` for multiple transactions on one connection; `MessageSubmission` for fire-and-forget single sends.
- **Two attachment paths**: the direct-socket branch's `SmtpClient.connect()` opens a `Socket` (or an `SSLSocketFactory` socket for IMPLICIT) and runs the setup sequence; the service branch constructs `new SmtpClient(new SmtpConnection(transport, config))` over a `PipelineSmtpTransport` — the same greeting -> EHLO -> optional AUTH handshake runs once, over whichever byte path is attached.
- **Connection lifecycle**: `SmtpConnection` handles the full setup sequence (TCP -> greeting -> EHLO -> optional STARTTLS -> optional AUTH). After setup, the connection is reusable for multiple MAIL transactions.
- **Builder config**: `SmtpClientConfig.Builder` with fluent API for host, port, TLS mode, credentials, timeouts, and pipelining flag.
- **Auto-mechanism selection**: When no auth mechanism is explicitly configured, `SmtpConnection` picks the strongest available from the server's EHLO response (CRAM-MD5 > PLAIN > LOGIN).

## Protocol Codec

The SMTP protocol is text-based with CRLF line endings. The `SmtpCodec` utility class handles:

- **Command encoding**: `VERB SP parameters CRLF`
- **Reply decoding**: handles single-line (`code SP text`) and multi-line (`code-text ... code SP text`) replies
- **Enhanced status codes**: parses and strips `X.Y.Z` enhanced codes from reply text
- **Address extraction**: parses `MAIL FROM:<addr>` and `RCPT TO:<addr>` with extension parameters
- **BDAT framing**: encodes `BDAT size [LAST]` commands

### Dot-Stuffing (RFC 5321 section 4.5.2)

The `DotStuffing` utility handles the DATA command's transparency mechanism:
- **Sending**: lines starting with `.` get an extra `.` prepended
- **Receiving**: leading `.` removed; a line of just `.` marks end-of-data
- Both bulk (`stuff`/`unstuff`) and per-line (`stuffLine`/`unstuffLine`) methods provided

## DSN Architecture

```mermaid
graph LR
    DS["DeliveryStatus<br/>(report model: per-message + per-recipient)"]
    DG["DsnGenerator<br/>(multipart/report MIME builder)"]
    RS["RecipientStatus<br/>(action, status code, diagnostic)"]

    DG -->|"generates"| DS
    DS -->|"contains"| RS
```

DSN messages are multipart/report MIME messages (RFC 3464) with three parts:
1. Human-readable explanation (`text/plain`)
2. Machine-readable delivery status (`message/delivery-status`)
3. Original message or headers (`message/rfc822` or `text/rfc822-headers`)

## Transport Branches

Both transport branches share one protocol core; only the byte path differs
(D-28: keep both).

```mermaid
graph TD
    subgraph Shared["Shared protocol core"]
        RC["SmtpClient / SmtpConnection<br/>(client core, stream-based)"]
        SSN["SmtpSession state machine<br/>+ SmtpHandler + MessageStore<br/>(server core, stream-based)"]
    end

    subgraph Socket["Direct-socket branch (high-rate)"]
        SC["SmtpClient.connect<br/>(blocking Socket)"]
        SRV["SmtpServer<br/>(own acceptor + vthread per session)"]
        TLS["In-path TLS<br/>(mid-stream STARTTLS swap, IMPLICIT)"]
    end

    subgraph Service["DP/DF/service branch (unified default)"]
        CS["SmtpClientService"]
        SRV2["SmtpServerService"]
        PRT["PipelineSmtpTransport<br/>(DataChannel ring)"]
        SEL["SelectableChannelManager<br/>(selector drives the channel)"]
    end

    SC -->|"socket streams"| RC
    TLS -.->|"socket swap"| RC
    CS -->|"TcpDataChannel"| PRT
    PRT --> RC
    SEL --> PRT
    SRV -->|"handleConnection(transport, sessionReadWait[, onSessionEnd])"| SSN
    SRV2 -->|"handleConnection(transport, sessionReadWait, onSessionEnd)"| SSN
    SEL -->|"per-client ring"| SRV2
```

- **One core, two byte paths** — the `SmtpClient`/`SmtpConnection` client
  core and the `SmtpSession`/`SmtpHandler`/`MessageStore` server core are
  shared; the socket branch feeds them socket-stream bytes, the service
  branch feeds them manager-driven channel reads. Protocol logic is never
  duplicated per branch.
- **Design B** — unlike the redis/pg/mysql modules (where TLS is an
  out-of-band gap in both branches and the socket field is cleanly
  removable), smtp's socket branch keeps REAL in-path TLS: the mid-stream
  STARTTLS socket swap and IMPLICIT. The socket field therefore stays and
  the seam is at the STREAM level — the service branch passes streams
  built on `SmtpTransport`, the socket branch passes socket streams.
- **TLS nuance (R-4)** — the service branch is plaintext-only: the
  mid-stream upgrade is the socket branch's in-path shape, not the
  whole-channel TLS data filter used elsewhere; the service-branch server
  never advertises STARTTLS (a documented gap, not a regression).
- **`SmtpServer.handleConnection(SmtpTransport, sessionReadWaitMs[,
  onSessionEnd])`** is the branch-neutral serve seam: it builds the
  stream-based session, tracks it, and runs the command loop on a virtual
  thread the seam spawns. The `onSessionEnd` callback exists because a
  QUIT makes the session close the channel it owns, and the channel
  manager never dispatches `onDisconnect` for a self-closed channel.
- **Bounded reads on both branches, same bound** — a silent peer is not
  EOF: `SmtpTransportStreamAdapter` retries until its cap, then fails with
  `SocketTimeoutException`; `-1` only when the peer is closed and drained.
  Socket client 60 s / service client `readTimeout` (default 60 s); socket
  session 600 s (`SESSION_SO_TIMEOUT_MS`) / service session
  `sessionReadWait` (default 600 s).
- **BDAT reads share the line reader** — command lines and BDAT chunk
  reads go through one shared byte source (`SmtpSession.LineReader`) so a
  buffered line fill can never strand a chunk's bytes.
- **`SmtpTransport` SPI** — `PipelineSmtpTransport` (DataChannel),
  `InMemorySmtpTransport` (in-memory pair); `SmtpTransportStreamAdapter`
  is the bounded stream view. The socket branch needs no wrapper: nothing
  in it consumes the SPI.
- **Evidence**: the full-send A/B (`TransportEvaluationTest`, tag
  `transport-eval`) measured the socket branch ≈2.21× (client) / ≈2.04×
  (server) better in every run of every metric — a full send is ≥4 command
  round trips plus a multi-line EHLO reply, so the service branch's
  per-round-trip handoff cost (selector → ring → parked-reader wake) is
  multiplied per exchange. Decision and per-run table:
  [doc/plans/enforce_dpdf/WIP.md](../../../doc/plans/enforce_dpdf/WIP.md)
  (D-28).

## Thread Safety

- **SmtpServer**: `AtomicBoolean` for running state, `AtomicInteger` for connection count, `ConcurrentHashMap` for session tracking.
- **SmtpSession**: single-threaded per connection (one virtual thread owns the session).
- **InMemoryMessageStore**: `CopyOnWriteArrayList` for thread-safe message storage.
- **SmtpClient/Connection**: not thread-safe; designed for single-threaded use per connection.
- **Protocol classes**: `SmtpCodec`, `DotStuffing`, `EnhancedStatusCode` are stateless utility classes (thread-safe).
