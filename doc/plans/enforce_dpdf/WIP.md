# Enforce DP/DF/service — Working State

**Single source of truth** for the effort planned in [PLAN.md](PLAN.md).
Decisions and measurements land here first; module docs and
`doc/REQUIREMENTS.md` are updated in the same commit as each phase.

Status legend: ⬜ open · 🟦 in progress · ✅ done · ⛔ blocked

## Decisions log

| # | Date | Decision | Evidence |
|---|------|----------|----------|
| D-1 | 2026-12-05 | Coverage Gate failure (CI 128551267005) is a test race, not a coverage regression: `SessionExpiryTest.testCleanSessionRemovedOnDisconnect` polled the connected-client registry and hard-asserted session removal the instant after, racing the broker's two-step removal; also the poll's `waitForCondition` return value (met / timed out) was ignored. Fixed: broker now removes the clean session *before* leaving the registry, both removals conditional on the exact conn/session (same-ID reconnect safe); test polls both states with asserted budgets. Verified: mqtt suite green (Gradle) + 25/25 stress runs of the test. | `/tmp/ci-128551267005` logs (job 5, line ~520); `messaging/mqtt/.../MqttBroker.java` `disconnectClient`; `messaging/mqtt/.../SessionExpiryTest.java` |
| D-2 | 2026-12-05 | Direct-socket branch is "reasonable" only on measured perf/resource grounds (thresholds in PLAN.md §2); negligible delta ⇒ service branch becomes the sole implementation. | owner directive 2026-12-05 |
| D-3 | 2026-12-05 | Evaluation harness = tagged `TransportEvaluationTest` per module, runs in the normal suite, greppable `EVAL` lines, excludable by tag if CI budget demands. | PLAN.md §4 |

## Measurement tables

Format: `module | branch | commit | machine | runs | throughput | p50 | p99 | vthreads | os_threads | heap_delta`
(One row-set per A/B pair. Filled in Phase 1+.)

*pending — Phase 1 (ssh) first*

## Phase checklist

- ✅ **Phase 0 — foundations** (2026-12-05)
  - ✅ Coverage-gate issue diagnosed + fixed (D-1)
  - ✅ Survey of direct-socket usage across all protocol modules (PLAN.md §6; 18 modules with socket branches, 0 `Selector`/`SocketChannel` users)
  - ✅ PLAN.md + WIP.md written
- 🟦 **Phase 1 — network/ssh** (reference module)
  - ✅ 1.1 characterize (2026-12-05) — findings:
    - **Socket branch (production, interop-verified)**: `SshClient.connect` does
      `new Socket()` + bounded connect (`config.connectTimeout`) + `setSoTimeout`
      → `new SshTransport(socket, false)`; version exchange → KEXINIT → KEX →
      service request; post-auth virtual reader thread for connection-layer
      packets. `SshServer`: `new ServerSocket()` → accept loop on virtual
      executor → `new SshTransport(accepted, true)` per connection.
    - **`SshTransport` (976 lines)**: I/O is exclusively via
      `InputStream in / OutputStream out` (lines 48–49, 99–100) — the socket
      only provides streams + close. All framing/MAC/cipher/KEX state (and the
      frozen surface FREEZE-F1..F13) lives in this class.
    - **Service branch as-is is a wrapper, not a DataChannel branch**:
      `SshClientService` (84 l) wraps `SshClient`; `SshService` (314 l) creates
      its *own* `new SshTransport(socket, false)` (line 66) + `SshChannelHandler`
      — a lifecycle facade, still raw-socket underneath.
    - **Dead SPI infra since 0.3.0**: `transport.spi.SshTransport extends
      ByteTransport`; `PipelineSshTransport(DataChannel)`; `InMemorySshTransport`
      (pair) — referenced only by `InMemorySshTransportTest`. The extraction
      seam was prepared but never wired.
    - **Blast radius**: 10 files reference the concrete `SshTransport`
      (client, server, `SshConnection`, six channel classes, `SshService`).
    - **Service-module support present**: `TransportStreamAdapter`
      (socket→streams, 0.3.0), `PipelineByteTransport`/`DataChannel`/
      `ServerDataChannel` for the buffer path; **no DataChannel→stream bridge
      yet** (to be added).
    - **Extraction options**:
      - **A (buffer SPI)**: `SshTransport` implements `spi.SshTransport`, read
        path rewritten to accumulate `ByteTransport` chunks until a complete
        packet. Highest paradigm fidelity (real DataChannel service branch,
        in-memory tests with chunked TCP semantics) but touches the frozen
        framing path.
      - **B (stream seam)**: `SshTransport` takes `(InputStream in,
        OutputStream out, AutoCloseable closeable)` instead of a `Socket`.
        Zero changes to framing code; socket branch rewired to pass socket
        streams; service branch = new DataChannel-backed blocking streams on
        virtual threads — the service module explicitly endorses
        blocking-on-virtual-threads for its sync API (service CLAUDE.md).
      - **Recommendation: B as the extraction step**; the A/B evaluation
        (1.4) then measures whether the stream seam itself is a perf problem —
        if so, Option A becomes the follow-up optimization *with* the
        measurement as its evidence.
  - ⬜ 1.2 extract (Option B): streams constructor on `SshTransport`; socket
    branch rewired; regression = full ssh suite (866 tests) + interop cells
    (4 lego cells; `SshOpenSshClientInteropTest` is assumption-gated on
    live sshd 2222 per memory)
  - ⬜ 1.3 build: service branch as real `DataChannel` pipeline (not just a wrapper) — `SshClientChannelHandler`/server counterpart mirroring the mqtt pattern
  - ⬜ 1.4 evaluate: `TransportEvaluationTest` (bulk channel transfer + small-reply workload), A/B per PLAN.md §4
  - ⬜ 1.5 decide + apply per §2 (D-…)
  - ⬜ 1.6 L1–L4 tests for every branch that stays; `network/ssh/AGENTS.md` + `doc/ARCHITECTURE.md` "Transport" section; REQUIREMENTS entry; commit
- ⬜ **Phase 2 — network/dns** (Udp/TcpTransport, DnsServer)
- ⬜ **Phase 3 — network/syslog** (4 transport classes; bound `TcpSender` connect while in)
- ⬜ **Phase 4 — network/ftp** (dual control+data channel; defines the dual-stream mapping)
- ⬜ **Phase 5 — network/ldap**
- ⬜ **Phase 6 — network/snmp** (manager is socket-only today)
- ⬜ **Phase 7 — network/modbus**
- ⬜ **Phase 8 — network/telnet/telnet-gateway** (no service class today — build it or justify)
- ⬜ **Phase 9 — database/mysql** (client socket-only today)
- ⬜ **Phase 10 — database/postgresql**
- ⬜ **Phase 11 — database/redis** (server socket-only; bound `RedisClient.connect()` probe while in)
- ⬜ **Phase 12 — email/smtp**
- ⬜ **Phase 13 — email/imap**
- ⬜ **Phase 14 — iot/coap** (client + server + discovery)
- ⬜ **Phase 15 — iot/upnp** (SSDP multicast semantics must survive the chosen branch)
- ⬜ **Phase 16 — media/rtsp**
- ⬜ **Phase 17 — media/sip**
- ⬜ **Phase 18 — media/rtp** (no service class today)
- ⬜ **Phase 19 — unification**
  - ⬜ root unifying document `doc/DPDF_TRANSPORT.md` (current-state matrix + links)
  - ⬜ effort summary `doc/plans/enforce_dpdf/SUMMARY.md` (all aspects, substantiated)
  - ⬜ compliance sweep: no protocol module owns a socket without a WIP.md decision; README badges/counts current; freeze WIP.md

## Risks / open questions

- **R-1** — ssh transport extraction (1.2) is the riskiest single step: the
  KEX loop and channel streams are the frozen, interop-verified surface.
  Mitigation: extraction is behavior-preserving (wire-level), gated by the
  existing ssh suite + 4 interop cells, and the frozen formulae
  (FREEZE-F1..F13) are not touched.
- **R-2** — UDP/multicast modules (dns, coap, upnp, rtp, syslog, snmp): the
  service layer is TCP/`DataChannel`-centric; a UDP `DataChannel` equivalent
  may need to be added to `service` first (own sub-step, its own decision).
- **R-3** — evaluation under local-mac vs CI-ubuntu runners can differ;
  decisions cite the machine; a borderline decision (within 2× of a threshold)
  is re-measured on the CI runner before acting.
