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
| `interop-web` | `interoperability-tests` (active) | nginx, caddy | HTTP (lego `HttpClient` on a real socket; curl-driven nginx checks), HTTP forward proxy BOTH client roles (lego `ForwardProxyServer` driven by curl — `HttpProxyInteropTest`; driven by the lego client — `HttpProxyCombinedInteropTest`, the combined http ↔ http-proxy chain incl. the 407 round trip and the reverse `ProxyHandler` edge), HTTP Basic auth both roles (lego `HttpServerHost` + `AuthMiddleware` driven by curl; lego client → nginx `auth_basic`), HTTP service branch both roles (lego `HttpClientService` → nginx; lego `HttpServerService` ← curl), HTTP/2 h2c (lego `Http2ClientService` → caddy:2 prior-knowledge h2c — `Http2InteropTest`: the full exchange, the HPACK new-name round trip both directions, multi-DATA-frame bodies both directions, persistent-connection reuse) |
| `interop-http3` | `interoperability-tests` (active) | aioquic 1.10.0 (built), caddy 2.11 (h3 edge) | HTTP/3 over QUIC — BOTH roles (lego `Http3ClientService` → aioquic server — `Http3AioquicInteropTest`: the full h3 exchange, the QPACK new-name round trip both directions, the body round trip, the persistent connection; caddy as h3 CLIENT → lego `Http3ServerService` origin — `Http3CaddyInteropTest`: the DCID demux, the SETTINGS exchange, the QPACK + body round trip through the proxy chain) |
| `interop-database` | `interoperability-tests` (active) | redis, postgres, mysql | Redis, PostgreSQL, MySQL |
| `interop-email` | `interoperability-tests` (active) | mailpit, dovecot (built) | SMTP, IMAP |
| `interop-directory` | `interoperability-tests` (active) | openldap | LDAP |
| `interop-filetransfer` | `interoperability-tests` (active; the gate also verifies the published leg FROM THE HOST — `expectHostPorts` 2121 + 30000-30009, D-57) | vsftpd, telnetd | FTP, Telnet |
| `interop-messaging` | `interoperability-tests` (active) | nats, prosody | NATS, XMPP |
| `interop-iot` | `interoperability-tests` (active) | modbus (pymodbus, built) | Modbus TCP |
| `interop-rpc` | `interoperability-tests` (active) | graphql (graphql-yoga + graphql-ws, built) | GraphQL over HTTP (lego client → yoga, curl → lego handler) + subscriptions (lego `GraphQLWebSocketClient` → graphql-ws) |
| `interop-grpc` | `interoperability-tests` (active; `expectHostPorts` 51070 — the gate verifies the published grpcio server leg from the host, D-57) | grpcio 1.62.1 (built, BOTH roles) | gRPC over h2c — BOTH roles (lego `GrpcClientService` → grpcio server: all four call types, the trailers-only error, the metadata echo, UNIMPLEMENTED — `GrpcGrpcioClientInteropTest`; grpcio one-shot client → lego `GrpcServerService` origin: the full contract + the client/result-file/server-record cross-check — `GrpcGrpcioServerInteropTest`) |
| `interop-upnp` | `interoperability-tests` (active; host-net netns — both services + the test JVM share ONE network namespace, the first group whose discovery leg is L2 multicast; `expectHostPorts` 5000 — the gate's 127.0.0.1 TCP probe rides the all-interfaces miniupnpd httpd listener) | miniupnpd 2.3.1 (Debian package) + upnpclient 2.0.3 (built, BOTH roles) | UPnP (SSDP + IGD + ContentDirectory) — BOTH roles (lego `ControlPoint` → miniupnpd IGD: the SSDP M-SEARCH legs incl. the ssdp:all USN set + the 200 OK ST-echo shape, the description fetch + SCPD validation, the `GetProtocolInfo`-style SOAP round trip — `UpnpUpnpdClientInteropTest`; upnpclient one-shot client → lego `MediaServerDevice`: discovery, the SCPD-validated `Browse` (the spec `BrowseDirectChildren` flag) over the container tree, the content-item fetch byte-exact, `GetProtocolInfo` — `UpnpMediaServerInteropTest`, verdict file on `interop-tests/results/`) |
| `interop-infra` | `interoperability-tests` (active) | rsyslog, californium, mediamtx + ffmpeg, ffmpeg-rtp, asterisk, net-snmp, bind9 | Syslog, CoAP, RTSP, RTP, SIP, SNMP, DNS |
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
./gradlew :interop-tests:test -PskipInteropTests=false -Pinterop.group=interop-web
./gradlew :interop-tests:test -PskipInteropTests=false -Pinterop.group=interop-ssh
```

Broker services come from the per-group compose files
(`docker-compose.core.yml`, `docker-compose.kafka.yml`,
`docker-compose.wamp.yml`, `docker-compose.*.yml` — each file contains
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
| interop-web | docker-compose.web.yml | nginx-test, caddy-test |
| interop-http3 | docker-compose.http3.yml | aioquic-test, caddy-h3-test |
| interop-database | docker-compose.database.yml | redis-test, postgres-test, mysql-test |
| interop-email | docker-compose.email.yml | mailpit-test, dovecot-test (built from `docker/dovecot`) |
| interop-directory | docker-compose.directory.yml | openldap-test |
| interop-filetransfer | docker-compose.filetransfer.yml | ftp-test, telnet-test |
| interop-messaging | docker-compose.messaging.yml | nats-test, prosody-test |
| interop-iot | docker-compose.iot.yml | modbus-test |
| interop-rpc | docker-compose.rpc.yml | graphql-test |
| interop-grpc | docker-compose.grpc.yml | grpcio-test (reference server, healthchecked), grpcio-client-test (one-shot reverse-cell client — NO healthcheck; exits 0/1 after its run, the host-side test polls its result file on `interop-tests/results/`) |
| interop-upnp | docker-compose.upnp.yml | upnpd-test (reference IGD, healthchecked — a GET /rootDesc.xml from the netns LAN IP), upnpclient-test (one-shot reverse-cell client — NO healthcheck; exits 0/1 after its run, the host-side test polls its verdict file on `interop-tests/results/`; both services `network_mode: host`) |
| interop-infra | docker-compose.infra.yml | rsyslog-test, coap-test, mediamtx-test, ffmpeg-publisher, ffmpeg-rtp, asterisk-test, snmpd-test, dns-test |
| interop-ssh | (none for cells 2-4; `docker/sshd` image for cell 1) | lego-flow-sshd (port 2222) |

Crossbar maps container 8080 → host 8081 so the wamp group can share a host
with nginx (8080).

**The `results/` volume** (grpc + upnp bind-mount `./results` for the
one-shot reference client's verdict file): the gate `mkdir -p results` as
the job user BEFORE `compose up` — on a fresh/recycled workspace the
directory is absent, and a missing bind-mount host directory is created by
the daemon as root:root 0755, which the test user cannot unlink from
(CI 142379619428: `AccessDeniedException` at
`UpnpMediaServerInteropTest.setUp` — the first `interop-upnp` CI run).

## Tag conventions

- **Group tags are exact** — `-Pinterop.group=<g>` maps to JUnit
  `includeTags("<g>")`. A test tagged `interop-local-only`
  (or any other non-group tag) runs ONLY in unfiltered local full-suite runs.
- **Local-only tests** with no CI group (terminal×2, ssh×2 — the
  assumption-gated local-only verifications — plus the legacy
  in-memory gRPC local-only class `GrpcInteropTest`; the gRPC
  protocol itself has the `interop-grpc` CI group with real
  grpcio in both roles) deliberately carry
  `@Tag("interop-local-only")` as their "not in any CI group" marker.
- **`failOnNoDiscoveredTests` is DEAD in Gradle 9** — a typo'd or
  empty group builds GREEN with zero result XMLs (verified
  2026-12-22: `-Pinterop.group=interop-database` before the tag
  audit ran 0 tests and passed). Do not rely on it as a tag-typo
  guard; verify a group run produced result XMLs. The 2026-12-22 tag
  audit (18 tests sat on the non-group tag, 6 of 11 CI groups ran zero
  tests) is why.
