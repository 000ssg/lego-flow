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
