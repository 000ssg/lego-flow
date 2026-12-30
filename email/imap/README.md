
# Lego Flow IMAP Module

[![Java](https://img.shields.io/badge/Java-25+-orange.svg)](https://www.oracle.com/java/)
[![Maven](https://img.shields.io/badge/Maven-3.9+-blue.svg)](https://maven.apache.org/)
[![License](https://img.shields.io/badge/License-MIT-green.svg)]
[![Tests](https://img.shields.io/badge/Tests-484-brightgreen.svg)]()
[![Version](https://img.shields.io/badge/Version-0.1.0-SNAPSHOT-blue.svg)]()

IMAP protocol module for the Lego Flow framework, providing IMAP4rev2 (RFC 9051) server and client implementations for email mailbox access. The protocol core (`ImapClient` / `ImapConnection` on the client side, the `ImapSession` command set + `MailStore` on the server side) is transport-agnostic and layers on the `ImapTransport` byte seam, so both the direct-socket branch and the DP/DF/service branch share one core:

```
IMAP Client / Server (application layer)
  -> Session Management (connection states, authentication, mailbox selection)
    -> Mailbox Engine (messages, UIDs, flags, mod-sequences, subscriptions)
      -> Search / Sort / Thread (RFC 5256, flag/date/size/text criteria)
        -> Protocol Codec (text-based commands, responses, literals, sequences)
          -> ImapTransport (byte seam: PipelineImapTransport, SocketImapTransport,
             InMemoryImapTransport; the socket branch feeds the same core
             through the bounded stream view)
```

## Features

- **IMAP4rev2 (RFC 9051)** -- full command set across all four connection states
- **Server** -- virtual-thread-per-client architecture, pluggable mail store, IDLE push notifications
- **Client** -- high-level API for login, mailbox operations, fetch, search, IDLE management
- **Protocol codec** -- tagged commands/responses, untagged data, continuation responses, literal strings
- **Search** -- sealed criteria tree with AND/OR/NOT composition, flag/header/date/size/body matching
- **SORT/THREAD (RFC 5256)** -- server-side sort by date/from/to/subject/size, threading by ORDEREDSUBJECT and REFERENCES
- **IDLE (RFC 2177)** -- push notifications for new messages, flag changes, expunges, with the RFC 2177 §3 accommodation: the session's silence bound is raised to the 29-min force-termination cap while idling (a timeout ends the IDLE exchange gracefully — the client re-issues — while a silent client outside IDLE still ends the session at the 600 s bound)
- **CONDSTORE (RFC 7162)** -- modification sequences, UNCHANGEDSINCE conditional flag updates
- **NAMESPACE (RFC 2342)** -- personal/other-users/shared namespace configuration
- **MOVE (RFC 6851)** -- atomic move between mailboxes
- **LIST-EXTENDED (RFC 5258)** -- extended LIST with subscription status
- **LITERAL+ (RFC 7888)** -- non-synchronizing literals
- **UNSELECT (RFC 3691)** -- unselect without expunge
- **Bounded reads on both branches** -- a silent peer fails with `SocketTimeoutException` at the bound (30 s client / 600 s session), it never pins a thread; the bound is re-armable at runtime for the IDLE wait
- **DP/DF/service branch** -- `ImapClientService` / `ImapServerService` on the service-manager `DataChannel` pipeline, sharing the exact same `ImapClient` / `ImapServer` core as the socket branch (D-29: keep both — the socket branch is the measured high-rate alternative, ≈1.93× client / ≈1.45× server on the single-message FETCH workload)
- **JDK-only** -- no external dependencies beyond SLF4J for logging

## Quick Start

### Start a server (socket branch)

```java
var store = new InMemoryMailStore();
store.addUser("user", "pass");

var server = new ImapServer("127.0.0.1", 143, store);
server.start();
```

### Connect a client (socket branch)

```java
var config = ImapClientConfig.builder("127.0.0.1", 143)
    .credentials("user", "pass")
    .connectTimeout(Duration.ofSeconds(10))
    .build();

try (var client = new ImapClient(config)) {
    client.connect();
    client.login();

    // List mailboxes
    List<String> mailboxes = client.list("", "*");

    // Select INBOX
    FolderView folder = client.select("INBOX");

    // Fetch messages
    List<FetchResult> messages = client.fetch("1:*", "(FLAGS ENVELOPE)");

    // Search for unseen
    List<Integer> unseen = client.search("UNSEEN");

    // Flag and expunge
    client.store("1", "+FLAGS", "(\\Seen)");
    client.store("3", "+FLAGS", "(\\Deleted)");
    client.expunge();
}
```

### Service branch (DP/DF)

The same core on the service-manager channel pipeline — no self-owned
acceptor or reader threads, bounded on both ways:

```java
// Server: the mail store is required at build; the manager's selector accepts.
var server = ImapServerService.builder("127.0.0.1", 143, store)
    .sessionReadWait(600_000)          // silent-client bound (default: 600 s)
    .onDisconnected(state -> { ... })
    .build();
server.connect(ctx);                   // binds the ServerDataChannel
int port = server.localPort();

// Client: greeting + LOGIN run in the connect handshake.
var client = ImapClientService.builder("127.0.0.1", port)
    .auth("user", "pass")
    .connectTimeout(5000)
    .readTimeout(30_000)               // silent-peer bound (default: 30 s)
    .build();
client.connect(ctx);
var folder = client.client().select("INBOX");
```

### IDLE push notifications

```java
var idleManager = new IdleManager(client.connection(),
    notification -> System.out.println("Update: " + notification),
    Duration.ofMinutes(25).toMillis());
idleManager.start();
// ... notifications arrive as mailbox changes occur ...
idleManager.stop();
```

While idling, the client raises its read bound to unbounded for the
wait (the 25-min re-issue timer is the active bound); the server raises
its session bound to the 29-min force-termination cap (RFC 2177 §3).
A forced termination ends the IDLE exchange with `tag OK IDLE
terminated` — the `IdleManager` re-issues IDLE and the session
survives.

## Transport Branches

Both branches share one core (`ImapClient`/`ImapConnection` on the client side, the `ImapSession` command set + `MailStore` on the server side); only the byte path differs (D-29):

| Branch | Client | Server | Byte path |
|--------|--------|--------|-----------|
| Direct socket (high-rate) | `ImapClient.connect` (blocking `Socket` via `SocketImapTransport`) | `ImapServer` (own acceptor + virtual thread per session) | Bounded stream view over the socket; bounded reads (30 s client / 600 s session) |
| DP/DF/service (unified default) | `ImapClientService` | `ImapServerService` | `TcpDataChannel` / `ServerDataChannel` → `PipelineImapTransport` → the same shared core (the manager's selector drives the channel; per-client session on a virtual thread) |

**TLS nuance (R-4)**: the module has no in-path TLS on either branch — the socket client's `useTls` config flag is a documented no-op gap. The service-module TLS data filter (`SslByteFilter`, TLS as a DF on the byte pipeline) is the adoption path when the protocol grows TLS support.

**IDLE accommodation (RFC 2177)**: the read bound is re-armable at runtime (`ImapTransport.setReadWaitMs`, 0 = unbounded). While idling, the server session raises the bound to the 29-min force-termination cap and a timeout ends the IDLE exchange gracefully (the client re-issues; the session survives); outside IDLE, the 600 s silent-client bound ends the session. The client's `IdleManager` disables its read bound for the IDLE wait and restores it on exit.

The decision and the measurement evidence live in [doc/plans/enforce_dpdf/WIP.md](../../doc/plans/enforce_dpdf/WIP.md) (D-29).

## Package Structure

```
- ssg.legoflow.email.imap/
    - protocol/ — Wire format: commands, responses, codec, tags, literals,
        fetch/search/sort criteria
    - server/ — Server: ImapServer (acceptor + the branch-neutral
        handleConnection seam), ImapSession, MailStore, InMemoryMailStore,
        Mailbox, MessageIndex, FetchHandler, SearchEngine, SortEngine,
        IdleNotifier, NamespaceConfig
    - client/ — Client: ImapClient, ImapConnection (the transport seam),
        ImapClientConfig, FolderView, FetchResult, IdleManager
    - service/ — Service-branch client and server: ImapClientService +
        ImapClientChannelHandler, ImapServerService + ImapServerChannelHandler
    - transport/ — ImapTransport SPI, PipelineImapTransport (DataChannel),
        SocketImapTransport (socket branch), InMemoryImapTransport
        (in-memory pair), ImapTransportStreamAdapter (bounded stream view)
    - condstore/ — CONDSTORE extension: ConditionalStore, ModSequence
```

## Dependencies

This module depends on:
- `lego-flow-blocks` -- DP/DF data processing primitives
- `lego-flow-service` -- TCP transport, lifecycle management, virtual threads
- `lego-flow-email-common` -- Shared MIME parsing (RFC 2045-2049)

---

**Part of the [Lego Flow](../../README.md) framework.**

## Documentation

- [Architecture](doc/ARCHITECTURE.md) | [Requirements](doc/REQUIREMENTS.md) | [Compliance](doc/COMPLIANCE.md) | [Specifications](doc/specs/README.md)
- [Root README](../../README.md) | [Root Architecture](../../doc/ARCHITECTURE.md)
