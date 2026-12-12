# network / ftp — Module-Specific Notes

> **Project-wide conventions**: See [root AGENTS.md](../../AGENTS.md) for requirements documentation, architecture practices, git commit rules, coding conventions, testing practices, JDK 25 features, and dual API design.
>
> This file only covers module-specific details not covered by the root guide.


## Module Purpose

The `ftp` module implements FTP (RFC 959) and FTPS (RFC 4217) protocols from scratch. It provides both client and server implementations with pluggable filesystems, TLS security, and active/passive data connections.

**NOTE**: SFTP (SSH File Transfer Protocol) is NOT part of this module — SFTP runs over SSH and lives in the `ssh` module.

## Key Interfaces

- `FtpClient` — full FTP client: connect, login, list, upload, download, rename, delete, FTPS
- `FtpServer` — FTP server with virtual threads, pluggable filesystem and authentication
- `FtpProtocolCodec` — text-based protocol codec for commands and replies (CRLF terminated)
- `FtpFileSystem` — virtual filesystem interface (LocalFileSystem, InMemoryFileSystem)
- `FtpAuthenticator` — @FunctionalInterface for user authentication
- `FtpsHandler` — TLS negotiation: AUTH TLS, PBSZ, PROT commands

## Package Breakdown

| Package | Purpose |
|---------|---------|
| `protocol` | FTP command enum, reply codes, transfer types, structure, mode, codec |
| `data` | Active/passive data connections, data transfer with ASCII/binary modes |
| `security` | FTPS/TLS configuration, handshake handler, implicit/explicit modes |
| `client` | FTP client, LIST parser (Unix/Windows), MLSD parser (RFC 3659) |
| `server` | FTP server, session management, command handler, filesystem implementations |
| `service` | DP/DF/service branch: `FtpClientService`/`FtpServerService`, auxiliary data-channel plumbing (`FtpServiceDataHandler`, `ServiceDataConnection{,Source}`) |
| `transport` | Transport SPI (`FtpTransport` = `ByteTransport` + address view, in-memory pair) |

Demo applications (client, server, FTPS, file transfer, virtual FS, `DemoFtpAll`) live in the top-level `demos` module (`ssg.legoflow.ftp.demo`), not in this module.

## FTP-Specific Coding Conventions

### Protocol Format
- **Control channel**: text-based, CRLF terminated
- **Commands**: `COMMAND SP argument CRLF`
- **Replies**: `code SP text CRLF` or multi-line `code-text CRLF ... code SP text CRLF`
- **Two connections**: control (port 21) and data (port 20 or dynamic)

### Data Connection Modes
- **Active mode** (PORT/EPRT): server connects TO client
- **Passive mode** (PASV/EPSV): client connects TO server
- Default: passive mode (firewall-friendly)

### Transfer Types
- **ASCII** (TYPE A): line ending conversion (CRLF on wire, local OS on disk)
- **BINARY** (TYPE I): byte-for-byte, no conversion
- **EBCDIC** (TYPE E): for mainframe hosts

### FTPS Security (RFC 4217)
- **Explicit FTPS**: AUTH TLS on port 21 (upgrade plain connection)
- **Implicit FTPS**: TLS from start on port 990
- **PBSZ 0**: protection buffer size (always 0 for TLS)
- **PROT P**: protect data channel with TLS
- **PROT C**: clear data channel

### Directory Listings
- **LIST**: human-readable (Unix ls -l, Windows DIR — not standardized)
- **NLST**: filenames only
- **MLSD**: machine-readable RFC 3659 format (preferred)

## Testing Practices

- Protocol codec tests: encode/decode round-trip for all commands and replies
- Data connection tests: PORT/EPRT/PASV/EPSV argument formatting and parsing
- Transfer tests: ASCII CRLF conversion, binary pass-through
- Filesystem tests: chroot enforcement, in-memory operations
- Server tests: concurrent connections, command handlers, session state
- Client-server integration tests: full workflows with real TCP connections
- Demo functional tests: each demo runs against a local server
- All tests use loopback transport (no external FTP server required)
- Cross-branch E2E (`FtpServiceBranchE2ETest`): both branch directions +
  service↔service, passive + active — the dual-channel mapping (control =
  primary slot, data = auxiliary channel per transfer) is wire-verified
  across the branch boundary. **Load-tolerance budgets (D-36/D-38, the
  D-31/D-33 policy)**: the service-branch real-time wall-clock budgets
  are hang detectors, not rate limiters — data-connect wait 60 s
  (was 10 s), teardown flush 30 s (was 5 s — a timeout here discards
  queued bytes), control-connect wait 30 s (was 5 s), E2E class
  backstop `@Timeout(300)` (was 90 s). CI run 130688521811: two
  service-branch client-data failures (IOException on the 256 KiB
  `put` / a timed eval exchange) under full-graph load; the budgets
  must outlast the JVM-wide stall regime, while the class backstops
  still bound a genuinely hung lifecycle. **Budget hierarchy (D-38,
  run 130804720092)**: in ACTIVE mode the server's per-exchange work
  runs under the 60 s data-connect latch, so a client-side hang
  detector must OUTLAST the server's legitimate worst case or a stall
  fails the client with a bare read timeout while the server would
  still have answered — the E2E clients use a 90 s control-read
  detector (`e2eClientConfig()` = 60 s server worst-case + 30 s
  margin, was the 30 s `FtpClientConfig` default); the server-side
  final-reply flush is 30 s (`FtpServerServiceHandler`, was 5 s — a
  timeout there discards the 221/QUIT reply).
- A/B transport evaluation (`TransportEvaluationTest`, tag
  `transport-eval`): greppable `EVAL ftp ...` lines; excludable by tag
  (excluded on CI by default — D-36; `-PrunTransportEval` to include)
- Data socket bounded reads (D-47, CI run 132357596061): the accepted/connected
  data socket in `ActiveDataConnection`/`PassiveDataConnection` carries a
  30 s `SO_TIMEOUT` (the D-38 scale; per-read inactivity cap) — a peer that
  dies mid-transfer fails the transfer with `SocketTimeoutException` instead
  of pinning the thread in an unbounded native read (that unbounded read
  hung the E2E 40 min and killed the CI job; JUnit's same-thread
  `@Timeout` cannot interrupt a native read). Contract: `DataConnectionReadTimeoutTest`.
- Test count: 548 (31 files)
