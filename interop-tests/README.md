# Lego Flow Interoperability Tests

Integration tests that connect Lego Flow protocol implementations to real
reference server implementations (nginx, caddy, mosquitto, OpenSSH, MINA SSHD,
Kafka, crossbar, ...) for protocol compliance validation.

## Documentation

- [**CI Parallel Groups & SSH Scope**](doc/ci-groups.md) — group strategy, the four CI SSH cells, local-only SSH verification
- [**Interop Compatibility**](doc/COMPATIBILITY.md) — which protocols are verified against which pinned reference, in which roles, in which CI group (mandatory on interop changes)
- [**Cycling Prevention**](doc/CYCLING_PREVENTION.md) — why the SSH fix effort cycled before and the guardrails that prevent it

## Build policy

`interop-tests` is **not part of the normal build**. A plain
`./gradlew test` / `mvn test` never compiles or runs it. It is opt-in only
(`-PskipInteropTests=false` / `-DskipInteropTests=false`), and on CI it runs
**only in dedicated jobs** (`interoperability-tests`, `ssh-interop`), enabled
by the `run-interop` PR label. Locally it can be run any time you have the
reference services (Docker) available.

The Gradle dependency list in the root `build.gradle.kts`
(`setupInteropTestsModule`) is a **mirror of `interop-tests/pom.xml`** —
adding an interop test against a new protocol or reference library requires
updating **both** files.

## Services

Reference services are split into **per-group compose files** — each interop
group owns exactly the services its protocols need, so CI jobs (and local
runs) start in isolation and never mix instances across groups.

| Compose file | Group | Services |
|--------------|-------|----------|
| `docker-compose.core.yml` | `interop-messaging-core` | artemis (5675, 8161), rabbitmq (5672, 61613, 15672), mosquitto (1883) |
| `docker-compose.kafka.yml` | `interop-kafka` | kafka (9092) |
| `docker-compose.wamp.yml` | `interop-wamp` | crossbar (8081) |
| `docker-compose.web.yml` | `interop-web` | nginx (8080), caddy (8443, h2c) |
| `docker-compose.database.yml` | `interop-database` | redis (6379), postgres (5432), mysql (3306) |
| `docker-compose.email.yml` | `interop-email` | mailpit (25) |
| `docker-compose.directory.yml` | `interop-directory` | openldap (389) |
| `docker-compose.filetransfer.yml` | `interop-filetransfer` | vsftpd (2121:21), telnetd (2223:23) |
| `docker-compose.messaging.yml` | `interop-messaging` | nats (4222), prosody (5222) |
| `docker-compose.iot.yml` | `interop-iot` | modbus — pymodbus (5020:502, built from `docker/modbus-server`) |
| `docker-compose.rpc.yml` | `interop-rpc` | graphql — graphql-yoga + graphql-ws (8400:4000, built from `docker/graphql-server`) |
| `docker-compose.infra.yml` | `interop-infra` | rsyslog (514/udp), coap (5683/udp) |

## SSH interop scope

CI covers **lego-flow in both roles (client and server) against both
reference stacks (OpenSSH, Apache MINA SSHD)** — the four cells of the
`ssh-interop` job:

| Cell | Client | Server | Test |
|------|--------|--------|------|
| 1 | lego-flow `SshClient` | OpenSSH sshd 8.9p1 (Docker, 2222) | `network/ssh` `SshOpenSshClientInteropTest` (30 tests) |
| 2 | OpenSSH CLI `ssh` (pubkey auth) | lego-flow `SshServer` (in-process) | `SshOpenSshCliLegoServerTest` |
| 3 | lego-flow `SshClient` | MINA SSHD server (in-process) | `SshLegoClientMinaServerTest` |
| 4 | MINA SSHD client | lego-flow `SshServer` (in-process) | `SshMinaClientLegoServerTest` |

**All other SSH combinations are local-only periodic verification** (not in
CI; assumption-gated, so they skip — not fail — when the reference is
absent):

| Combination | Run with | Needs |
|-------------|----------|-------|
| MINA client ↔ OpenSSH (21 tests) | `./gradlew :interop-tests:test -PskipInteropTests=false --tests "*SshOpenSShInteropTest"` | Docker OpenSSH on 2222 |
| MINA client → OpenSSH, aes128-gcm (1 test) | `./gradlew :interop-tests:test -PskipInteropTests=false --tests "*SshAesGcmInteropTest"` | Docker OpenSSH on 2222 |
| lego ↔ lego (in-process) | part of the normal build (`./gradlew :lego-flow-ssh:test`) | nothing |
| OpenSSH CLI ↔ lego server, 48-cell cipher/kex matrix | `interop-tests/scripts/ssh-interop.sh` | Docker OpenSSH + local `ssh` |

The frozen wire-format formulas these cells validate are documented in
`network/ssh/FINDINGS.md` (FREEZE registry).

## Prerequisites

- **Docker Engine** installed and running (20.10+ recommended)
- **Docker Compose plugin** installed (`docker compose --version` should work; this is the newer `docker compose`, not the legacy `docker-compose` binary)
- Docker daemon accessible without `sudo` (user in docker group on Linux, or Docker Desktop running on macOS/Windows)
- For SSH cell 2 local runs: `ssh` and `ssh-keygen` on PATH (preinstalled on GitHub runners and macOS)

## Quick Start

Each group has its own compose file — start only the group you are running:

```bash
cd interop-tests

# core group (MQTT, STOMP, AMQP 1.0)
docker compose -f docker-compose.core.yml up -d
# kafka group
docker compose -f docker-compose.kafka.yml up -d
# wamp group
docker compose -f docker-compose.wamp.yml up -d
# web group (HTTP/nginx, HTTP/2 h2c/caddy)
docker compose -f docker-compose.web.yml up -d
# database group (Redis, PostgreSQL, MySQL)
docker compose -f docker-compose.database.yml up -d
# email group (SMTP)
docker compose -f docker-compose.email.yml up -d
# directory group (LDAP)
docker compose -f docker-compose.directory.yml up -d
# file transfer group (FTP, Telnet)
docker compose -f docker-compose.filetransfer.yml up -d
# messaging group (NATS, XMPP)
docker compose -f docker-compose.messaging.yml up -d
# iot group (Modbus)
docker compose -f docker-compose.iot.yml up -d
# rpc group (GraphQL)
docker compose -f docker-compose.rpc.yml up -d
# infra group (Syslog, CoAP)
docker compose -f docker-compose.infra.yml up -d
```

Wait for the health checks to pass (each file's own `ps` shows `healthy`):

```bash
docker compose -f docker-compose.core.yml ps
```

### Run interoperability tests

#### Gradle

```bash
cd /path/to/lego-flow
./gradlew :interop-tests:test -PskipInteropTests=false
# A single group:
./gradlew :interop-tests:test -PskipInteropTests=false -Pinterop.group=interop-messaging-core
# SSH cells 2-4 (no Docker needed):
./gradlew :interop-tests:test -PskipInteropTests=false -Pinterop.group=interop-ssh
# All REST groups:
./gradlew :interop-tests:test -PskipInteropTests=false -Pinterop.group=interop-web
```

#### Maven

```bash
cd /path/to/lego-flow
mvn verify -pl interop-tests -am -DskipInteropTests=false
# A single group:
mvn verify -pl interop-tests -am -DskipInteropTests=false -Dinterop.group=interop-messaging-core
```

Groups whose composite tests have not landed yet (kafka, wamp) need
`-Pinterop.failIfNoTests=false` (Gradle) / `-Dinterop.failIfNoTests=false`
(Maven). See [ci-groups.md](doc/ci-groups.md).

### Stop the services

```bash
cd interop-tests
docker compose -f docker-compose.core.yml down
docker compose -f docker-compose.kafka.yml down
docker compose -f docker-compose.wamp.yml down
docker compose -f docker-compose.web.yml down
docker compose -f docker-compose.database.yml down
docker compose -f docker-compose.email.yml down
docker compose -f docker-compose.directory.yml down
docker compose -f docker-compose.filetransfer.yml down
docker compose -f docker-compose.messaging.yml down
docker compose -f docker-compose.iot.yml down
docker compose -f docker-compose.rpc.yml down
docker compose -f docker-compose.infra.yml down
```

## Custom Configuration

Override the default host/port via system properties (Maven):

```bash
mvn test -pl interop-tests -DskipInteropTests=false -Dinterop.nginx.host=custom-host -Dinterop.nginx.port=9090 -Dinterop.mosquitto.host=mqtt.local -Dinterop.sshd.port=2222
```

The SSH cell 1 target is addressed via `interop.sshd.host` /
`interop.sshd.port` / `interop.sshd.user` / `interop.sshd.password`
(defaults: localhost, 2222, legoflow, legoflow).

## CI Integration

Interoperability tests run against Docker containers in GitHub Actions CI,
split into parallel groups. The canonical group table (services, roles,
CI jobs, the SSH cells, local-only verification, tag conventions) is
[ci-groups.md](doc/ci-groups.md). Each CI job starts **only its group's**
containers, health-checks them, and stops them after the tests complete
(even on failure).

The per-protocol test classes live in `src/test/java/ssg/legoflow/interop/`;
per-requirement spec coverage lives in each protocol module's
`doc/COMPLIANCE.md`.

## Interop Compatibility

The [**Interop Compatibility**](doc/COMPATIBILITY.md) document records
which protocols are verified against which pinned reference implementation,
in which roles, and in which CI group. It is mandatory on interop changes
(new protocol, reference, role, or group) and is kept in sync with
`doc/ci-groups.md`.
