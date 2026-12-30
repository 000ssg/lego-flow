# SSH Module -- Requirements

## Initial Implementation (2026-06-26)

### Original Request
> Create a complete SSH module implementing SSH-2 protocol (RFC 4251-4256) from scratch with 17 major areas: transport layer, key exchange (6 algorithms), encryption (6 ciphers), MAC (4 algorithms), compression (3 types), host keys (5 algorithms + utilities), authentication (5 methods + context), connection layer, client API, server API, SFTP subsystem, SCP, demos, 200+ tests, and documentation.

### Reformulated Requirements

1. Full SSH-2 binary packet transport per RFC 4253 section 6
2. Version exchange per RFC 4253 section 4.2
3. Algorithm negotiation via KEXINIT messages per RFC 4253 section 7.1
4. Six key exchange algorithms: DH Group14 (SHA-256), DH Group16 (SHA-512), ECDH P-256/384/521 (RFC 5656), Curve25519 (RFC 8731)
5. Six symmetric ciphers: AES-128/192/256-CTR, AES-128/256-GCM, ChaCha20-Poly1305
6. Four MAC algorithms: HMAC-SHA2-256/512, with ETM variants
7. Three compression modes: none, zlib, zlib@openssh.com (delayed)
8. Five host key algorithms: Ed25519, ECDSA P-256/384, RSA-SHA2-256/512
9. Host key utilities: SshPublicKey (authorized_keys format, fingerprint), SshKeyPair, KnownHosts
10. Five authentication methods: password, public key, keyboard-interactive, host-based, none
11. Server-side AuthContext with password/public key validators
12. Channel multiplexing with window-based flow control (session, direct-tcpip, forwarded-tcpip)
13. Client API with builder-pattern configuration
14. Server API with virtual threads and configurable factories
15. SFTP v3 subsystem client and server
16. SCP client and server
17. Six demo applications
18. 200+ tests covering all components
19. All crypto via standard JCA/JCE (no third-party libraries)
20. Follow existing project patterns (sealed interfaces, records, enums with fromCode/toCode, factories, builders)

### Final Design Decisions

- **Sealed interface for SshPacket**: All 30 transport-level message types as inner records. KexInit kept as separate record due to Java's cross-package sealed restriction.
- **Factory pattern for algorithms**: CipherFactory, MacFactory, HostKeyFactory with create(), isSupported(), supportedAlgorithms() methods.
- **Builder pattern for configs**: SshClientConfig.Builder and SshServerConfig.Builder with sensible defaults.
- **Window management**: AtomicLong-based thread-safe window tracking with auto-adjust threshold at 50%.
- **Virtual threads for server**: Executors.newVirtualThreadPerTaskExecutor() for connection handling.
- **SFTP sealed interface**: 25 packet types as inner records of SftpPacket sealed interface.
- **Standard JCA crypto**: KeyPairGenerator, KeyAgreement, Cipher, Mac, Signature, MessageDigest.

### Implementation Details

**Source files**: 81 Java files across 13 packages
**Test files**: 22 test classes with 319 test methods
**Packages**: transport, kex, cipher, mac, compression, hostkey, auth, connection, client, server, sftp, scp, demo

## SSH Interop Full Matrix (2026-12-04)

### Request

Run the complete SSH client/server interop matrix (lego-flow, OpenSSH 8.9p1, Apache MINA sshd 2.14.0) in all directions; fix every lego-flow-side bug found; deliver the compatibility matrix.

### Fixed in this round

- **AES-CTR counter reset** (`BaseCtr`): SunJCE `doFinal()` resets the CTR counter, so a long-lived `Cipher` re-encrypted every packet after the first with counter 0. Now every encrypt/decrypt re-inits the engine from the explicitly tracked counter (low 64 bits — the OpenSSL EVP convention OpenSSH and MINA use). `decrypt(empty)` returns an empty array, never null (16-byte legacy packets have an empty "rest" half).
- **Legacy-mode packet sizing probe** (`SshTransportCodec.headerPacketLength`): the first 4 bytes of a legacy packet are ciphertext; the probe cipher must start at the live decode cipher's CURRENT counter (`BaseCtr.currentIv()`), not the base IV — the old counter-0 probe garbled every legacy packet after the first.
- **Client config ignored**: `SshClient.connect()` built KEXINIT from a hardcoded `defaultKexInit()`, silently ignoring pinned ciphers/MACs/kex from `SshClientConfig`. Now `KexInit.clientKexInit(...)` wires the configured lists.
- **Client advertised unverifiable host keys**: the default host-key list included ECDSA, which `HostKeyAlgorithm.create()` cannot verify → "Unsupported host key algorithm" the moment a server picked ECDSA. Defaults now honestly list ssh-ed25519, rsa-sha2-512, rsa-sha2-256.
- All temporary interop diagnostics removed from `SshTransport`/`SshTransportCodec`/`ChaCha20Poly1305`.

### Verification

- Full 48-cell interop matrix green on the final build: OpenSSH client → lego server (9), lego client → OpenSSH server (13), lego client → MINA server (9), lego client → lego server (9), MINA client → lego server (7), OpenSSH client → lego server with rsa-sha2-256 host key (1)
- `mvn test -pl network/ssh`: **861 tests, 0 failures, 0 errors, 0 skipped** (includes `SshOpenSshClientInteropTest` 30/30 against the live OpenSSH 8.9p1 container)
- Freeze entries FREEZE-F10..F13 in `doc/plans/claude-fixes/WIP.md`; `FINDINGS.md` re-baselined as the verified-fix registry

### Test Coverage

- Transport: 60 tests (version, message types, codec, packets)
- Key exchange: 36 tests (DH Group14/16, ECDH, Curve25519, KexInit)
- Cipher: 14 tests (all ciphers, factory)
- MAC: 14 tests (all MACs, factory)
- Compression: 13 tests (none, zlib, delayed zlib)
- Host keys: 35 tests (all algorithms, public key utilities, known hosts)
- Auth: 23 tests (all methods, context, banner)
- Connection: 13 tests (window manager, channel requests, global requests)
- Client: 27 tests (config builder, client lifecycle)
- Server: 30 tests (config builder, server lifecycle, forwarding filter)
- SFTP: 42 tests (packet types, status codes, file attributes, codec)
- SCP: 7 tests (server sink/source, file I/O)
- **Total: 319 tests, all passing**

## Interop CI Scope + Doc Hygiene (2026-12-04)

### Requirements
- CI must cover lego-flow as client AND server against OpenSSH and MINA
  (4 cells in the `ssh-interop` job); all other SSH combinations are
  documented local-only periodic verification
- Remove cycling-era tracking/analysis docs (conflicting claims, retracted
  formulae) so only the current-state registry remains

### Design Decisions
- Cell 1 = this module's `SshOpenSshClientInteropTest` (30 tests,
  assumption-gated), run by the `ssh-interop` CI job via
  `./gradlew :network:ssh:test --tests "ssg.legoflow.ssh.SshOpenSshClientInteropTest"`
- Cells 2-4 live in `interop-tests` (tag `interop-ssh`): OpenSSH CLI → lego
  (pubkey, in-process server, port 0), lego → MINA (in-process), MINA → lego
  (in-process)
- Local-only: MINA↔OpenSSH (`SshOpenSShInteropTest` 21 + `SshAesGcmInteropTest`
  1, both now assumption-gated), lego↔lego (in-process unit tests), 48-cell
  matrix (`interop-tests/scripts/ssh-interop.sh`)
- Deleted 10 cycling-era artifacts: REVIEW_DECISIONS.md,
  SSH-REVIEW-DECISIONS.md, SSH_IMPLEMENTATION_ANALYSIS.md,
  SSH_INTEROP_FAILURE_ANALYSIS.md, SSH_INTEROP_TEST_REPORT.md, WIP.md (root —
  contained retracted 384-byte-padding and be32-GCM-nonce claims),
  doc/MINA_CHACHA20_INTEROP_NOTES.md, doc/SSH_CHACHA20_INTEROP_FAILURE.md,
  doc/WHY_REFERENCE_IMPLEMENTATIONS_WERE_REQUIRED.md, and the leaked
  org/apache/sshd/common/signature/BuiltinSignatures.class
- AGENTS.md updated: interop scope, freeze-registry pointer
  (canonical registry `FINDINGS.md` + FREEZE registry in
  `doc/plans/claude-fixes/WIP.md`), test count 874

### Verification
- `./gradlew :network:ssh:test` — 874 tests, 0 failures (cell 1 skipped
  locally without the docker sshd; runs in CI where the container is up)
- `./gradlew :interop-tests:test -PskipInteropTests=false -Pinterop.group=interop-ssh`
  — cells 2-4: 13/13 PASS

---

## 2026-12-08: CI run 130048558049 fix (WIP.md D-33) — idempotent service-branch teardown, 60 s eval exchange deadline, suite isolated from the per-platform CI matrix

### Context
CI run 130048558049 (macos-latest) failed `SshClientServiceEndToEndTest.
testServiceBranchConnectsAuthenticatesAndExecs` with a
`StateTransitionException` — a GENUINE RACE, not a load stall:
`SshClientChannelHandler.onDisconnect` (selector thread) auto-disconnects
the service, and an explicit `disconnect()` closes the very channel whose
death triggers the handler, so both threads pass the `isConnected()`
TOCTOU guard and race to `transitionTo(STOPPED)`; the loser throws
(STOPPED → STOPPED). Load only flips which thread wins. Additionally
`TransportEvaluationTest.evalSocketBranch/evalServiceBranch` exhausted
their 15 s per-exchange deadline under whole-JVM stalls, and the ssh
suite kept flaking the per-platform full-graph `--parallel` runs.

### Change
- **`SshClientService`** — idempotent teardown: a one-shot `AtomicBoolean`
  claim at the top of `doDisconnect`; the racing disconnect is a no-op,
  not an exception (STOPPED is terminal in the state machine, so the
  claim cannot strand a second lifecycle; every other invalid transition
  still throws). The same claim was applied to `SshService` (legacy).
- **`TransportEvaluationTest`** — per-exchange deadline 15 s → 60 s
  (`EXCHANGE_DEADLINE_MS`) — a hang detector, not a rate limiter; the
  class-level `@Timeout(300)` still catches a genuinely hung exchange.
- **CI** — `:lego-flow-ssh:test` is excluded from the per-platform
  matrix (`-x`, the suite is a duration outlier and flaked under the
  full-graph `--parallel` load) and runs per-PR in the dedicated
  `ssh-tests` job (single ubuntu runner, the shape of the
  `protocol-tests` jobs — in parallel with the matrix, so it adds no wall
  time; no separate schedule). Cross-platform ssh is covered by the
  opt-in `ssh-interop` job.

### Verification
- `./gradlew :lego-flow-ssh:test` — 872 tests, 0 failures (33 skips =
  OpenSSH interop, no local sshd)

See WIP.md D-33.

---

## 2026-12-15: D-16 accept-path race — idempotent per-channel transport creation (opt_2 WIP O2-11)

### Background
The manager's accept path is not ordered with the first read (enforce_dpdf WIP D-16): the accepted channel is registered and the selector woken **before** `fireConnect` runs, so a fast client's first bytes can be dispatched as `onRead` before `onConnect` creates the per-channel transport. The dns one-shot TC→TCP path hit exactly this in the opt_2 Phase 3 full-suite regression (opt_2 WIP O2-11) and dropped the bytes on the null map lookup; `SshServerServiceHandler` carried the same `get()` + drop shape.

### Changes
- **`SshServerServiceHandler`** — the per-channel `PipelineByteTransport` is created through `transportByChannel.computeIfAbsent(channel, PipelineByteTransport::new)` from **both** `onConnect` and `onRead`: whichever event wins the race, the transport exists exactly once and the early read is buffered, not dropped.

### Verification
- `./gradlew :lego-flow-ssh:test --rerun` — 940 tests, 0 failures (33 skips = OpenSSH interop, no local sshd). D-16 battery: dns 520 / ssh 940 / amqp 446 / stomp 258 / kafka 1321 / mqtt 363 — 0 failures.

See doc/plans/opt_2/WIP.md (O2-11) and service `doc/ARCHITECTURE.md` § "Accept Path Contract (D-16)".

## 2026-12-17: docs — mermaid node label quoting (doc/ARCHITECTURE.md)

### Changes
- `doc/ARCHITECTURE.md` — the transport-branch diagram's `P[Protocol core: KEX, auth, connection, channels]` label is quoted (`P["Protocol core: …"]`) — an unquoted colon in a node label breaks GitHub's mermaid rendering.

### Verification
- Repo-wide mermaid scan (unquoted special-char node labels across all mermaid blocks) — 0 remaining.

## 2026-12-17: Documentation re-scope (root AGENTS.md "Documentation Scoping")

- `AGENTS.md` — volatile per-commit info removed (test count; per-suite counts in the D-41 contract-suite bullet; the Gradle-project path line; the module line-coverage-floor line); the count lives in the `README.md` Tests badge, run history in this document.

## 2026-12-18: docs — code-vs-doc verification sweep

- `doc/ARCHITECTURE.md` — the version string is `SSH-2.0-legoflow_1.0`; the SFTP packet permits 27 record types; auth failure counting is a `ConcurrentHashMap` with atomic merge (not a ReentrantLock).
- `AGENTS.md` — the window-adjust threshold is a quarter (25%) of the window; the package table gained the `transport.spi` and `service` rows.
- `README.md` — the `lego-flow-gssapi` dependency + the `service/` package line added to the module tree.

## 2026-12-18: legacy SshService E2E — first service-branch lifecycle test (coverage lift)

### Background
The legacy `SshService` (package `service`) had no test that drove the
service-branch lifecycle: `SshServiceTest` covers pre-connect state only.
Module line coverage sat at 81.42 % (CI fail-run 135790202944 gate), with
the legacy service class (≈81 lines) and `SshChannelHandler` (≈28 lines)
the largest uncovered surface. The coverage-variance effort
(doc/plans/coverage/WIP_COVERAGE.md) lifts it with a deterministic E2E
rather than more unit tests.

### Changes
- **`SshServiceEndToEndTest`** (new, 2 tests) — `testServiceBranchConnectsAuthenticatesAndExecs`:
  full handshake (version exchange, KEXINIT + ECDH, password authentication,
  ssh-connection accept) through the production `SelectableChannelManager`
  selector against an in-process `SshServer`, then a raw-payload
  CHANNEL_OPEN + exec round trip with the exec output pumped back through
  `consume()` and the channel-data handler; `testPreConnectBranches`: the
  pre-connect no-throw / guard arms incl. the handler fallback arms.

### Verification
- `./gradlew :lego-flow-ssh:test` — 942 tests, 0 failures (33 skips =
  OpenSSH interop, no local sshd); the E2E completes in ~0.3 s.
- Line coverage 81.42 % → 83.29 % (4702/5645) with `-PenableCoverage=true`.

### Diagnosis note (no production change)
The first draft of the E2E starved its 30 s pump deterministically. The
root cause was in the new test's CHANNEL_DATA parse (the packet layout is
[1B type][4B channel][4B length][data]; the lambda misaligned both reads by
1 byte, threw on the first data packet, and the pump's `ssh.error` stash
masked it). A diagnostic pass (slf4j-simple debug + netstat kernel-queue
polling + `connectionCount` polling) confirmed the production service
branch, channel manager, and server all behaved correctly — including that
`jstack` on JDK 25/macOS does not list virtual threads, which had voided an
earlier "threads vanished" hypothesis. No protocol or service code was
changed; the frozen FREEZE-F1..F13 registry is untouched.

## 2026-12-30: Documentation audit (task #27, S1) — host-based + keyboard-interactive lines demoted; Known Limitations section added

- **host-based (§9)**: was ✅ "AuthTest" — but `HostBasedAuth` is message-level
  only (encoding + sign-data, `HostBasedAuthTest`); the client sends it via the
  generic `authenticate` dispatch, and the SERVER has no `hostbased` branch
  (`SshServer` answers USERAUTH_FAILURE). Line → ⚠️ Partial with the mechanism.
- **keyboard-interactive**: the matrix had NO row. The client
  `KeyboardInteractiveAuth` request encoding is real
  (`KeyboardInteractiveAuthTest`), but the INFO_REQUEST (50) → INFO_RESPONSE
  round trip is NOT implemented (the client maps message 50 to a `Failure`;
  the server always answers USERAUTH_FAILURE). New ⚠️ Partial row.
- publickey/password verification refs strengthened to the D-41 wire-contract
  pins (`PublicKeyAuthTest`, `PasswordAuthTest`) + the interop matrix.
- Known Limitations section added (kbint + hostbased).
- Source audit (task #46): `SshClientService.createChannelHandler` javadoc said
  "returns a placeholder" before connect — the code THROWS
  IllegalStateException; javadoc corrected to "fails loudly".

## 2026-12-30: doc/specs pin — doc/rfcs → doc/specs converted; spec pin completed (task #48)

doc/rfcs renamed to doc/specs; doc/specs/README.md rewritten to the canonical format; RFC 4251/4462/8268/8332/8709 + SFTP draft-ietf-secsh-filexfer-13 added (the datatracker HTML — the ietf.org .txt 404s); the RFC 8701 not-implemented warning stays. README.md Documentation section + doc/COMPLIANCE.md now reference doc/specs (project-wide doc/specs rule, root AGENTS.md).
