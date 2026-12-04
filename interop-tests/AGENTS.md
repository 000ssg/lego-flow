
# interop-tests — Module-Specific Notes

> **Project-wide conventions**: See [root AGENTS.md](../../AGENTS.md) for requirements documentation, architecture practices, git commit rules, coding conventions, testing practices, JDK 25 features, and dual API design.
>
> This file only covers module-specific details not covered by the root guide.


## Module Purpose

The `interop-tests` module provides interoperability tests against reference
implementations (OpenSSH, MINA SSHD, nginx, mosquitto, redis, postgres, kafka,
crossbar, ...). It validates that Lego Flow protocol implementations work
correctly with production-grade servers and clients.

## Build Policy (critical)

- **NOT part of the normal build.** A plain `./gradlew test` / `mvn test`
  never compiles or runs this module. Opt-in only:
  `-PskipInteropTests=false` (Gradle) / `-DskipInteropTests=false` (Maven).
- On CI it runs **only in dedicated jobs** (`interoperability-tests`,
  `ssh-interop` in `.github/workflows/ci.yml`), enabled by the `run-interop`
  PR label.
- Locally it can be run any time with Docker services available.
- **Dependency mirror rule**: the Gradle dependency list in the root
  `build.gradle.kts` (`setupInteropTestsModule`) must stay in sync with
  `interop-tests/pom.xml` — same lego modules, same external reference
  implementations (MINA sshd 2.14, amqp-client, proton-j, bcprov). Adding an
  interop test against a new protocol requires updating **both** files.
  (A stale Gradle list is exactly what broke CI run 127880780880.)
- The module has no `build.gradle.kts` of its own; its configuration lives
  in the root build script.
- No COMPLIANCE.md — tests validate interoperability, not spec compliance.

## SSH Interop Scope

- **CI (4 cells, `ssh-interop` job)** — lego-flow in both roles against both
  reference stacks: lego client → OpenSSH sshd (Docker 8.9p1, port 2222);
  OpenSSH CLI → lego server (in-process); lego client → MINA server
  (in-process); MINA client → lego server (in-process).
  Details: [doc/ci-groups.md](doc/ci-groups.md).
- **Local-only periodic verification** (assumption-gated — skipped, never
  failed, without the reference): MINA ↔ OpenSSH
  (`SshOpenSShInteropTest`, `SshAesGcmInteropTest`) and the 48-cell
  cipher/kex matrix (`scripts/ssh-interop.sh`).
- Before re-testing or touching SSH wire-format behavior, read the FREEZE
  registry (`network/ssh/FINDINGS.md`, and
  `network/ssh/doc/plans/claude-fixes/WIP.md`) and
  [doc/CYCLING_PREVENTION.md](doc/CYCLING_PREVENTION.md): the earlier fix
  effort cycled because fixes were applied without that evidence.

## Reference Servers

Per-group Docker Compose files (each group owns exactly its services):

| Compose file | Group | Services |
|--------------|-------|----------|
| `docker-compose.core.yml` | interop-messaging-core | artemis, rabbitmq, mosquitto |
| `docker-compose.kafka.yml` | interop-kafka | kafka |
| `docker-compose.wamp.yml` | interop-wamp | crossbar |
| `docker/sshd` (Dockerfile) | interop-ssh (cell 1) | OpenSSH 8.9p1 on 2222 |
