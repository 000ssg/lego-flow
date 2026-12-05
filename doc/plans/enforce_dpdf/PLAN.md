# Enforcing the DP/DF/service Paradigm Across Protocol Implementations

**Status**: active — execution tracked in [WIP.md](WIP.md)
**Start**: 2026-12-05 · **Reference module**: `network/ssh` (latest fixed/reliable solution, 48/48 interop matrix, frozen formulae in `network/ssh/FINDINGS.md`)

## 1. Intent

Lego Flow's main intention is to unify the design and handling of data on the
**DP/DF/service** paradigm:

- protocol logic is a **transport-agnostic core** (codecs + state machines) driven
  by a byte-stream SPI (`DataChannel` / `ByteTransport`),
- the **service layer** (`SelectableChannelManager`, `ServerDataChannel`,
  `ChannelHandler`) is the *only* component that owns socket channels, in
  non-blocking mode,
- composition happens through DataProcessors/DataFilters and `Service`
  lifecycles, so every protocol is one more block in a pipeline.

Today 18 protocol modules still ship a **direct-socket variant**: their
client/server classes open blocking `java.net.Socket` / `ServerSocket` /
`DatagramSocket` themselves (see §6 matrix). The project's stated rule is that
protocol implementations never own socket channels. This effort checks every
socket-dependent protocol, reasons with *measured* evidence, and either:

- **unifies** the module on the DP/DF/service branch (the default outcome), or
- **keeps both branches** only where the direct-socket variant is *reasonable*.

### What makes a direct-socket variant "reasonable"

Per the project owner: **performance and resource usage only.**
A measurable, sustained delta that the DP/DF/service branch cannot match
(throughput, latency tail, threads/heap/fd footprint under the module's typical
workload). If the delta is negligible, **DP/DF/service must prevail and become
the only implemented solution** — the socket branch is removed, not deprecated.

Capability parity is a precondition, not a justification: if the service branch
cannot express a feature the socket branch has, that is a gap to close in the
service branch first.

## 2. Decision rule (applied per module, recorded in WIP.md)

```
measure  = A/B benchmark, both branches, loopback, same workload (see §4)
keep_both   iff  (throughput_a - throughput_b) / throughput_a  >  10%   (sustained, 3 runs)
              OR  (threads_b - threads_a) / threads_a  >  25%
              OR  (heap_b - heap_a) / heap_a  >  25%
              OR  p99_latency_b - p99_latency_a  >  10%
otherwise   →  service-only: remove the direct-socket branch (public API
               change → README / doc/COMPLIANCE.md / doc/REQUIREMENTS.md)
```

Thresholds are the *initial* calibration; if a module lands within 2× of a
threshold, the measurement is repeated with a larger sample and the decision
notes the near-miss. Every decision entry in WIP.md cites the measured numbers
— "the docs say" is not evidence (project protocol-fix discipline, evidence
gate).

## 3. Layered unit-test model (required for every branch that stays)

Each retained transport branch gets tests at four layers, mirroring
[doc/AGENTS_test_patterns.md](../../doc/AGENTS_test_patterns.md):

| Layer | What is tested | Harness |
|-------|----------------|---------|
| L1 codec | encode/decode round-trip, golden vectors where frozen | pure, no transport |
| L2 core | protocol state machine end-to-end | in-memory `ByteTransport` pair (self-started server), latches — never `Thread.sleep` for verification |
| L3 transport adapter | the *branch itself*: socket branch on loopback `127.0.0.1:0`; service branch through `ServiceGroup`/channel manager | `@Timeout` on the class; bounded waits; no external hosts (those live in `interop-tests/`) |
| L4 service integration | DP/DF composition: block feeding the service, statistics, lifecycle (start/stop/idempotent) | service manager, in-process |

Modules whose core is not yet transport-agnostic (e.g. ssh's `SshClient` owns
the socket) first get a **transport extraction** sub-step: the core is refactored
to receive an injected byte-stream SPI, then L2/L3 tests cover both branches of
the *same* core. The extraction must not change wire behavior — existing codec
tests and (where present) interop cells are the regression gate.

Evaluation-harness test code may be kept in the repo after the decision
(tagged, see §4.3) to preserve the reasoning; it may later be disabled without
a compliance issue.

## 4. Evaluation methodology

### 4.1 A/B benchmark (per module)

One workload profile per module (its typical exchange: e.g. ssh — bulk data
channel transfer + many small exec replies; dns — query/answer bursts; ftp —
control + data dual channel). Run the identical workload through:

- **A** — direct-socket branch (as today),
- **B** — DP/DF/service branch (service channel manager, non-blocking).

Metrics, recorded per run (3 runs each, medians reported):

| Metric | Source |
|--------|--------|
| throughput | completed exchanges / s |
| p50 / p99 latency | per-exchange `System.nanoTime()` deltas |
| virtual threads in use | `Thread.getAllStackTraces().size()` delta (or per-pool stats) |
| OS threads | `ManagementFactory.getThreadMXBean().getThreadCount()` |
| heap delta | `Runtime` totalMemory/freeMemory before/after |
| open file descriptors | fd count on unix runners (best-effort) |

Workloads are short (< 30 s per run) so the whole evaluation fits a few
minutes — the CI 45-minute hang watchdog is a hard ceiling and evaluation
tests must never push a build toward it.

### 4.2 Where results live

- raw numbers: table in WIP.md, one row-set per module, with date + branch
  state (commit) + machine class (local mac vs CI ubuntu),
- narrative: the module's `doc/ARCHITECTURE.md` (current state only) gains a
  short "Transport" section citing the decision; history of measurements goes
  to WIP.md / `doc/REQUIREMENTS.md` entries.

### 4.3 Harness shape

Per module: `<module>/src/test/java/.../TransportEvaluationTest.java`
annotated `@Tag("transport-eval")`. It runs in the normal `./gradlew test`
suite (the measurements *are* the proof) but can be excluded in one place
(`-DexcludeTags=transport-eval` / Gradle `useJUnit { excludeTags(...) }`) if a
future CI budget issue demands. Results are printed to the test log in a
machine-greppable form (`EVAL <module> <branch> <metric> <value> <unit>`).

## 5. Phase plan (small, independently committable portions)

Every phase ends with: a commit, a WIP.md decision entry, a
`doc/REQUIREMENTS.md` entry, and (where the branch changed) module docs
updated. One protocol per phase — no mixed-protocol commits.

| Phase | Module(s) | Why this order |
|-------|-----------|----------------|
| 0 | foundations (done 2026-12-05) | coverage-gate fix from CI 128551267005; survey matrix; this plan + WIP |
| 1 | **network/ssh** | owner's directive: start with the latest fixed/reliable solution; it is also the module whose *both-branches* question is most likely to be "keep" (crypto-heavy, performance-sensitive) — calibrates the whole methodology |
| 2 | network/dns | 4 raw-socket files, actively worked this session (bounded round-trips), in-process loopback tests exist |
| 3 | network/syslog | 4 files (senders + collectors), two transports, no service client today |
| 4 | network/ftp | dual-channel (control + data) — most structurally different case; defines how dual streams map onto one service pipeline |
| 5 | network/ldap | 2 files, client+server, service classes exist |
| 6 | network/snmp | agent service exists, manager socket-only |
| 7 | network/modbus | connection + server, both service classes exist |
| 8 | network/telnet/telnet-gateway | gateway client/server, **no** service class today |
| 9 | database/mysql | server service exists, client socket-only |
| 10 | database/postgresql | mirror of mysql |
| 11 | database/redis | client service exists, server socket-only; known unbounded probe connect in `RedisClient.connect()` must be bounded in any branch that stays |
| 12 | email/smtp | connection + server |
| 13 | email/imap | mirror of smtp |
| 14 | iot/coap | UDP: client + server + discovery (three socket surfaces) |
| 15 | iot/upnp | SSDP multicast — multicast semantics must be preserved on whatever branch stays |
| 16 | media/rtsp | server socket-only, both service classes exist |
| 17 | media/sip | two transport classes + server |
| 18 | media/rtp | single transport, **no** service class today |
| 19 | unification | root unifying document, effort summary, compliance sweep |

Per-phase sub-steps (the "smaller portions"):

1. **characterize** — read both branches, record core/branch split in WIP.md (what wraps what, what would need extraction);
2. **extract** (if needed) — make the core transport-agnostic; wire the existing socket branch to it; regression: full module suite + existing interop cells;
3. **build** the missing branch (service adapter `*Service` / `*ChannelHandler`, mirroring the mqtt/amqp pattern: `ServerDataChannel` → `ChannelHandler` → core);
4. **evaluate** — `TransportEvaluationTest` A/B per §4;
5. **decide + apply** — record decision, remove or keep per §2;
6. **test + document** — complete the L1–L4 layers for every branch that stays; module `AGENTS.md` + `doc/ARCHITECTURE.md` (+ `COMPLIANCE.md` if API changed); WIP.md + REQUIREMENTS.md entries; commit.

## 6. Survey matrix (measured 2026-12-05, `src/main` only)

No protocol module uses `Selector` or `SocketChannel` today — all direct
variants use **blocking** sockets (virtual-thread friendly). Socket branches:

| Module | Socket-branch files | Existing service class(es) | Branch relation (to verify in-phase) |
|--------|--------------------|---------------------------|--------------------------------------|
| network/ssh | `SshClient` (blocking `Socket`), `SshServer` | `SshService`, `SshClientService` | wrapper around socket client |
| network/dns | `UdpTransport`, `TcpTransport`, `DnsServer` | `DnsService`, `DnsClientService` | parallel; client takes transport objects |
| network/ldap | `LdapClient`, `LdapServer` | `LdapService`, `LdapClientService` | ? |
| network/snmp | `SnmpManager`, `SnmpAgent` | `SnmpAgentService` (agent only) | manager socket-only |
| network/syslog | `UdpSender`, `TcpSender`, `UdpCollector`, `TcpCollector` | `SyslogService`, `SyslogSenderService` | ? |
| network/modbus | `ModbusConnection`, `ModbusServer` | `ModbusClientService`, `ModbusServerService` | ? |
| network/ftp | `FtpClient`, `FtpServer`, `ActiveDataConnection`, `PassiveDataConnection` | `FtpClientService`, `FtpServerService` | dual channel |
| network/telnet/telnet-gateway | `TelnetClient`, `TelnetServer` | — (none) | socket-only today |
| database/mysql | `MysqlClient`, `MysqlServer` | `MysqlServerService` (server only) | client socket-only |
| database/postgresql | `PgClient`, `PgServer` | `PgServerService` (server only) | client socket-only |
| database/redis | `RedisClient`, `RedisServer` | `RedisClientService` (client only) | server socket-only |
| email/smtp | `SmtpConnection`, `SmtpServer` | `SmtpService`, `SmtpClientService` | ? |
| email/imap | `ImapConnection`, `ImapServer` | `ImapService`, `ImapClientService` | ? |
| iot/coap | `CoapClient`, `CoapServer`, `CoapDiscovery` | `CoapClientService`, `CoapServerService` | discovery socket-only? |
| iot/upnp | `SsdpService`, `MultiInterfaceSsdpService` | (device/mediaserver services) | ? |
| media/rtsp | `RtspServer` | `RtspClientService`, `RtspServerService` | server socket-only? |
| media/sip | `UdpSipTransport`, `TcpSipTransport`, `SipServer` | `SipClientService`, `SipServerService` | ? |
| media/rtp | `RtpTransport` | — (none) | socket-only today |

Already service-only (no direct sockets in `src/main`): messaging/{amqp,
kafka, stomp, nats, mqtt, xmpp, wamp}, web/{http, http2, http3, web-services,
http-proxy}, rpc/{grpc, graphql}, network/cluster/*, network/common,
media/common, network/telnet/{base,negotiation}, network/terminals/*. These are
the pattern reference (messaging's `*Service` + `*ChannelHandler` +
transport-injected core) — no work planned beyond spot-checking they follow
the L1–L4 test model.

Known pre-existing risks to handle in-phase (from earlier sweeps): unbounded
probe connect in `RedisClient.connect()` and syslog `TcpSender`; 14 modules
with no `SO_TIMEOUT` in `src/main` — every branch that stays gets bounded
connects/receives (deadline discipline, cf. dns bounded round-trips).

## 7. Documentation deliverables

| Artifact | Location | Content |
|----------|----------|---------|
| Per-module | `<module>/AGENTS.md` + `<module>/doc/ARCHITECTURE.md` | "Transport" section: which branches exist, the measured decision, L1–L4 test map |
| Per-module history | `<module>/doc/REQUIREMENTS.md` | append-only entry per phase |
| Unifying (root) | `doc/DPDF_TRANSPORT.md` (created in Phase 19) | the full matrix as *current state*: branch per module, decision + cited numbers, links to module docs |
| Effort summary | `doc/plans/enforce_dpdf/SUMMARY.md` (created in Phase 19) | all aspects: motivation, method, per-module decisions with evidence, totals (modules unified / kept dual / tests added), residual risks |
| Execution track | `doc/plans/enforce_dpdf/WIP.md` | single source of truth while the effort is open: decisions log, measurement tables, phase checklists |

After Phase 19, WIP.md is frozen (history moves to REQUIREMENTS.md / SUMMARY)
and the plan directory stays as the frozen record of the effort.

## 8. CI & coverage considerations

- **Coverage gate lesson (CI 128551267005, fixed in Phase 0)**: the gate job
  runs the *whole* suite under JaCoCo; a single racy assertion
  (`SessionExpiryTest`) failed the gate. Consequence for this effort: every
  test added here must be latch/condition-based (never instant asserts after
  a poll, never sleeps for verification) — the L1–L4 model enforces this.
- **Budget**: evaluation tests are tagged and short (§4.1/4.3); if a module's
  evaluation outruns its budget it is excluded by tag, not by deletion.
- **Interop dependency**: the ssh interop CI job drives the socket branch
  (`SshClient`/`SshServer`) directly. Removing a socket branch that interop
  tests import is a breaking change for `interop-tests/` — the pom↔Gradle
  mirror rule applies, and the affected CI cells must be re-pointed to the
  service branch *in the same phase* as the removal.
- **Build verification** per phase (project checklist): `mvn compile
  -DskipTests -pl '!benchmarks'`, `./gradlew test`, no `ssg.legoflow` groupId,
  no `legoflow-parent` references.

## 9. Working rules

1. Evidence gate: no branch is removed or kept on authority — only on the
   measured A/B result recorded in WIP.md.
2. No mixed-protocol commits; no phase commits without its WIP.md +
   REQUIREMENTS.md entries.
3. Wire behavior is frozen per module: codec golden tests and interop cells
   must pass before, during (extraction), and after (decision) each phase.
4. Public API removals (socket branch gone) are called out in the commit
   message and the module README.
5. If a module's evaluation shows the *service* branch is slower, the fix is
   to make the service branch fast enough (the paradigm prevails) — keeping
   the socket branch requires the delta to still be > threshold after the
   service-branch optimization attempt.
