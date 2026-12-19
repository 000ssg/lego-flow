# network / ssh — Module-Specific Notes

> **Project-wide conventions**: See [root AGENTS.md](../../AGENTS.md) for requirements documentation, architecture practices, git commit rules, coding conventions, testing practices, JDK 25 features, and dual API design.
>
> This file only covers module-specific details not covered by the root guide.


## Module Purpose

The `ssh` module implements the SSH-2 protocol (RFC 4251-4256) for secure remote access. It provides both client and server implementations with support for key exchange, authentication, channels, port forwarding, SFTP, and SCP, built on the `service` module for TCP transport and `blocks` for data processing primitives.

## Key Interfaces

- `SshClient` -- client with connect, authenticate, session channels, port forwarding, SFTP
- `SshServer` -- server with virtual thread per connection, host keys, authentication context
- `SshTransport` -- binary packet transport layer with cipher/MAC/compression negotiation
- `SshTransportCodec` -- binary packet encoding/decoding per RFC 4253 section 6
- `KexAlgorithm` -- key exchange interface (DH Group14/16, ECDH P-256/384/521, Curve25519)
- `SshCipher` -- cipher interface (AES-CTR 128/192/256, AES-GCM 128/256, ChaCha20-Poly1305)
- `SshMac` -- MAC interface (HMAC-SHA2-256/512, ETM variants)
- `SshChannel` -- abstract channel with window-based flow control
- `SshAgent` -- in-memory SSH agent with identity management and signing
- `SshCertificate` -- OpenSSH certificate parsing, encoding, and validation
- `CertificateHostKeyAlgorithm` -- certificate-based host key algorithm wrapping standard algorithms
- `GssApiAuth` -- GSSAPI "gssapi-with-mic" authentication per RFC 4462
- `SftpClient` / `SftpServer` -- SFTP subsystem version 3
- `ScpClient` / `ScpServer` -- SCP file transfer

## Package Breakdown

| Package | Purpose |
|---------|---------|
| `transport` | Transport layer: version exchange, binary packet codec, message types, sealed packet hierarchy |
| `transport.spi` | Byte-level transport SPI (marker over the service `ByteTransport`); implemented by `InMemorySshTransport` and `PipelineSshTransport` |
| `kex` | Key exchange: DH Group14 (SHA-256), DH Group16 (SHA-512), ECDH P-256/384/521, Curve25519 |
| `cipher` | Encryption: AES-128/192/256-CTR, AES-128/256-GCM, ChaCha20-Poly1305, CipherFactory |
| `mac` | Message authentication: HMAC-SHA2-256/512, ETM variants, MacFactory |
| `compression` | Compression: none, zlib, zlib@openssh.com (delayed) |
| `hostkey` | Host keys: Ed25519, RSA-SHA2-256/512, ECDSA P-256/384, KnownHosts, SshPublicKey, certificate-based (SshCertificate, CertificateHostKeyAlgorithm, CertType) |
| `auth` | Authentication: password, public key, keyboard-interactive, host-based, none, gssapi-with-mic, AuthContext |
| `agent` | SSH agent: in-memory agent (SshAgent), agent protocol messages (SshAgentMessage), codec (SshAgentCodec), agent forwarding channel (AgentForwardingChannel) |
| `connection` | Connection layer: session/direct-tcpip/forwarded/x11 channels, window management, global requests, X11ForwardingConfig |
| `client` | Client API: SshClient, SshClientConfig (builder pattern) |
| `client.service` | Service-branch client: SshClientService, SshClientChannelHandler |
| `server` | Server API: SshServer, SshServerConfig, ShellFactory, CommandFactory, ForwardingFilter |
| `server.service` | Service-branch server: SshServerService, SshServerServiceHandler |
| `sftp` | SFTP subsystem: packet types, codec, file attributes, client, server |
| `scp` | SCP protocol: file upload/download, directory upload |
| `service` | Legacy service-branch client: SshService, SshChannelHandler |

Demo applications (simple connect, terminal, port forwarding, SFTP, SCP, server, `DemoSshAll`) live in the top-level `demos` module (`ssg.legoflow.ssh.demo`), not in this module.

## Transport Branches (DP/DF/service effort)

Both branches share the identical protocol core (`SshTransport` +
`SshClient`/`SshServer`); only where the bytes come from differs:

- **Socket branch** (direct, blocking): `SshClient.connect(host, port)` →
  `new Socket()` → `new SshTransport(socket, false)`. `SshServer.bind` →
  `ServerSocket` accept loop → `new SshTransport(accepted, true)`.
  Interop-verified surface (48/48 matrix, frozen formulae FREEZE-F1..F13).
- **Service branch** (DP/DF/service): the service owns the socket lifecycle —
  non-blocking `SocketChannel`/`ServerSocketChannel` driven by the service
  channel manager's selector → `PipelineByteTransport` (ring buffer) →
  `ByteTransportStreamAdapter` (service module) exposes the transport as
  blocking streams → the same `SshTransport(in, out, closeable, isServer)`
  constructor. Client: `SshClientService` + `SshClientChannelHandler`;
  server: `SshServerService` + `SshServerServiceHandler` over `SshServer`'s
  external-accept surface (`startExternalAccept` /
  `handleExternalConnection` — no server-owned socket). Protocol code never
  touches `SocketChannel`/`Selector`.
- The stream seam's timeout/EOF contract mirrors socket `SO_TIMEOUT`
  (`read` throws `SocketTimeoutException` while open; `-1` only on close),
  so stream-based protocol code treats both branches identically.
- Keep the branches in lockstep: protocol fixes land in the shared core;
  branch-specific changes belong in the `*.service` classes and channel
  handlers only.
- **Idempotent service-branch teardown (D-33)** — `SshClientService` (and
  legacy `SshService`) take a one-shot `AtomicBoolean` claim at the top of
  `doDisconnect`: the channel handler's `onDisconnect` auto-disconnect
  (selector thread) and an explicit `disconnect()` (caller thread) can
  both arrive while the service still reports connected — the explicit
  path closes the very channel whose death triggers the handler. One
  teardown runs; the loser is a no-op, NOT a `StateTransitionException`
  (STOPPED is terminal, so the claim cannot strand a second lifecycle;
  every other invalid transition still throws). Do not re-add a bare
  `isConnected()` guard as the only protection — that is the TOCTOU race.
- E2E tests (self-started in-process counterpart over loopback TCP with the
  production selector): `SshClientServiceEndToEndTest`,
  `SshServerServiceTest`.

## SSH-Specific Coding Conventions

### Protocol Message Types
- Transport (1-21): DISCONNECT, IGNORE, UNIMPLEMENTED, DEBUG, SERVICE_REQUEST, SERVICE_ACCEPT, NEWKEYS
- Key Exchange (20-31): KEXINIT, KEXDH_INIT, KEXDH_REPLY, KEX_ECDH_INIT, KEX_ECDH_REPLY
- Authentication (50-61): USERAUTH_REQUEST, USERAUTH_FAILURE, USERAUTH_SUCCESS, USERAUTH_BANNER
- Connection (80-100): GLOBAL_REQUEST, CHANNEL_OPEN, CHANNEL_DATA, CHANNEL_CLOSE, etc.

### Crypto Primitives
- All crypto uses `java.security`, `javax.crypto`, `java.security.spec` (no third-party crypto)
- Key exchange uses `KeyPairGenerator`, `KeyAgreement`
- Ciphers use `javax.crypto.Cipher` with `AES/CTR/NoPadding`, `AES/GCM/NoPadding`, `ChaCha20`
- MACs use `javax.crypto.Mac` with `HmacSHA256`, `HmacSHA512`
- Signatures use `java.security.Signature` with `SHA256withECDSA`, `Ed25519`, `SHA256withRSA`

### Window Management
- Default window size: 2 MB
- Default max packet size: 32 KB
- AtomicLong for window counters; ReentrantLock/Condition for blocking remote-window waits (signaled by WINDOW_ADJUST)
- Outgoing CHANNEL_DATA is fragmented to the peer's max packet size (from CHANNEL_OPEN_CONFIRMATION)
- Auto-adjust when local window falls below a quarter (25%) of initial size

### Sealed Interface Pattern
- `SshPacket` -- sealed interface with 31 inner record implementations (all in transport package)
- `SftpPacket` -- sealed interface with 27 inner record implementations
- `AuthResult` -- sealed interface with Success, Failure, Continuation variants
- `KexInit` is a separate record (not part of SshPacket due to cross-package sealed restriction)

## Testing Practices

- Unit tests for every crypto component: encrypt/decrypt roundtrip, property verification, plus **golden vectors** pinned to captured OpenSSH bytes (round-trip tests alone cannot catch wire-layout bugs)
- Key exchange tests: shared secret agreement between client/server instances
- Codec tests: encode/decode roundtrip for transport and SFTP packets
- Factory tests: algorithm creation, supported/unsupported checks
- Config tests: builder defaults, custom values, immutability
- SCP server tests: sink/source with actual file I/O via @TempDir
- SCP client E2E: `ScpClientE2ETest` drives the whole client state machine
  (C/T/D/E headers, ACKs, trailing NUL) against a self-started loopback
  `SshServer` whose exec dispatch turns `scp -t/-f/-rt` into `ScpServer`
  handlers. Two protocols to keep in lockstep: the direction flag is a
  per-token character (`t` sink, `f` source — combined forms like `-rt`
  must parse), and the server error response is a RAW leading byte 1/2
  — check it before any `String.trim()` (trim strips U+0001).
- Agent-forwarding channel tests need the peer's channel window set
  (`windowManager().setRemoteWindow(…)` — what CHANNEL_OPEN_CONFIRMATION
  carries); with the zero initial remote window `sendData` blocks on the
  30 s window deadline and fails silently through the LOG.warn arm.
- **D-41 contract suites** — the wire-contract pins, all against
  self-started loopback servers or hand-rolled spec data:
  `SshTransportCodecCipherModesTest` (one wire-layout pin per
  cipher/MAC mode: legacy CTR+HMAC [length encrypted, MAC over cleartext],
  ETM [length clear, MAC over seq‖len‖ct], AES-GCM [length clear as AAD],
  ChaCha20-Poly1305 [length field ciphertext], no-cipher KEX phase,
  strict-KEX fixed size + error arms), `ScpClientE2ETest` (pins the
  SCP wire contract: D/E directory sink, RAW error byte before
  `String.trim()`, combined-flag dispatch),
  `AgentForwardingChannelE2ETest`, `EcdhExchangeHashTest` (P-256/384/521
  exchange hashes recomputed independently inside the test
  per the FREEZE-F4 layout), `SshDisconnectReasonTest`,
  `SshCipherDefaultsTest`, `PublicKeyAuthTest` (RFC 4252 §7 sign
  data verified with JCA against an independently rebuilt buffer),
  `AuthBannerWireTest`, `BaseCtrEdgeTest`,
  `ChaCha20Poly1305EdgeTest` (RFC 8439 §2.3.2 block golden vector).
- Unit tests use loopback or in-memory constructs (no external SSH server required); the single exception is `SshOpenSshClientInteropTest`, which is assumption-gated on a live OpenSSH sshd (`interop.sshd.port`, default 2222) and skipped when absent
- Gradle project: the suite runs as `./gradlew :lego-flow-ssh:test` —
  the Gradle project is `lego-flow-ssh`, mapped to `network/ssh` in
  settings.gradle.kts; `:network:ssh` is a Maven-style path that does not
  resolve in Gradle. It includes the service-branch E2E tests and the
  `transport-eval`-tagged A/B harness (`TransportEvaluationTest`).
- **Eval deadline is a hang detector** — `TransportEvaluationTest`'s
  per-exchange `EXCHANGE_DEADLINE_MS` is 60 s, not a rate limit: a healthy
  loopback exchange (fresh kex + exec + verified read-back) is well under
  1 s, while whole-JVM stalls under loaded CI runners can exceed 15 s.
  The class-level `@Timeout(300)` still catches a genuinely hung
  exchange. Never "tighten" it back toward the round-trip latency.
- **The suite runs outside the per-platform CI matrix** (D-33): excluded
  from the matrix (`-x :lego-flow-ssh:test`) and run per-PR in the
  dedicated `ssh-tests` job (single ubuntu runner — no full-graph load, in
  parallel with the matrix so it adds no wall time). No separate schedule;
  cross-platform ssh is covered by the opt-in `ssh-interop` job.

## Interop Scope

CI (the `ssh-interop` job, `run-interop` label) covers lego-flow in **both
roles** against both reference stacks: lego client → OpenSSH 8.9p1
(`SshOpenSshClientInteropTest`), OpenSSH CLI → lego server, lego client →
MINA server, MINA client → lego server (the latter three are the
`interop-ssh` tag in `interop-tests`). All other SSH combinations are
local-only periodic verification — the full command table lives in
[`interop-tests/doc/ci-groups.md`](../../interop-tests/doc/ci-groups.md).

## Frozen Wire-Format Registry (READ BEFORE CHANGING PROTOCOL CODE)

Every proven protocol formula (AEAD padding, AES-GCM nonce, AES-CTR counter
placement, chacha20-poly1305 nonce layout, KEX message numbers, KEXINIT
padding, exec exit-status ordering, ...) is frozen in the FREEZE registry
(`doc/plans/claude-fixes/WIP.md`, FREEZE-F1..F13); the canonical
verified-fix list is [FINDINGS.md](FINDINGS.md).
The root-cause analysis and the guardrails are documented in
[`interop-tests/doc/CYCLING_PREVENTION.md`](../../interop-tests/doc/CYCLING_PREVENTION.md).
Changing a frozen formula requires new capture evidence **and** a registry
update.
