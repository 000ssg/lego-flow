
# interop-tests — Module-Specific Notes

> **Project-wide conventions**: See [root AGENTS.md](../AGENTS.md) for requirements documentation, architecture practices, git commit rules, coding conventions, testing practices, JDK 25 features, and dual API design.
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
- The module has no `build.gradle.kts` of its own; its configuration lives
  in the root build script.
- No COMPLIANCE.md — tests validate interoperability, not spec compliance.
- **Docs sync rule**: every interop change (new protocol, reference,
  role, or CI group; a renamed compose file; a status change) updates
  `doc/ci-groups.md` AND `doc/COMPATIBILITY.md` in the same commit.
  `COMPATIBILITY.md` is the scoped reference/role/group matrix — NOT a
  per-feature checklist (feature-level spec coverage belongs in each
  protocol module's `doc/COMPLIANCE.md`; the previous unscoped version
  of this doc drifted into false "not implemented" claims).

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
| `docker-compose.kafka.yml` | interop-kafka | kafka (KRaft) |
| `docker-compose.wamp.yml` | interop-wamp | crossbar |
| `docker-compose.web.yml` | interop-web | nginx, caddy (h2c — JSON config `protocols: ["h1","h2c"]`; prior-knowledge only, no Upgrade support; host port 8443) |
| `docker-compose.database.yml` | interop-database | redis, postgres, mysql |
| `docker-compose.email.yml` | interop-email | mailpit, dovecot (built from `docker/dovecot`) |
| `docker-compose.directory.yml` | interop-directory | openldap |
| `docker-compose.filetransfer.yml` | interop-filetransfer | vsftpd, telnetd |
| `docker-compose.messaging.yml` | interop-messaging | nats, prosody |
| `docker-compose.iot.yml` | interop-iot | modbus (pymodbus, built from `docker/modbus-server`) |
| `docker-compose.rpc.yml` | interop-rpc | graphql (graphql-yoga 5.24.6 + graphql-ws 5.16.2, built from `docker/graphql-server`; the dual stack is forced — yoga 5.x has NO websocket transport, verified across 5.24.6/4.0.5/3.9.2) |
| `docker-compose.grpc.yml` | interop-grpc | grpcio 1.62.1 (built from `docker/grpcio` — ONE image, TWO services: the reference SERVER on 51070 (healthcheck = a real gRPC round trip) + the one-shot reverse-cell CLIENT that dials the lego origin at `host.docker.internal:51071` and writes its verdict to the shared `results/` volume — the host-side test polls that file, no docker CLI in the JVM) |
| `docker-compose.upnp.yml` | interop-upnp | miniupnpd 2.3.1 (Debian package — the maintained IGD lineage; `upnpc` is the in-VM live-verification oracle) + upnpclient 2.0.3 (pinned, built from `docker/upnpclient` — the one-shot reverse-cell client, NO healthcheck: it discovers the in-process lego `MediaServerDevice` over SSDP and writes its verdict to the shared `results/` volume — the host-side test polls that file). **Both services `network_mode: host`** — UPnP discovery is L2 multicast (SSDP 239.255.255.250:1900), the FIRST group where reference and lego side must share ONE network namespace; no published ports (the IGD httpd is the netns LAN IP:5000 — miniupnpd refuses 127.0.0.1 peers, "is not from a LAN"). The test JVM must run in that same netns (CI ubuntu: the runner's; locally: the Colima VM's — the in-VM JUnit-console run; the Mac-side run SKIPs on the reachability gate, never fails) |
| `docker-compose.infra.yml` | interop-infra | rsyslog, californium, mediamtx + ffmpeg (RTSP test pattern), ffmpeg-rtp (RTP/UDP publisher — the REVERSE direction: the container sends to `host.docker.internal:51060`, the test binds the host port; no published port), asterisk (mounted `docker/asterisk/pjsip.conf`), net-snmp (built from `docker/snmpd`), bind9 (built from `docker/bind9`, authoritative-only fixture zone on 51053) |
| `docker/sshd` (Dockerfile) | interop-ssh (cell 1) | OpenSSH 8.9p1 on 2222 |

## Local Environment — macOS / Colima (operational)

The laptop runs Docker under **Colima** (a Lima VM), not Docker Desktop.
One Colima default breaks half the interop groups silently:

- **Symptom**: a service's published **UDP** port silently times out from
  the host (datagrams drop in the VM boundary) while TCP on the SAME
  service works — read it as "the server is down" when the container is
  healthy. Affected locally: CoAP (5683/udp), SIP (5060/udp), Syslog
  (514/udp).
- **Root cause**: Colima's default `ssh` port forwarder does not forward
  UDP.
- **Fix (one-time, persists in `~/.colima/default/colima.yaml`)**:
  `colima stop && colima start --port-forwarder=grpc`.
- **Validation** (do not trust a missing echo — e.g. `nc -ul` prints to
  stdout and does NOT echo): send a datagram from the host and confirm
  receipt in the CONTAINER's logs / behavior, e.g. a raw SIP REGISTER
  against `127.0.0.1:5060` must get the 401 Digest challenge back.
- Applies only to local macOS runs; CI (ubuntu) forwards UDP normally and
  needs nothing.

The `ffmpeg-rtp` service (RTP interop) uses the REVERSE direction
(container→host via `host.docker.internal`, no published port) and hits a
second Colima quirk: the forwarder's relay socket holds
`127.0.0.1:51060`, and the forwarder TEARS DOWN the flow when the last
host-side socket closes (re-binding does not revive it). Operational rule:
recreate the container before each run —
`docker compose -f docker-compose.infra.yml up -d --force-recreate ffmpeg-rtp`.
The `SO_REUSEADDR` needed for the receiver's bind alongside the relay
socket is set inside the module (`media/rtp` `RtpTransport`); the test's
readiness failure message carries the recreate command.
