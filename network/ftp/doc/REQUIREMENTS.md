# FTP Module Requirements

## Initial Implementation

### Original Request
> Create the FTP module implementing FTP (RFC 959) and FTPS (RFC 4217) protocols from scratch. Both client and server implementations. SFTP is NOT part of this module.

### Reformulated Requirements
1. Protocol layer: enum of all FTP commands (RFC 959 + extensions), reply codes (110-553), transfer types (ASCII/BINARY/EBCDIC), structure (FILE/RECORD/PAGE), mode (STREAM/BLOCK/COMPRESSED), text-based codec (CRLF terminated)
2. Data connections: active mode (PORT/EPRT), passive mode (PASV/EPSV), data transfer with ASCII CRLF conversion and binary pass-through
3. FTPS security: TLS configuration (keystore, truststore), AUTH TLS/SSL, PBSZ/PROT commands, implicit (port 990) and explicit (port 21) modes
4. FTP client: connect/disconnect, login, directory operations, file transfers, listing parsers (Unix ls -l, Windows DIR, MLSD RFC 3659)
5. FTP server: virtual threads for concurrent connections, pluggable filesystem (local with chroot, in-memory), configurable authentication, session management
6. Demos: client, server, FTPS, file transfer, virtual filesystem
7. Tests: 150+ tests covering protocol, data, security, client, server, and integration

### Final Design Decisions
- Text-based protocol codec using BufferedReader/OutputStream for control channel
- Separate DataConnection interface with Active/Passive implementations
- FtpFileSystem interface allowing pluggable storage backends
- FtpAuthenticator as @FunctionalInterface for flexible authentication
- Builder pattern for all configuration classes
- Virtual threads for server connection handling
- In-memory filesystem for testing (no external FTP server required)
- MLSD parser following RFC 3659 machine-readable format exactly
- FtpListParser handling both Unix ls -l and Windows DIR formats

### Implementation Details
- 6 packages: protocol, data, security, client, server, demo
- 28 source files
- 16 test files
- 150+ individual tests

### Test Coverage
- Protocol: command parsing, reply encoding/decoding, codec round-trips
- Data: PORT/EPRT/PASV/EPSV formatting, ASCII/binary transfers
- Security: PBSZ/PROT handling, TLS config, SSL context creation
- Client: full integration tests against embedded server
- Server: connection handling, command processing, session management
- Filesystem: local (with chroot enforcement), in-memory operations
- Demos: all demos run as functional tests
- Integration: client-server workflows, concurrent clients, file integrity

## 2026-12-06: enforce_dpdf Phase 4 — transport-agnostic core, dual-channel service branch, A/B decision

### Request
Unify the module on the DP/DF/service paradigm (enforce_dpdf effort):
keep the direct-socket branch only where a measured performance/resource
delta justifies it; provide layered tests for both transport branches.

### Change
- Transport SPI repair: package typo fixed, `InMemoryFtpTransport` on the
  four-queue pair, dead `FtpTransportStreamAdapter` removed (the service
  module's `ByteTransportStreamAdapter` is the single stream view)
- `DataConnection`/`DataConnectionSource` SPI: the listener binds in the
  constructor (`localPort()` advertiseable immediately — fixes the
  active-mode TOCTOU rebind race); socket implementations unchanged on
  the wire
- `FtpControlLoop` extraction: the transport-agnostic server core
  (greeting, command dispatch, data transfers) shared by both branches
- Manager auxiliary-channel registration: per-transfer data channels ride
  the owner service's pipeline without occupying the 1:1 primary slots
- Service branch: `FtpClientService`/`FtpServerService` rebuilt —
  control channel on the primary slot, `FtpServiceDataHandler` +
  `ServiceDataConnectionSource` for per-transfer auxiliary data channels
  (connect-side bridge; listener-side pending accept keyed by bound
  port), `FtpServerServiceHandler` with idempotent per-client state
- Channel-identity discipline: control-side handlers bound to their
  channel(s) — the pipeline fires every event at every handler
- Cross-branch E2E: `FtpServiceBranchE2ETest` (6 tests, both directions +
  service↔service, passive + active)
- A/B evaluation: `TransportEvaluationTest` (tag `transport-eval`) —
  socket 5341.68 vs service 432.99 exchanges/s (Δ −91.9%), p99 0.30 vs
  60.75 ms, resource deltas ≈ 0 → **decision: keep both branches**
  (socket = high-rate alternative, service = unified default)
- Service-branch FTPS recorded as the follow-up via the service module's
  shared TLS data filter (mid-stream control-pipeline insert)

### Verification
- `:lego-flow-ftp:test` 542 green (37 test files; was 386 tests /
  27 files pre-effort)
- Shared-code regression (service transport short-read fix): service 381,
  ssh 872, dns 442, syslog 154 green

## 2026-12-12: Bounded data-socket reads (D-47, CI run 132357596061)

### Background
CI run 132357596061 (first post-D-45 run): the Test (ubuntu, b) job was killed when `FtpServiceBranchE2ETest.testSocketClientAgainstServiceServerActive` hung 40 minutes. The 45-min watchdog thread dump shows the client pinned in an unbounded `DataTransfer.receiveBinary` data-socket read while the service-branch server had died mid-transfer (its `selector-loop` virtual thread absent from the dump — a non-IOException escaping `dispatchKey` kills the loop silently), leaving the data socket open with no EOF. The data socket had never been given a read timeout (only the accept/connect phases were bounded), and JUnit's same-thread `@Timeout(300)` cannot interrupt a native socket read.

### Changes
- `ActiveDataConnection` / `PassiveDataConnection`: `open()` now sets `SO_TIMEOUT` on the accepted/connected data socket — default 30 s (`DEFAULT_READ_TIMEOUT_MS`, the D-38 load-tolerance scale), per-read inactivity cap (a flowing transfer never trips it); a dead or silent peer fails the transfer with `SocketTimeoutException` instead of pinning the thread. New 4-arg constructor takes the cap (positive, validated); the existing 3-arg constructor delegates with the default.
- `DataConnectionReadTimeoutTest` (6 tests): silent-peer SOTE on all four sides (client/server × active/passive, short 200 ms cap in the tests), flowing-data-then-silence (byte delivered, next read fails at the cap), non-positive cap rejected.

### Verification
- `DataConnectionReadTimeoutTest` 6/6, `FtpServiceBranchE2ETest` 6/6, full `:lego-flow-ftp` suite 548/0 (was 542).
- The E2E class javadoc's claimed "data read 30 s" budget now exists; the 90 s control-read detector and 300 s class backstop are unchanged.

## 2026-12-15: opt_2 P0-2 — no-timeout select wiring in the A/B eval

### Background
The service-branch A/B p99 was tail-dominated (57.04 ms baseline ≈ the bounded select poll window plus the per-exchange data-connect round trip). The service module's P0-2 change made the no-timeout select mode the data-selection default; the eval now runs that mode.

### Changes
- **`TransportEvaluationTest`** — the service-branch channel manager is built with `SelectableChannelManager.NO_TIMEOUT_SELECT` (unbounded `select()` + the 1 s backstop scheduler) instead of the bounded 50 ms poll; the baseline (bounded) medians stay recorded in the opt_2 WIP ledger as the before-rows.

### Verification
- A/B re-run (5 runs + warmup): service **1696.41 exchanges/s** (baseline 419.43, 4×), p50 0.52 ms, **p99 1.55 ms** (baseline 57.04 — out of the per-exchange data-connect tail); socket branch unchanged code path (2360.88 ex/s this run vs 2683.59 baseline — machine noise).
- `./gradlew :lego-flow-ftp:test` — 548 tests, 0 failures; re-verified in the 7-module parallel suite after the P0-2 change.

See doc/plans/opt_2/WIP.md (Phase 1, O2-7).

## 2026-12-15: opt_2 P2-9 — branch scoping guidance in USAGE.md

### Background
The enforce_dpdf D-20 A/B verdict (keep both branches; service-branch p99 0.30 → 60.75 ms over the 300 NLST round trips) is recorded in `doc/USAGE.md`'s branch-status line, but the guidance sentence doc/PERFORMANCE_IMPROVEMENTS_2.md §3 P2-9 asks for — which workloads should select which branch — was missing.

### Changes
- `doc/USAGE.md` branch-status line: appended — the service branch remains the unified default; high-rate LIST/NLST workloads should select the socket branch, revisit only if a data-connection reuse protocol (EPSV long-lived) appears.

### Verification
- Scoping decision, logged in the opt_2 effort context; no code or test change.

See doc/plans/opt_2/WIP.md (Phase 9, O2-17).

## 2026-12-17: Documentation re-scope (root AGENTS.md "Documentation Scoping")

- `AGENTS.md` — volatile per-commit info removed (test count); the count lives in the `README.md` Tests badge, run history in this document.

## 2026-12-18: docs — badge sync

- `README.md` — the missing Tests badge added.

## 2026-12-23: interops-ext — passive data-connection ordering fix (vsftpd interop deadlock) + FEAT-based `supports()`

### Background
FtpInteropTest against the pinned vsftpd 3.0.5 reference (CI 138384964604 + local re-runs): NLST/LIST/FEAT timed out at 30 s and the control channel desynced (a stale 211 reply read as the PASV answer). Root cause (evidence: live A/B + container pcap + the ftplib reference source): vsftpd 3.0.5 — the newest vsftpd both ubuntu:22.04 and ubuntu:24.04 ship (apt-cache verified) — waits for the client's passive data connection BEFORE answering 150 to ANY data command (LIST/NLST/MLSD/RETR/STOR). A 150-first passive client (the old `transferData` order) deadlocks: the client waits for 150, the server waits for the data connection; after the server's data-connection deadline it answers 425. Verified live, repeatedly: preconnected data socket → 150 in 0.00 s; 150-first → no 150. The Python ftplib reference follows the same order in `ntransfercmd` (PASV → data connect → command).

### Changes
- `FtpClient.transferData` — passive mode opens the data connection BEFORE the transfer command; active mode keeps 150-first (the server initiates the data connection only after PORT + command — an early client-side accept would be the symmetric deadlock; the active E2E tests pin it).
- `FtpClient.supports(feature)` — FEAT-based capability predicate (case-insensitive startsWith on the advertised set); the adaptation primitive for limited servers (vsftpd 3.0.5 advertises EPRT/EPSV/MDTM/PASV/REST STREAM/SIZE/TVFS — no MLSD).
- `FtpClientTest` — `testFeaturesReportsServerExtensions` (multi-line 211 parse against the in-repo server: header/trailer/leading-space handling) + `testSupportsGatesOnAdvertisedSet` (positive + case-insensitive + negative arms).
- `doc/ARCHITECTURE.md` — design decision §8 (passive data-connection ordering: mechanism + invariant).
- `doc/specs/` — local copies of RFC 959 (ietf.org copy incl. the errata appendix: FEAT/EPSV) + RFC 3659, with source URLs.

### Verification
- `./gradlew :lego-flow-ftp:test` — 550 tests, 0 failures (the global-ordering first attempt broke the 3 active-mode E2E tests — caught locally before any interop run; the passive-only guard is the final shape).
- `interop-filetransfer` group against the live references: 39 tests, 0 failures, 1 skip (MLSD — capability-gated, interop-tests entry) — result XML verified.

## 2026-12-25: Docs audit — README Tests badge 548 → 550 + specs/README current-state compliance

- The README Tests badge lagged the two tests `1f4e6cc6` (the CI 138384964604 fix) added to `FtpClientTest` — that commit recorded "550/550" in its message but did not update the shield. Full-suite XML reconciliation (local `./gradlew test`): 550 tests, 0 failures.
- `doc/specs/README.md` — removed the fetch date ("fetched 2026-12-23"): current-state docs carry no dates (strict rule); the source URLs remain the provenance.

## 2026-12-30: doc/specs pin — spec pin completed (RFC 2389/2428/4217) (task #48)

doc/specs: RFC 2389 (FEAT), RFC 2428 (EPRT/EPSV), RFC 4217 (FTPS) added to the existing RFC 959/3659 pins. README.md Documentation section + doc/COMPLIANCE.md now reference doc/specs (project-wide doc/specs rule, root AGENTS.md).
