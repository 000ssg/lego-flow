# FTP Module Architecture

## Overview

The FTP module implements a layered architecture with clean separation between protocol handling, data transport, security, and application logic.

## Layer Structure

```mermaid
graph TD
    L1["Demo<br/>(Example applications)"]
    L2["Client / Server<br/>(High-level FTP operations)"]
    L3["Security<br/>(FTPS/TLS, RFC 4217)"]
    L4["Data<br/>(Active/passive data connections)"]
    L5["Protocol<br/>(Command/reply codec, RFC 959)"]

    L1 --> L2 --> L3 --> L4 --> L5
```

## Key Design Decisions

### 1. Text-Based Protocol Codec
FTP control channel is text-based (unlike MQTT's binary protocol). The codec uses `BufferedReader` for reading replies (handles multi-line) and `OutputStream` for writing commands. CRLF termination is mandatory per RFC 959.

### 2. Dual Data Connection Modes
FTP uniquely uses two TCP connections (control + data). Both active (server connects to client) and passive (client connects to server) modes are supported. Passive mode is the default as it works better with firewalls/NAT.

### 3. Pluggable Filesystem
The `FtpFileSystem` interface allows different storage backends:
- `LocalFileSystem`: real filesystem with chroot enforcement (prevents path traversal)
- `InMemoryFileSystem`: ConcurrentHashMap-based, ideal for testing

### 4. Functional Authentication
`FtpAuthenticator` is a `@FunctionalInterface` allowing lambda-based auth:
- `acceptAll()` — no authentication
- `singleUser(user, pass)` — single credential pair
- `anonymous()` — anonymous FTP access

### 5. Virtual Threads for Server
Each client connection is handled on a virtual thread via `Executors.newVirtualThreadPerTaskExecutor()`, enabling efficient handling of many concurrent connections.

### 6. Session State Machine
`FtpSession` tracks per-client state: authentication state (NOT_AUTHENTICATED -> USER_PROVIDED -> AUTHENTICATED), current directory, transfer type, data mode, rename state.

### 7. Directory Listing Parsers
Three parsers handle the non-standardized LIST output:
- `FtpListParser.parseUnix()` — Unix `ls -l` format with regex
- `FtpListParser.parseWindows()` — Windows DIR format
- `MlsdParser` — RFC 3659 machine-readable format (key=value pairs)

Auto-detection tries Unix first, then Windows.

### 8. Passive Data-Connection Ordering
In passive mode the client opens its data connection BEFORE sending the
transfer command (LIST/NLST/MLSD/RETR/STOR); in active mode it keeps the
150-first order (the server initiates the data connection only after
PORT + command, so an early client-side accept would deadlock instead).
RFC 959 fixes no order between the passive data connection and the
transfer command — but the reference server (vsftpd 3.0.5, the newest
Ubuntu build) waits for the client's passive connection before answering
150 to ANY data command, so a 150-first passive client deadlocks
(verified live: preconnected → 150 in 0 ms; 150-first → no 150, then
425 after the server's data-connection deadline). A 150-first server is
unaffected by the early connection — it waits in the listen backlog
until the server accepts. The Python ftplib reference follows the same
order in `ntransfercmd` (PASV → data connect → command).

## Transport Branches

The protocol core (`FtpProtocolCodec`, `FtpSession`, `FtpCommandHandler`,
`FtpControlLoop`, `DataTransfer`, the `DataConnection` SPI) is
transport-agnostic; two branches supply its byte source/sink:

```mermaid
graph LR
    subgraph core [shared protocol core]
        CL[FtpControlLoop]
        DH[FtpCommandHandler]
        DT[DataTransfer]
    end

    subgraph socket [direct-socket branch]
        SC[FtpClient / FtpServer<br/>raw Socket / ServerSocket]
        SD[SocketDataConnectionSource<br/>blocking data sockets]
    end

    subgraph service [DP/DF/service branch]
        SVC[FtpClientService / FtpServerService]
        CM[SelectableChannelManager<br/>selector-driven pipeline]
        AUX[FtpServiceDataHandler<br/>+ ServiceDataConnectionSource]
    end

    CL --> DH --> DT
    SC -->|control streams + data sockets| core
    SD --> DT
    SVC -->|control channel = primary slot| CM
    CM -->|data = auxiliary channel per transfer| AUX
    AUX -->|PipelineByteTransport stream view| DT
```

- **Dual-stream mapping**: the *control* channel is the service's primary
  channel (client: connectable; server: server channel, per-client state in
  channel-identity maps); each transfer opens a short-lived *auxiliary*
  data channel on the same pipeline — passive: a listener advertised in the
  PASV/EPSV reply (accepted socket inherits the listener's bound port,
  which routes the accept back); active: a connectable channel. Handlers
  route by channel identity — a pipeline fires every event at every
  handler, so each control-side handler is bound to its channel(s) and
  skips the data handler's channels.
- **Channel lifecycle**: auxiliaries are registered before use and torn
  down before the owner's primary channel; data connections flush their
  outbound queue before close (a transfer that closes right after its
  last byte must not discard it).
- **Branch selection**: the direct-socket branch is the high-rate
  alternative (in the module A/B evaluation it ran ~12× the service
  branch's exchange rate — 5342 vs 433 exchanges/s — with a 0.30 ms p99
  against 60.75 ms: the service branch pays the manager's 50 ms selector
  poll per transfer's auxiliary channel). The service branch is the
  unified default: bounded on both read and write, composable with the
  service manager. Cross-branch E2E tests verify wire compatibility in
  both directions and service↔service, passive and active.
- **FTPS**: the direct-socket branch performs the control-channel TLS
  upgrade (`FtpsHandler`). The service branch serves plain FTP; a
  mid-stream TLS insert on the control pipeline is the planned follow-up
  via the service module's shared TLS data filter.

## Threading Model

- **Socket branch** — server: one virtual thread per client connection;
  client: single-threaded (one control connection); data transfers:
  blocking I/O on the data connection socket
- **Service branch** — the channel manager's selector thread drives all
  channels; the server runs one control loop per accepted client on a
  virtual thread (it blocks on `readLine`); transfers stream through
  `PipelineByteTransport` ring buffers
- **Concurrency**: `ConcurrentHashMap` for session registry,
  `AtomicBoolean` for server state; channel-identity maps are
  concurrent (per-client state created idempotently, since the manager's
  accept path is not ordered with the first read)

## Security Model

- FTPS explicit mode: plain connection upgraded via AUTH TLS
- FTPS implicit mode: TLS from the start (port 990)
- PBSZ 0 (mandatory for TLS)
- PROT P (private) protects data connections
- PROT C (clear) leaves data connections unencrypted
- Trust-all mode available for testing only

## Related Documentation

- [Module README](../README.md) | [Requirements](REQUIREMENTS.md) | [Compliance](COMPLIANCE.md)
- [Root Architecture](../doc/ARCHITECTURE.md) | [Root README](../../README.md)
