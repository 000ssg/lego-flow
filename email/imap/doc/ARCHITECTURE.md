# IMAP Module -- Architecture

This document describes the architectural decisions for the IMAP module.

---

## Protocol Overview

IMAP4rev2 (RFC 9051) is a text-based protocol for accessing email mailboxes on a remote server. Unlike POP3, IMAP supports multiple simultaneous connections, server-side search and sort, fine-grained message access (headers, body sections, partial fetches), persistent flags, and push notifications via IDLE. The Lego Flow implementation provides both server and client over TCP transport.

## Layered Architecture

```mermaid
graph TD
    L1["ImapServer / ImapClient<br/>(lifecycle, configuration; ImapServer also hosts the<br/>branch-neutral handleConnection serve seam)"]
    L2["ImapSession<br/>(connection state machine, command dispatch,<br/>authentication, mailbox selection)"]
    L3["Mailbox Engine<br/>(messages, UIDs, flags, mod-sequences,<br/>subscriptions, expunge)"]
    L4["Search / Sort / Thread<br/>(SearchEngine, SortEngine,<br/>sealed criteria tree, RFC 5256)"]
    L5["Protocol Codec<br/>(ImapCodec, ImapTag, ImapResponse,<br/>literals, sequence sets, quoting)"]
    L6["ImapTransport (byte seam)<br/>(PipelineImapTransport / SocketImapTransport /<br/>InMemoryImapTransport + bounded stream view)"]
    L7["service module<br/>(DataChannel pipeline, virtual threads)"]
    L8["blocks module<br/>(DP&lt;I,O&gt;, DF&lt;T&gt;, Context, State, Statistics)"]

    L1 --> L2 --> L3 --> L4 --> L5 --> L6 --> L7 --> L8
```

The protocol core is transport-agnostic: both the direct-socket branch and the DP/DF/service branch run ONE core (`ImapClient`/`ImapConnection` client-side, `ImapSession` + `MailStore` server-side) over the `ImapTransport` byte seam. See [Transport Branches](#transport-branches-d-29-keep-both) below.

## Connection State Machine

IMAP sessions transition through four states, with each state defining which commands are valid:

```mermaid
stateDiagram-v2
    [*] --> NotAuthenticated : TCP connect + greeting
    NotAuthenticated --> Authenticated : LOGIN / AUTHENTICATE
    Authenticated --> Selected : SELECT / EXAMINE
    Selected --> Authenticated : CLOSE / UNSELECT
    Selected --> Selected : FETCH / STORE / SEARCH / SORT / COPY / MOVE / EXPUNGE
    NotAuthenticated --> [*] : LOGOUT
    Authenticated --> [*] : LOGOUT
    Selected --> [*] : LOGOUT
```

State enforcement is built into the `ImapCommand` enum: each command declares its `ImapState` requirement, and `ImapSession.isCommandAllowed()` checks the current state before dispatch.

## Command Processing Flow

```mermaid
sequenceDiagram
    participant Client
    participant Session as ImapSession
    participant Store as MailStore
    participant Mailbox
    participant Engine as SearchEngine / SortEngine

    Client->>Session: TAG COMMAND args
    Session->>Session: parseCommandLine()
    Session->>Session: isCommandAllowed()
    alt State valid
        Session->>Store: getMailbox() / authenticate() / etc.
        Store-->>Session: result
        Session->>Mailbox: fetch / store / search / etc.
        Mailbox-->>Session: messages / UIDs
        opt SEARCH / SORT
            Session->>Engine: search(mailbox, criteria)
            Engine-->>Session: matching UIDs
        end
        Session->>Client: * untagged data
        Session->>Client: TAG OK completed
    else State invalid
        Session->>Client: TAG BAD not allowed
    end
```

## Transport Branches (D-29: keep both)

```mermaid
graph LR
    subgraph Socket["Direct-socket branch (high-rate)"]
        SClient["ImapClient<br/>socket ctor"] --> STrans["SocketImapTransport<br/>(blocking Socket, bounded streams)"]
        SServer["ImapServer<br/>acceptor"] --> SAcc["imap-accept vthread"] --> SHC["handleConnection seam"]
    end
    subgraph Service["DP/DF/service branch (unified default)"]
        SvcClient["ImapClientService<br/>(greeting + LOGIN in doConnect)"] --> CCh["TcpDataChannel<br/>(manager selector)"] --> PTrans["PipelineImapTransport"]
        SvcServer["ImapServerService<br/>(no self-owned acceptor)"] --> SCh["ServerDataChannel"] --> SHC2["handleConnection seam"]
    end
    SHC & SHC2 --> Core["ImapSession (stream-based)<br/>+ MailStore + IdleNotifier<br/>(one session per client,<br/>own virtual thread)"]
    STrans & PTrans --> |"ImapTransportStreamAdapter<br/>(bounded reads, re-armable IDLE bound)"| ClientCore["ImapConnection<br/>(tag gen, command/response I/O)"]
    ClientCore --> ImapClientCore["ImapClient<br/>(high-level API)"]
```

- **One core, two byte paths** — the `ImapTransport` SPI is the only difference between the branches. The socket branch feeds the core through a `Socket` wrapped in `SocketImapTransport` and viewed through `ImapTransportStreamAdapter`; the service branch feeds it manager-driven channel reads through `PipelineImapTransport` and the same adapter. The socket field is absent from `ImapConnection` (Design A — full transport unification; the module has no in-path TLS on either branch, R-4).
- **Why both** — the single-message FETCH A/B measured the socket branch ≈1.93× (client) / ≈1.45× (server) better in every run of every metric (a FETCH is one round trip, so the per-exchange handoff cost of the service branch is the whole cost). Full evidence: [doc/plans/enforce_dpdf/WIP.md](../../doc/plans/enforce_dpdf/WIP.md) (D-29).
- **Bounded reads, same bound on both branches** — client 30 s (`SocketImapTransport.CLIENT_SO_TIMEOUT_MS` / `ImapClientService.DEFAULT_READ_TIMEOUT_MS`), session 600 s (`ImapServer.SESSION_SO_TIMEOUT_MS` / `ImapServerService.DEFAULT_SESSION_READ_WAIT_MS`). A silent peer fails with `SocketTimeoutException` at the cap (it is not EOF); -1 only when the peer is closed and drained.
- **IDLE accommodation (RFC 2177)** — the bound is re-armable at runtime (`ImapTransport.setReadWaitMs`, 0 = unbounded): the client `IdleManager` disables the bound for the IDLE wait (the 25-min re-issue timer dominates) and the server raises its bound to the 29-min force-termination cap while idling; a forced timeout ends the IDLE exchange gracefully (`tag OK IDLE terminated`, the client re-issues, the session survives) while a silent client outside IDLE still ends the session at 600 s.
- **The serve seam spawns the session thread** — `ImapServer.handleConnection(ImapTransport, sessionReadWaitMs[, onSessionEnd])` builds the stream session, registers it in the session registry (keyed by its adapter), and spawns its virtual thread; both the socket accept loop and the service selector thread return immediately. A LOGOUT self-closes the channel (no `onDisconnect` dispatch), so teardown flows through the `onSessionEnd` callback — idempotent on `ClientState.active`.

## Server Architecture

```mermaid
graph TD
    TCP["TCP ServerSocket<br/>(socket branch)"] --> Accept["Accept Loop<br/>(dedicated imap-accept vthread)"]
    Accept --> Seam["handleConnection seam<br/>(branch-neutral)"]
    Svc["ServerDataChannel<br/>(service branch, manager selector)"] --> Seam
    Seam --> Session["ImapSession<br/>(one per client,<br/>own virtual thread)"]
    Session --> Store["MailStore<br/>(pluggable backend)"]
    Session --> Idle["IdleNotifier<br/>(push to IDLE sessions)"]
    Store --> MB["Mailbox<br/>(messages, flags, UIDs)"]
    MB --> Index["MessageIndex<br/>(seq-num / UID map)"]
    MB --> Msg["StoredMessage<br/>(content, headers, flags, modSeq)"]
    Session --> FH["FetchHandler<br/>(data item extraction)"]
    Session --> SE["SearchEngine<br/>(criteria evaluation)"]
    Session --> SO["SortEngine<br/>(sort + thread)"]
```

- **ImapServer**: socket-branch acceptor (dedicated `imap-accept` virtual thread, no executor) + the branch-neutral `handleConnection` serve seam; the shared core (mail store, namespace config, session registry) is exposed from build time so `ImapServerService` can reuse an unstarted core on the manager-driven datapath
- **ImapSession**: reads commands line-by-line (and APPEND literals through the SAME `BufferedReader` — single-reader architecture, no over-read hazard), dispatches through `processCommand()` switch expression, manages state transitions; the IDLE accommodation re-arms the read bound inside `handleIdle`
- **MailStore**: interface for storage backends; `InMemoryMailStore` provides thread-safe ConcurrentHashMap-based implementation
- **Mailbox**: contains messages keyed by UID, tracks mod-sequences for CONDSTORE, manages permanent/session flags
- **MessageIndex**: CopyOnWriteArrayList maintaining UID ordering for seq-num/UID bidirectional mapping
- **IdleNotifier**: ConcurrentHashMap of mailbox-name to listener lists; sessions register during IDLE, receive push notifications for EXISTS/EXPUNGE/FLAG changes

## Client Architecture

```mermaid
graph TD
    App["Application Code"] --> Client["ImapClient<br/>(high-level API, both branches)"]
    Client --> Conn["ImapConnection<br/>(transport seam: tag gen,<br/>command/response I/O)"]
    Client --> FV["FolderView<br/>(selected mailbox state)"]
    Client --> IM["IdleManager<br/>(IDLE loop on<br/>virtual thread, read bound<br/>disabled for the wait)"]
    Conn --> Adapter["ImapTransportStreamAdapter<br/>(bounded reads, setReadWaitMs)"]
    Adapter --> Trans["ImapTransport<br/>(PipelineImapTransport /<br/>SocketImapTransport)"]
    Conn --> Tag["ImapTag<br/>(A001, A002, ...)"]
    Conn --> Codec["ImapCodec<br/>(encode/parse)"]
```

- **ImapClient**: the shared client core — `ImapClient(ImapClientConfig)` (socket branch, `connect()` wraps a `SocketImapTransport`) or `ImapClient(ImapConnection)` (service branch, over `PipelineImapTransport`); provides typed methods for all IMAP operations, parses responses into domain objects (`FolderView`, `FetchResult`, search results)
- **ImapConnection**: the transport seam — no socket field; sends commands via `PrintWriter` over the adapter stream, reads responses line-by-line via `BufferedReader`, tracks capabilities; `setReadWaitMs`/`readWaitMs` toggle the IDLE read bound
- **ImapClientConfig**: fluent builder with host, port, credentials, `useTls` (documented no-op gap, R-4), connect/read/idle timeouts
- **FolderView**: captures SELECT/EXAMINE response metadata (message count, UID validity/next, flags, highest mod-seq)
- **FetchResult**: parses `* N FETCH (...)` response lines into key-value data items
- **IdleManager**: runs IDLE/DONE loop on virtual thread, delivers untagged responses to a notification callback, re-issues IDLE after configurable timeout; saves and restores the connection's read bound around the wait
- **ImapClientService**: service-branch client — greeting + LOGIN run in `doConnect` over the manager-driven ring (bounded connect 5 s / read 30 s)

## Search Criteria Architecture

The `SearchCriteria` sealed interface uses algebraic data types for type-safe, exhaustive search expression trees:

```mermaid
graph TD
    SC["SearchCriteria<br/>(sealed interface)"] --> Leaf["Leaf Criteria"]
    SC --> Comp["Composite Criteria"]
    Leaf --> All & Flagged & Header & AddressField & Body & Text & Subject
    Leaf --> Before & On & Since & SentBefore & SentOn & SentSince
    Leaf --> Larger & Smaller & Keyword & Unkeyword & Uid & SequenceSet & ModSeq
    Comp --> And & Or & Not
```

- Each variant is a record implementing `toWire()` for protocol serialization
- `SearchEngine.matches()` uses pattern matching switch on all sealed subtypes
- Factory methods on the interface provide fluent construction: `SearchCriteria.from("alice").and(SearchCriteria.unseen())`

## CONDSTORE Extension

```mermaid
sequenceDiagram
    participant Client
    participant Server
    Client->>Server: STORE 1 (UNCHANGEDSINCE 5) +FLAGS (\Seen)
    alt msg.modSeq <= 5
        Server->>Server: storeFlags(), increment modSeq
        Server->>Client: * 1 FETCH (FLAGS (\Seen) MODSEQ (6))
        Server->>Client: TAG OK STORE completed
    else msg.modSeq > 5
        Server->>Client: TAG OK [MODIFIED 1] conditional failed
    end
```

- `ModSequence`: atomic counter per mailbox, incremented on every flag/message change
- `ConditionalStore.conditionalStore()`: compares message modSeq against UNCHANGEDSINCE threshold before applying flags
- `ConditionalStore.findModified()`: returns messages changed since a given mod-seq (used for QRESYNC-style sync)

## Thread Safety Model

| Component | Concurrency Strategy |
|-----------|---------------------|
| `ImapServer` | `AtomicBoolean` for running state, dedicated accept vthread, `ConcurrentHashMap` session registry keyed by adapter |
| `ImapSession` | one session per thread, `volatile` state fields, `AtomicBoolean` running; the IDLE read-bound re-arm is local to the session thread |
| `ImapTransportStreamAdapter` | `volatile` read-wait cap re-armed from either branch (IDLE toggle) |
| `MailStore` / `InMemoryMailStore` | `ConcurrentHashMap` for mailboxes and users |
| `Mailbox` | `ConcurrentHashMap` for messages, `AtomicLong` for UID/modSeq counters |
| `StoredMessage` | `CopyOnWriteArraySet` for flags, `volatile` modSeq |
| `MessageIndex` | `CopyOnWriteArrayList` for UID list |
| `IdleNotifier` | `ConcurrentHashMap` + `CopyOnWriteArrayList` for listeners |
| `ImapTag` | `AtomicInteger` counter |

## Integration with Lego Flow

| Lego Flow Module | Usage in IMAP |
|------------------|---------------|
| `blocks` | DP<I,O> for message processing pipeline, DF<T> for filtering, Statistics for metrics |
| `service` | `DataChannel` / `ServerDataChannel` pipeline for the service branch (the manager's selector drives the byte path), `ByteTransport` base for the `ImapTransport` SPI, virtual threads for session threads |
| `email-common` | Shared MIME parsing for body structure analysis and content type handling |

---

## Related Documentation

- [Module README](../README.md) | [Requirements](REQUIREMENTS.md) | [Compliance](COMPLIANCE.md)
- [Root Architecture](../doc/ARCHITECTURE.md) | [Root README](../../README.md)

---

**Last Updated**: 2026-12-08
