# FTP/FTPS Compliance Report

## Specifications Covered
- RFC 959 — File Transfer Protocol
- RFC 2389 — Feature Negotiation Mechanism for FTP
- RFC 2428 — FTP Extensions for IPv6 and NATs
- RFC 3659 — Extensions to FTP
- RFC 4217 — Securing FTP with TLS

## Transport Branches

The matrix below covers the shared protocol core. Both transport branches
(direct socket; DP/DF/service on the channel manager's pipeline) drive
that core and are verified against each other:

- `FtpServiceBranchE2ETest` — cross-branch, both directions +
  service↔service, passive + active: login, LIST, 256 KiB STOR/RETR
  round trip, MLSD, DELE, NLST (RFC 959 §4.1/§4.2/§4.3 data channel
  semantics across the branch boundary).
- `TransportEvaluationTest` (tag `transport-eval`) — A/B measurement
  behind the keep-both-branches decision (throughput, p50/p99,
  threads, heap).
- The RFC 4217 rows apply to the direct-socket branch's `FtpsHandler`
  (control-channel upgrade); the service branch serves plain FTP until
  the mid-stream TLS data filter lands.

## Compliance Matrix

### RFC 959 — File Transfer Protocol

#### Access Control Commands

| Section | Requirement | Status | Verification |
|---------|------------|--------|-------------|
| §4.1.1 | USER — Authentication username | ✅ Implemented | `FtpCommandHandlerTest`, `FtpSessionTest` |
| §4.1.1 | PASS — Authentication password | ✅ Implemented | `FtpCommandHandlerTest`, `FtpSessionTest` |
| §4.1.1 | ACCT — Account information | ✅ Implemented | Stores account on session, returns 230; `FtpCommandHandlerTest` |
| §4.1.1 | CWD — Change working directory | ✅ Implemented | `FtpCommandHandlerTest`, `InMemoryFileSystemTest` |
| §4.1.1 | CDUP — Change to parent directory | ✅ Implemented | `FtpCommandHandlerTest`, `InMemoryFileSystemTest` |
| §4.1.1 | SMNT — Structure mount | ✅ Implemented | Accepts root mount point, returns 250; `FtpCommandHandlerTest` |
| §4.1.1 | QUIT — Graceful disconnect | ✅ Implemented | `FtpCommandHandlerTest`, `FtpSessionTest` |
| §4.1.1 | REIN — Session reinitialization | ✅ Implemented | `FtpCommandHandlerTest`, `FtpSessionTest` |

#### Transfer Parameter Commands

| Section | Requirement | Status | Verification |
|---------|------------|--------|-------------|
| §4.1.2 | PORT — Active mode data connection | ✅ Implemented | `FtpCommandHandlerTest`, `ActiveDataConnectionTest` |
| §4.1.2 | PASV — Passive mode data connection | ✅ Implemented | `FtpCommandHandlerTest`, `PassiveDataConnectionTest` |
| §4.1.2 | TYPE — Transfer type (A, I, E) | ✅ Implemented | `FtpCommandHandlerTest`, `DataTransferTest` |
| §4.1.2 | STRU — File structure | ✅ Implemented | File structure only (Record and Page intentionally unsupported — obsolete); `FtpCommandHandlerTest` |
| §4.1.2 | MODE — Transfer mode | ✅ Implemented | Stream mode only (Block and Compressed intentionally unsupported — rarely used); `FtpCommandHandlerTest` |

#### Service Commands

| Section | Requirement | Status | Verification |
|---------|------------|--------|-------------|
| §4.1.3 | RETR — File retrieval | ✅ Implemented | `FtpCommandHandlerTest`, `DataTransferTest`, `FileTransferDemoTest` |
| §4.1.3 | STOR — File storage | ✅ Implemented | `FtpCommandHandlerTest`, `DataTransferTest`, `FileTransferDemoTest` |
| §4.1.3 | STOU — Store unique filename | ✅ Implemented | `FtpCommandHandlerTest` |
| §4.1.3 | APPE — Append to file | ✅ Implemented | `FtpCommandHandlerTest` |
| §4.1.3 | ALLO — Allocate storage (no-op) | ✅ Implemented | `FtpCommandHandlerTest` |
| §4.1.3 | REST — Restart transfer | ✅ Implemented | `FtpSession.restartOffset()`, `consumeRestartOffset()` used by RETR/STOR; `FtpCommandHandlerTest` |
| §4.1.3 | RNFR — Rename from | ✅ Implemented | `FtpCommandHandlerTest`, `InMemoryFileSystemTest` |
| §4.1.3 | RNTO — Rename to | ✅ Implemented | `FtpCommandHandlerTest`, `InMemoryFileSystemTest` |
| §4.1.3 | DELE — Delete file | ✅ Implemented | `FtpCommandHandlerTest`, `InMemoryFileSystemTest` |
| §4.1.3 | RMD — Remove directory | ✅ Implemented | `FtpCommandHandlerTest`, `InMemoryFileSystemTest` |
| §4.1.3 | MKD — Make directory | ✅ Implemented | `FtpCommandHandlerTest`, `InMemoryFileSystemTest` |
| §4.1.3 | PWD — Print working directory | ✅ Implemented | `FtpCommandHandlerTest` |
| §4.1.3 | LIST — Directory listing | ✅ Implemented | `FtpCommandHandlerTest`, `FtpListParserTest` |
| §4.1.3 | NLST — Name list | ✅ Implemented | `FtpCommandHandlerTest` |
| §4.1.3 | SITE — Site-specific commands (no-op) | ✅ Implemented | `FtpCommandHandlerTest` |
| §4.1.3 | SYST — System type (returns "UNIX Type: L8") | ✅ Implemented | `FtpCommandHandlerTest` |
| §4.1.3 | STAT — Status information | ✅ Implemented | `FtpCommandHandlerTest` |
| §4.1.3 | HELP — Help message | ✅ Implemented | `FtpCommandHandlerTest` |
| §4.1.3 | NOOP — Keep-alive | ✅ Implemented | `FtpCommandHandlerTest` |
| §4.1.3 | ABOR — Abort transfer | ✅ Implemented | `FtpCommandHandlerTest` |

#### Reply Codes

| Section | Requirement | Status | Verification |
|---------|------------|--------|-------------|
| §4.2 | Standard reply codes (110-553) | ✅ Implemented | `FtpReplyCodeTest`, `FtpReplyTest` |

### RFC 2389 — Feature Negotiation Mechanism for FTP

| Section | Requirement | Status | Verification |
|---------|------------|--------|-------------|
| §2.1 | FEAT — List supported features | ✅ Implemented | `FtpCommandHandlerTest` |
| §2.2 | OPTS — Feature options (extensible) | ✅ Implemented | UTF8, MLST options + registerOption() extensibility; `FtpCommandHandlerTest` |

### RFC 2428 — FTP Extensions for IPv6 and NATs

| Section | Requirement | Status | Verification |
|---------|------------|--------|-------------|
| §2 | EPRT — Extended port for IPv4/IPv6 | ✅ Implemented | `FtpCommandHandlerTest`, `ActiveDataConnectionTest` |
| §3 | EPSV — Extended passive mode | ✅ Implemented | `FtpCommandHandlerTest`, `PassiveDataConnectionTest` |

### RFC 3659 — Extensions to FTP

| Section | Requirement | Status | Verification |
|---------|------------|--------|-------------|
| §4 | SIZE — File size query | ✅ Implemented | `FtpCommandHandlerTest` |
| §3 | MDTM — Modification time query | ✅ Implemented | `FtpCommandHandlerTest` |
| §7 | MLST — Single entry machine-readable listing | ✅ Implemented | `FtpCommandHandlerTest`, `MlsdParserTest` |
| §7 | MLSD — Directory machine-readable listing | ✅ Implemented | `FtpCommandHandlerTest`, `MlsdParserTest` |
| §7.2 | MLSD facts: type, size, modify, perm | ✅ Implemented | `MlsdParserTest` |

### RFC 4217 — Securing FTP with TLS (FTPS)

| Section | Requirement | Status | Verification |
|---------|------------|--------|-------------|
| §4 | AUTH — AUTH TLS and AUTH SSL | ✅ Implemented | `FtpsHandlerTest`, `FtpsIntegrationTest` |
| §9 | PBSZ — Protection buffer size (always 0 for TLS) | ✅ Implemented | `FtpsHandlerTest` |
| §9 | PROT — Protection level (P=private, C=clear) | ✅ Implemented | `FtpsHandlerTest` |
| §9 | CCC — Clear command channel | ✅ Implemented | `FtpCommandHandler.handleCcc()` disables control TLS, preserves data protection; `FtpCommandHandlerTest` |
| — | Explicit FTPS (AUTH TLS on port 21) | ✅ Implemented | `FtpsHandlerTest`, `FtpsIntegrationTest` |
| — | Implicit FTPS (port 990) | ✅ Implemented | `FtpServer.handleClient()` performs immediate TLS handshake for implicit mode; `FtpsIntegrationTest` |
| — | Configurable TLS protocols (TLSv1.2, TLSv1.3) | ✅ Implemented | `FtpsHandlerTest` |
| — | Configurable cipher suites | ✅ Implemented | `FtpsHandlerTest` |
| — | Custom keystore/truststore | ✅ Implemented | `FtpsHandlerTest` |
| — | Client certificate authentication (optional) | ✅ Implemented | `FtpsHandlerTest` |
| — | Data connection TLS wrapping (PROT P) | ✅ Implemented | `FtpsHandlerTest`, `FtpsIntegrationTest` |

## Known Limitations

1. STRU supports File structure only — Record and Page structures are intentionally unsupported (obsolete)
2. MODE supports Stream mode only — Block and Compressed modes are intentionally unsupported (rarely used)
3. SMNT accepts root mount point only — mounting arbitrary paths is not supported

## Test Coverage Summary
- Total module tests: 542 (36 test classes)
- Key unit test classes: `FtpProtocolCodecTest`, `FtpCommandTest`, `FtpReplyCodeTest`, `FtpReplyTest`, `FtpCommandHandlerTest`, `FtpSessionTest`, `FtpServerTest`, `FtpClientTest`, `FtpListParserTest`, `MlsdParserTest`, `ActiveDataConnectionTest`, `PassiveDataConnectionTest`, `DataTransferTest`, `InMemoryFileSystemTest`, `LocalFileSystemTest`, `FtpsHandlerTest`
- Key demo/integration test classes (in the `demos` module): `DemoFtpAllTest`, `ClientServerIntegrationTest`, `FileTransferDemoTest`, `FtpServerDemoTest`, `FtpsIntegrationTest`, `SimpleFtpClientDemoTest`
- Sections fully covered: RFC 959 commands, Reply codes, Feature negotiation (RFC 2389), IPv6 extensions (RFC 2428), FTP extensions (RFC 3659), FTPS/TLS (RFC 4217), cross-branch E2E (`FtpServiceBranchE2ETest`)
