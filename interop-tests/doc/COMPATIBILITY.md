# Lego Flow — Interop Compatibility

## Scope

This document records which lego-flow protocols are verified against
**real reference implementations** — the pinned reference, the role(s)
exercised, and the CI group. It is the interop-status companion to
[ci-groups.md](ci-groups.md) (service pinning, test-level detail,
execution commands).

**What this document is NOT**:

- **Not a per-requirement spec-coverage matrix** — that lives in each
  protocol module's `doc/COMPLIANCE.md` (status per spec section + the
  test refs that prove it).
- **Not a feature checklist** — a per-protocol "feature × reference"
  matrix here would duplicate the 59 module compliance matrices and
  drift from them (the previous version of this document did exactly
  that: it claimed SSH KEX/auth, terminal 256/true color, and FTP
  STOR/RETR were not implemented — all false against the verified
  implementations — and listed reference services that no longer match
  the compose files: MailHog, pyftpdlib, ActiveMQ).

**Maintenance rule (mandatory)**: every interop change updates this
document in the same commit — a new protocol or reference, a new role,
a new CI group, a renamed compose file, or a status change. The same
rule applies to `ci-groups.md`; the two files are updated together.

## References verified in CI

Roles: the reference runs as the SERVER; "client" = lego-side client
driven against it. "Both roles" = an explicit reverse cell where the
reference (or a reference client) drives the lego-side server.

| Protocol | Reference implementation (pinned) | Roles | CI group |
|----------|-----------------------------------|-------|----------|
| HTTP/1.1 + forward proxy + Basic auth + HTTP/2 h2c | nginx, caddy 2.11 | both roles | `interop-web` |
| HTTP/3 over QUIC (RFC 9114/9000, QPACK) | aioquic 1.10.0, caddy 2.11 (h3 client) | both roles | `interop-http3` |
| MQTT 3.1.1 / 5.0 | mosquitto | client | `interop-messaging-core` |
| STOMP 1.2 | ActiveMQ Artemis | client | `interop-messaging-core` |
| AMQP 1.0 | RabbitMQ | client | `interop-messaging-core` |
| Kafka | Kafka (KRaft) | client | `interop-kafka` |
| WAMP 2.0 | Crossbar | client | `interop-wamp` |
| Redis (RESP) | Redis | client | `interop-database` |
| PostgreSQL (v3 wire) | PostgreSQL | client | `interop-database` |
| MySQL | MySQL | client | `interop-database` |
| SMTP (RFC 5321) | Mailpit | client | `interop-email` |
| IMAP4rev2 | Dovecot (built) | client | `interop-email` |
| LDAP v3 (RFC 4511) | OpenLDAP | client | `interop-directory` |
| FTP (RFC 959) | vsftpd | client | `interop-filetransfer` |
| Telnet (RFC 854) | telnetd | client | `interop-filetransfer` |
| NATS | NATS | client | `interop-messaging` |
| XMPP (RFC 6120/6121) | Prosody | client | `interop-messaging` |
| Modbus TCP | pymodbus (built) | client | `interop-iot` |
| GraphQL (HTTP + websocket subscriptions) | graphql-yoga + graphql-ws (built) | client | `interop-rpc` |
| gRPC (h2c) | grpcio 1.62.1 (built) | both roles | `interop-grpc` |
| UPnP/DLNA (SSDP + IGD + ContentDirectory) | miniupnpd 2.3.1 + upnpclient 2.0.3 (built) | both roles, host-net netns | `interop-upnp` |
| Syslog (RFC 5424) | rsyslog | client | `interop-infra` |
| CoAP (RFC 7252) | californium | client | `interop-infra` |
| RTSP 2.0 | mediamtx + ffmpeg | client | `interop-infra` |
| RTP/RTCP (RFC 3550) | ffmpeg-rtp (reverse: the container publishes to the host) | lego receiver | `interop-infra` |
| SIP (RFC 3261) | Asterisk | client | `interop-infra` |
| SNMP v3 (RFC 3411–3418) | net-snmp (built) | client (manager → agent) | `interop-infra` |
| DNS (RFC 1034/1035) | bind9 (built, authoritative fixture zone) | client | `interop-infra` |
| SSH (RFC 4251–4256) | OpenSSH 8.9p1 (Docker) + Apache MINA SSHD (in-process) | both roles, both stacks | `interop-ssh` (dedicated job) |

## Local-only verification (assumption-gated)

Not in CI: without the required reference the tests are SKIPPED, never
failed. The canonical list — MINA ↔ OpenSSH cells, the forced-gcm cell,
the 48-cell cipher/kex matrix (`scripts/ssh-interop.sh`), the terminal
emulator suites, the legacy in-memory gRPC class — is in
[ci-groups.md, "Local-only SSH verification"](ci-groups.md#local-only-ssh-verification-not-in-ci)
and the `interop-local-only` tag convention.

## Evidence discipline

The reference implementation is the ORACLE: the proof for a wire layout
is the reference parser/stack accepting our bytes (or rejecting
deliberately-wrong ones with the spec's error). Same-codebase round
trips and self-consistency checks exist alongside but are never the
proof (Protocol Fix Discipline / Wire Format Golden-Pin Discipline).
Per-module golden vectors and per-requirement test refs: each module's
`doc/COMPLIANCE.md`.
