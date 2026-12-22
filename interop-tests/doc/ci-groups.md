# CI Parallel Test Groups

## Build policy

`interop-tests` is **NOT part of the normal build**. A plain
`./gradlew test` / `mvn test` never compiles or runs it. It is opt-in only:

```bash
./gradlew :interop-tests:test -PskipInteropTests=false [flags]   # Gradle
mvn verify -pl interop-tests -am -DskipInteropTests=false [flags] # Maven
```

On CI, interop tests run **only in dedicated jobs**
(`interoperability-tests` and `ssh-interop` in `.github/workflows/ci.yml`),
enabled by the `run-interop` PR label.

## Groups

Each group is a JUnit `@Tag`. Gradle maps `-Pinterop.group=<group>` onto a
JUnit tag filter; Maven maps `-Dinterop.group=<group>` onto the surefire
`<groups>` filter.

| Group | CI job | Reference services | Protocols |
|-------|--------|--------------------|-----------|
| `interop-messaging-core` | `interoperability-tests` (active) | artemis, rabbitmq, mosquitto | MQTT, STOMP, AMQP 1.0 |
| `interop-kafka` | `interoperability-tests` (active, `failIfNoTests=false`) | kafka (KRaft) | Kafka |
| `interop-wamp` | `interoperability-tests` (active, `failIfNoTests=false`) | crossbar | WAMP |
| `interop-rest-web` | `interoperability-tests` (active) | nginx | HTTP |
| `interop-rest-database` | `interoperability-tests` (active) | redis, postgres, mysql | Redis, PostgreSQL, MySQL |
| `interop-rest-email` | `interoperability-tests` (active) | mailpit, dovecot (built) | SMTP, IMAP |
| `interop-rest-directory` | `interoperability-tests` (active) | openldap | LDAP |
| `interop-rest-filetransfer` | `interoperability-tests` (active) | vsftpd, telnetd | FTP, Telnet |
| `interop-rest-messaging` | `interoperability-tests` (active) | nats, prosody | NATS, XMPP |
| `interop-rest-infra` | `interoperability-tests` (active) | rsyslog, californium | Syslog, CoAP (RTSP, SIP disabled — planned) |
| `interop-ssh` | `ssh-interop` (active) | OpenSSH 8.9p1 (Docker) + in-process | SSH |

`interop-kafka` / `interop-wamp` still pass
`-Pinterop.failIfNoTests=false` (Gradle) / `-Dinterop.failIfNoTests=false`
(Maven) for historical reasons — on Gradle 9 the underlying
`failOnNoDiscoveredTests` filter no longer fails the task on an empty
group (see Tag conventions below), so the property is inert there; it
still guards the Maven/surefire path.

## SSH interop scope (`interop-ssh`)

CI covers **lego-flow in both roles — client and server — against both
reference stacks (OpenSSH, Apache MINA SSHD)**, in the dedicated
`ssh-interop` job:

| Cell | Client | Server | Test | Docker |
|------|--------|--------|------|--------|
| 1 | lego-flow `SshClient` | OpenSSH sshd 8.9p1 | `network/ssh` `SshOpenSshClientInteropTest` (30 tests) | yes — `interop-tests/docker/sshd` on port 2222 |
| 2 | OpenSSH CLI `ssh` (runner binary, ed25519 pubkey auth) | lego-flow `SshServer` (in-process, port 0) | `SshOpenSshCliLegoServerTest` (4 tests) | no |
| 3 | lego-flow `SshClient` | MINA SSHD server (in-process, port 0) | `SshLegoClientMinaServerTest` (4 tests) | no |
| 4 | MINA SSHD client | lego-flow `SshServer` (in-process, port 0) | `SshMinaClientLegoServerTest` (5 tests) | no |

The `interoperability-tests` job does **not** run SSH; the `ssh-interop` job
starts the OpenSSH container (needed by cell 1), runs cell 1 via
`./gradlew :lego-flow-ssh:test --tests "*SshOpenSshClientInteropTest"`, then
cells 2-4 via `./gradlew :interop-tests:test -PskipInteropTests=false
-Pinterop.group=interop-ssh`.

### Local-only SSH verification (NOT in CI)

Run these periodically (e.g. after touching `network/ssh` protocol code).
They are **assumption-gated**: without the required reference they are
skipped, never failed.

| Combination | How to run | What it needs |
|-------------|-----------|---------------|
| MINA client ↔ OpenSSH (21 tests) | `./gradlew :interop-tests:test -PskipInteropTests=false --tests "*SshOpenSShInteropTest"` | Docker OpenSSH on `interop.sshd.port` (default 2222): `docker compose -f interop-tests/docker-compose.ssh.yml up -d` |
| MINA client → OpenSSH, aes128-gcm forced (1 test) | `./gradlew :interop-tests:test -PskipInteropTests=false --tests "*SshAesGcmInteropTest"` | same as above |
| lego client ↔ lego server (in-process) | part of the normal build: `./gradlew :lego-flow-ssh:test` | nothing (in-process) |
| OpenSSH CLI ↔ lego server, full cipher/kex matrix (48 cells) | `interop-tests/scripts/ssh-interop.sh` | Docker OpenSSH + local `ssh`/`ssh-keygen` |

The frozen wire-format formulas these cells validate live in
`network/ssh/FINDINGS.md` (FREEZE registry) — check it before re-testing.

## Execution commands

```bash
# All interop tests (all groups) — local only
./gradlew :interop-tests:test -PskipInteropTests=false

# A single group
./gradlew :interop-tests:test -PskipInteropTests=false -Pinterop.group=interop-messaging-core
./gradlew :interop-tests:test -PskipInteropTests=false -Pinterop.group=interop-rest-web
./gradlew :interop-tests:test -PskipInteropTests=false -Pinterop.group=interop-ssh
```

Broker services come from the per-group compose files
(`docker-compose.core.yml`, `docker-compose.kafka.yml`,
`docker-compose.wamp.yml`, `docker-compose.rest-*.yml` — each file contains
exactly that group's services, so groups never share containers). The
`interop-ssh` group needs no compose file of its own: cells 2-4 are
in-process, and cell 1's OpenSSH container is the
`interop-tests/docker/sshd` image used by the `ssh-interop` CI job (start
it manually for local cell 1 runs).

## Service isolation

Isolation is at the **compose-file level**: each active group has a
dedicated file containing only that group's services, so `up -d <file>` can
never start another group's instances, and two groups can run on the same
host without port conflicts.

| Group | Compose file | Containers |
|-------|--------------|------------|
| interop-messaging-core | docker-compose.core.yml | artemis-test, rabbitmq-test, mosquitto-test |
| interop-kafka | docker-compose.kafka.yml | kafka-test |
| interop-wamp | docker-compose.wamp.yml | wamp-router-test |
| interop-rest-web | docker-compose.rest-web.yml | nginx-test |
| interop-rest-database | docker-compose.rest-database.yml | redis-test, postgres-test, mysql-test |
| interop-rest-email | docker-compose.rest-email.yml | mailpit-test, dovecot-test (built from `docker/dovecot`) |
| interop-rest-directory | docker-compose.rest-directory.yml | openldap-test |
| interop-rest-filetransfer | docker-compose.rest-filetransfer.yml | ftp-test, telnet-test |
| interop-rest-messaging | docker-compose.rest-messaging.yml | nats-test, prosody-test |
| interop-rest-infra | docker-compose.rest-infra.yml | rsyslog-test, coap-test |
| interop-ssh | (none for cells 2-4; `docker/sshd` image for cell 1) | lego-flow-sshd (port 2222) |

Crossbar maps container 8080 → host 8081 so the wamp group can share a host
with nginx (8080).

## Disabled tests

The following tests remain disabled pending further work:

| Test | Group | Reason |
|------|-------|--------|
| `WampInteropTest.testRpcCall` | `interop-wamp` | Crossbar assigns a new request ID for INVOCATION than the original CALL — spec vs Crossbar deviation under investigation (the other WAMP tests run in CI) |
| `RtspInteropTest` | `interop-rest-infra` | `bluenviron/mediamtx` reference found — design + implement |
| `SipInteropTest` | `interop-rest-infra` | `andrius/asterisk` reference found — design + implement |

## Tag conventions

- **Group tags are exact** — `-Pinterop.group=<g>` maps to JUnit
  `includeTags("<g>")`. A test tagged `interop-rest` (or any other
  non-group tag) runs ONLY in unfiltered local full-suite runs.
- **Local-only tests** with no CI group (dns, grpc, rtp, terminal×2,
  ssh×2 — the assumption-gated local-only verifications) deliberately
  carry `@Tag("interop-rest")` as their "not in any CI group" marker.
- **`failOnNoDiscoveredTests` is DEAD in Gradle 9** — a typo'd or
  empty group builds GREEN with zero result XMLs (verified
  2026-12-22: `-Pinterop.group=interop-rest-database` before the tag
  audit ran 0 tests and passed). Do not rely on it as a tag-typo
  guard; verify a group run produced result XMLs. The 2026-12-22 tag
  audit (18 tests sat on the non-group tag, 6 of 11 CI groups ran zero
  tests) is why.
