# Interop-Tests Module — Requirements Evolution

## Module Timeline Overview

- **Start Date**: 2026-07-29
- **Total Tests**: 21 integration test methods across 4 test classes
- **Purpose**: Protocol interoperability tests against real reference server implementations

---

## Table of Contents

- [Module Timeline Overview](#module-timeline-overview)
- **Commits by date (newest → oldest)**
  - [Initial Commit — CI/CD Pipeline, JMH Benchmarks, Protocol Interoperability Tests](#commit-long-term-enhancements-2026-07-29)

---

## Initial Commit — CI/CD Pipeline, JMH Benchmarks, Protocol Interoperability Tests

### Original Request
> "Apply improvements from section 'Long-Term Enhancements' described in attached document including LT-3 (protocol interoperability test suite with Docker Compose infrastructure)."

### Reformulated Requirements

1. **HTTP/HTTPS interoperability tests against nginx**
   - Health endpoint returns 200 OK
   - JSON API endpoint serves expected payload content
   - Echo endpoint reflects HTTP method and URI
   - HTML homepage serves valid HTML content

2. **MQTT interoperability tests against Mosquitto**
   - Connect/disconnect lifecycle works correctly
   - Publish/subscribe message delivery (QoS 1)
   - Wildcard topic subscriptions (`sensor/+/kitchen`)
   - Multi-topic subscription routing

3. **Redis interoperability tests against real Redis**
   - PING/PONG roundtrip
   - SET/GET string operations
   - INCR atomic increment
   - HSET/HGET/HGETALL hash operations
   - RPUSH/LPOP list operations
   - KEYS pattern matching
   - TTL expiry verification

4. **PostgreSQL interoperability tests against real server**
   - Version query compatibility check
   - CREATE TABLE + INSERT + SELECT roundtrip
   - Aggregate functions (COUNT, SUM, GROUP BY)
   - Transaction support (BEGIN/Rollback isolation)
   - Connection parameter validation (user, database, host, port)

5. **Docker Compose infrastructure**
   - nginx:alpine on port 8080 with custom config
   - eclipse-mosquitto on port 1883 with anonymous auth
   - redis:7-alpine on port 6379 with no persistence
   - postgres:17-alpine on port 5432 with test database
   - Health checks for all services

### Final Design Decisions

- **Docker Compose over Testcontainers**: Lighter weight, explicit service definitions, easier local debugging
- **System property configuration**: Docker host/port configurable via `-Dinterop.nginx.host=...` for both Maven and Gradle
- **AutoCloseable protocol clients**: Proper resource management with try-with-resources patterns
- **No external test runners**: Tests run within standard JUnit5 framework using raw Java sockets where needed
- **Clean database state**: Each PostgreSQL test creates its own table, performs operations, then drops the table

### Implementation Details

#### Infrastructure Files
- `docker-compose.yml`: 76 lines — 4 services with health checks, port mappings, environment variables
- `docker/nginx.conf`: 28 lines — Custom endpoints (/health, /api/data, /echo, /) for HTTP protocol testing
- `docker/mosquitto.conf`: 12 lines — Anonymous auth enabled, persistence on, logging configured

#### Test Files
- `HttpNginxInteropTest.java`: 133 lines — SocketChannel-based HTTP client with HttpProtocolCodec
- `MqttMosquittoInteropTest.java`: 165 lines — MqttClient integration tests (connect, pub/sub, wildcards, multi-topic)
- `RedisInteropTest.java`: 174 lines — RedisClient integration tests (strings, hashes, lists, KEYS, TTL)
- `PostgresqlInteropTest.java`: 154 lines — PgClient integration tests (DDL/DML, aggregates, transactions)

### Test Coverage

- **HTTP interop**: 4 test methods (health, JSON API, echo, HTML homepage)
- **MQTT interop**: 4 test methods (connect/disconnect, publish/subscribe, wildcards, multi-topic)
- **Redis interop**: 7 test methods (PING, SET/GET, INCR, hashes, lists, KEYS, TTL)
- **PostgreSQL interop**: 6 test methods (version, DDL/DML, aggregates, transactions, database list, connection params)
- **Total**: 21 integration test methods

### Cost Estimate

| Metric | Value |
|--------|-------|
| Background agents | 0 |
| Agent tokens | ~45,000 |
| Agent tool calls | ~50 |
| Agent wall time | ~60 min |
| Files created/modified | 9 (8 new files + pom.xml update) |
| Lines added/removed | ~1,200 / -0 |
| Tests added | 21 integration tests |

---

## 2026-12-04: Interop scope refined — 4 SSH CI cells, opt-in build policy, local-only SSH matrix

### Requirements
- CI SSH interop must cover lego-flow as client AND server against both
  OpenSSH and MINA (4 cells); other SSH combinations become documented
  local-only periodic verification
- The module must be excluded from the normal build (opt-in only); on CI
  it runs only in dedicated jobs
- Document the SSH cycling history and guardrails (new doc/CYCLING_PREVENTION.md)
- Refresh module docs to the current scope (previous README/CLAUDE.md still
  claimed "Maven-only" and pre-matrix state)

### Design Decisions
- New `interop-ssh` group: SshOpenSshCliLegoServerTest (OpenSSH CLI → lego,
  4 tests), SshLegoClientMinaServerTest (lego → MINA, 4 tests),
  SshMinaClientLegoServerTest (MINA → lego, 5 tests) — all in-process
  servers on port 0, no Docker
- Cell 1 (lego client → OpenSSH) stays the 30-test SshOpenSshClientInteropTest
  in network/ssh, run by the ssh-interop job via `--tests`
- SshOpenSShInteropTest / SshAesGcmInteropTest: assumption-gated local-only
  (new availability checks; re-tagged scope documented)
- Root build.gradle.kts interoptests configuration: opt-in gate
  (-PskipInteropTests=false), completed dependency mirror of pom.xml
  (sshd-core/mina 2.14.0, amqp-client, proton-j, bcprov 1.80, plus the
  missing lego modules), failIfNoTests wiring
- ci.yml: ssh-interop job restructured for the 4 cells; interoptests
  failIfNoTests flag passed through

### Files Changed
- `src/test/java/ssg/legoflow/interop/ssh/SshOpenSshCliLegoServerTest.java` (new)
- `src/test/java/ssg/legoflow/interop/ssh/SshLegoClientMinaServerTest.java` (new)
- `src/test/java/ssg/legoflow/interop/ssh/SshMinaClientLegoServerTest.java` (new)
- `src/test/java/ssg/legoflow/interop/ssh/SshOpenSShInteropTest.java` (assumption guard)
- `src/test/java/ssg/legoflow/interop/ssh/SshAesGcmInteropTest.java` (assumption guard)
- `pom.xml` (bcprov mirror, group comment)
- `README.md`, `doc/ci-groups.md`, `AGENTS.md` (rewritten), `doc/CYCLING_PREVENTION.md` (new)

### Verification
- `./gradlew :interop-tests:test -PskipInteropTests=false -Pinterop.group=interop-ssh` — 13/13 PASS
- `SshOpenSShInteropTest` 21/21 + `SshAesGcmInteropTest` 1/1 against live docker OpenSSH 8.9p1
- `./gradlew :interop-tests:compileTestJava -PskipInteropTests=false` — compiles; unflagged build skips the module

## 2026-12-17: docs — mermaid cylinder label quoting (doc/ARCHITECTURE.md)

### Changes
- `doc/ARCHITECTURE.md` — the four Docker service cylinder nodes in the interop diagram are quoted (`NGINX[("nginx:alpine :8080")]` and MOSQUITTO/REDIS/POSTGRES) — unquoted colons/parens in cylinder labels break GitHub's mermaid rendering.

### Verification
- Repo-wide mermaid scan (unquoted special-char node labels across all mermaid blocks) — 0 remaining.

## 2026-12-17: Documentation re-scope (root AGENTS.md "Documentation Scoping")

- `AGENTS.md` — volatile per-commit info removed (the CI-run ID parenthetical in the dependency-mirror rule); run history in this document.

## 2026-12-18: docs — code-vs-doc verification sweep

- `README.md` — the 48-cell matrix script path corrected to `interop-tests/scripts/ssh-interop.sh`.
- `doc/ci-groups.md` — the local OpenSSH container comes from `docker-compose.ssh.yml` (the `docker-compose.core.yml` file has no `sshd` service).
- `doc/ARCHITECTURE.md` — the Docker infrastructure rewritten to the current per-group compose layout (core = artemis/rabbitmq/mosquitto, kafka, wamp = crossbar, ssh = `docker/sshd` on 2222); the stale nginx/redis/postgres compose table + "Custom Nginx Endpoints" removed (the interop-rest group runs local-only against system-property-addressed servers); the CI Integration section now matches the `run-interop`-gated jobs.

## 2026-12-22: interops-ext — Kafka transaction tests fixed + enabled; CI healthchecks repaired

### Kafka transaction interop (`KafkaKRaftInteropTest`)
The 2 disabled transaction tests are enabled and pass 7/7 against live cp-kafka 7.6.1 KRaft. The hang (WIP Phase 8 §8.3) was a service-name collision in SelectableChannelManager (fixed in the service module + unique service names here). The residual `testTransactionAbort` failure (WIP §8.4) was lego's INVERTED isolation-level semantics (the consumer sent read_uncommitted believing it sent read_committed) + missing client-side aborted-range filtering — the reference broker was healthy all along. `testTransactionAbort` is strengthened into a 3-evidence test:
1. admin `ListOffsets` log-end offset == 2 (the aborted record @ 0 + the ABORT marker @ 1; EndTxn success guarantees the marker append, so LEO<2 is a real protocol failure, not a visibility flake);
2. a read_committed consumer sees EMPTY (the client-side filter hides the aborted batch);
3. a read_uncommitted consumer sees the record (durably stored — the hiding is isolation-driven, not absence).
Each consumer runs on its OWN `KafkaClientService` (closing a consumer closes its service's shared transport). `connectService()` also uses a unique name per service instance (the 1:1-name contract pinned in a comment).

### CI healthcheck repairs (WIP §8.2)
Four compose healthchecks that made the CI jobs die before any test ran (unhealthy for 180 s) are fixed and verified in-container:
- `ftp` — the probe ran `apt-get install netcat-openbsd` inside the healthcheck (apt fails exit 100); replaced with `bash -c 'exec 3<>/dev/tcp/127.0.0.1/21'`.
- `telnet` — busybox `nc -z localhost 23` resolves `localhost`→`::1` first (RFC 6724) with no IPv4 fallback while telnetd listens IPv4-only; pinned to `127.0.0.1`.
- `prosody` — `prosodyctl status` requires a `pidfile` the minimal config lacks (image runs foreground); replaced with a `/dev/tcp/127.0.0.1/5222` probe.
- `coap` — a TCP probe against a UDP-only CoAP server can never succeed; replaced with a real CoAP GET over `nc -u` + non-empty-response check, docker timeout 8 s / interval 10 s.
Lesson: never run package installs inside a healthcheck; never probe UDP over TCP; always use `127.0.0.1` (not `localhost`) in container healthchecks.

### Verification
- interop-kafka group: 7/7 pass against the live Confluent KRaft broker.
- The four repaired containers recreated via compose and observed `healthy` (ftp/telnet/prosody <10 s, coap <10 s after start period).

## 2026-12-22: interops-ext — CoAP interop fixed + re-enabled

### Root cause (WIP §8.6)
The disabled `CoapInteropTest` exercised the SOCKET-BRANCH `CoapClient`, whose
constructor opens `DatagramChannel.open()` — a dual-stack wildcard socket. That
is the D-13b defect the coap module documented and fixed in the service branch
(a dual-stack wildcard socket carrying single-stack loopback traffic loses
reply datagrams on JDK 25 / Darwin 25.6); the test never received a reply.
Secondary: the default host was `localhost`, which can resolve to `::1` first
while the reference/forwarder is IPv4. The old known-issues note ("Californium
Configuration API") was a red herring — the reference builds and starts with
`new Configuration()` on 3.12.0.

### Environmental finding (not a lego bug)
On this Docker Desktop for macOS, **UDP host→container port-forwarding does
not deliver datagrams at all**: a `0.0.0.0`-bound in-container UDP echo and the
`:::5683`-bound Californium both received nothing from the macOS host, while
in-container loopback works and TCP host→container works (kafka interop runs
through Docker). The CoAP interop is therefore verified locally against the
real Californium reference run **natively** on the host; CI (ubuntu) forwards
UDP normally and the service-branch client is proven there by
`CoapServiceBranchE2ETest` (`:lego-flow-coap:test`).

### Fix
- `CoapInteropTest` retargeted to the SERVICE-BRANCH `CoapClientService` (the
  module default, D-30; datagram channel family-matched to the resolved
  target) over a `SelectableChannelManager` rig; default host `127.0.0.1`.
  Asserts GET `/test` → 2.05 CONTENT with the reference banner payload.

### Verification
- `CoapInteropTest.testGet` PASS against the native Californium 3.12.0
  reference (GET `/test` → 2.05 "Lego Flow CoAP Interop").
