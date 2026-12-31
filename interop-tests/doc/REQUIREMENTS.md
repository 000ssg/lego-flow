# Interop-Tests Module — Requirements Evolution

## Module Timeline Overview

- **Start Date**: 2026-07-29
- **Purpose**: Protocol interoperability tests against real reference server implementations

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

## 2026-12-22: interops-ext — LDAP interop fixed + re-enabled (8/8)

### Reference server environment (osixia/openldap 2.x)
`docker-compose.rest-directory.yml` rewritten against the 2.x env contract
(verified live on 2.6.15): the 1.x `LDAP_*` vars are silently ignored — the
bootstrap reads `OPENLDAP_BOOTSTRAP_*` from the baked-in
`/container/environment/.env.bootstrap`; Docker env overrides that file;
passwords must be PRE-HASHED (`*_PASSWORD_HASHED`, the bootstrap only accepts
hashed values and generates a random one when empty). Pinned: suffix
`dc=example,dc=com`, argon2 hash of "admin" for both data/config roots.
Compose `$`-segments in the hash escaped (`$$`). No persistence volumes —
the bootstrap runs only on an empty data dir, so a stale volume would trap
the first bootstrap's suffix/password. The image ACL blocks anonymous
searches → the healthcheck probes with an authenticated bind on 127.0.0.1,
and the test binds the shared client in `@BeforeAll`.

### Test rewrite
`LdapInteropTest` re-enabled (was `@Disabled`) and extended to 8 tests:
connection (rebind on the authenticated session), admin bind (fresh
connection), search-all-entry-types (present), search-filter-equality,
search-filter-present (base-scope AND), search-filter-extensible,
search-filter-or, close-gracefully. Unique service name per fresh client.

### Implementation fix (lego-flow-ldap — see module doc/REQUIREMENTS.md)
The two failing filter tests traced to lego's spec-canonical WRAPPED filter
encoding, which the OpenLDAP ecosystem (client AND server) does not use:
- AVA filters [3]/[5]/[6]/[8]: wrapped `30` inside the application tag →
  OpenLDAP misparsed ("decoding attrs error" + disconnect). libldap is flat
  (`ber_printf "t{soN}"`), OpenLDAP `get_ava` reads `"{mm}"`.
- AND [0] / OR [1]: the filter list wrapped in a 0x30 SEQUENCE → OpenLDAP's
  `get_filter_list` saw an unknown tag and silently skipped it
  (`SLAPD_COMPARE_UNDEFINED` — zero entries, no error).
- ExtensibleMatch [9]: components wrapped in 0x30 → server drops the
  connection (verified by raw-socket probe); flat is accepted.
- CompareRequest [55] (universal 0x30 AVA) and Substrings [4] (0x30
  SEQUENCE OF) verified CORRECT against `do_compare`/`get_ssa` — unchanged.
Encoder changed; decoder already dual-accepting; golden-byte pins added to
`LdapFilterCodecRoundTripTest` (round-trips had passed with the broken wire
forms — the round-trip-is-not-proof case).

### Extensible entry-matching caveat (server-side, verified)
In this reference configuration the MRA evaluates to zero entries for EVERY
client — the libldap CLI and a byte-captured ldap3 request (byte-identical
to lego's) both get zero entries, clean SUCCESS. The interop test therefore
asserts the wire-level contract (accepted, clean result, any returned entry
matches the assertion) rather than the entry count; the exact bytes are
pinned at unit level in the ldap module.

### Verification
- interop-rest-directory 8/8 against osixia/openldap 2.6.15 (container
  healthy; authenticated searches return the base entry — the admin entry
  is ACL-hidden from search results).
- lego-flow-ldap: 265/265 unit tests (was 262; +3 wire-form pins).

## 2026-12-22: interops-ext — IMAP interop fixed + re-enabled (12/12 with SMTP); CI group tag audit

### Request
Standing directive: fix all remaining disabled interop tests with thorough
investigation of references/problems; proper fixes (to implementation if
needed, to tests/configurations if implementation seems ok).

### Problem
`ImapInteropTest` was `@Disabled` ("Dovecot config compatibility issues
with the official image") and excluded from the rest-email compose file.

### Root cause A — no usable reference image
There is NO official Dovecot image on Docker Hub: the bare `dovecot`
repository is a community organization whose pulls are restricted
(anonymous pull: "repository does not exist or may require docker login";
registry 401 even with a pull token). Fix: the reference is now BUILT
from the distro package — `docker/dovecot/Dockerfile`
(`debian:trixie-slim` + `dovecot-core dovecot-imapd` = Dovecot 2.4.1),
built natively per platform (arm64 local, amd64 CI; no cross-arch
emulation). Identity `test`/`test` (passwd-file), one seeded message in
INBOX so SELECT/FETCH read real data. Compose service `dovecot` with a
bash `/dev/tcp` banner healthcheck (`$$line` escaped for compose
interpolation); CI rest-email entry waits on `dovecot-test` and the
`up -d` step gained `--build` (no-op for image-only services).

### Root cause B — the Dovecot 2.4 config format (six changes, each
verified live against the installed binary; the disabled-test note named
only the first two)
1. `dovecot_config_version` must be the FIRST setting and a supported
   version (`2.4` rejected: "Currently supported versions are:
   2.4.0 2.4.1 2.4.2 2.4.3 2.4.4").
2. `dovecot_storage_version` is new in 2.4 (master service setting —
   x.y.z pin, range 2.3.0..running version; confirmed in the downloaded
   2.4.1 source, src/lib-master/master-service-settings.c).
3. `mail_location` was REMOVED in 2.4 — the storage is
   `mail_driver = maildir` + `mail_path = ...`.
4. `disable_plaintext_auth` was removed; successor `auth_allow_cleartext`
   (default no — without it LOGIN fails [PRIVACYREQUIRED]).
5. passdb/userdb blocks must be NAMED, and the passwd-file driver's path
   moved from `args` to `passwd_file_path` (2.4 driver registers only
   `passwd_file_path`).
6. The passwd-file users line is 7 slots `user:pass:uid:gid:gecos:home:
   shell` (src/auth/db-passwd-file.c): a 6-field line shifts uid/gid
   ("invalid GID 'Test User'"); the users file needs the empty pass slot
   (`test::1000:1000::/home/test:`, verified with `doveadm user test`).

### Test change (no module change — the client core is fine)
`ImapInteropTest` rewritten: service-branch `ImapClientService` (D-29
module default; `doConnect` does greeting + LOGIN and throws on failure),
tag `interop-rest` → `interop-rest-email` (the old tag matched no CI
group), host default `127.0.0.1` (build.gradle.kts + interop-tests/pom.xml
mirrored; `interop.imap.timeout` added). Five tests: connect+login (NOOP),
LIST, SELECT (seeded count/UIDVALIDITY/read-write), FETCH (non-literal
items — the client's single-line FETCH parse cannot reassemble multi-line
literal bodies; the body path is covered by the module's in-memory E2E),
graceful close (LOGOUT) on a dedicated connection.
`SmtpInteropTest` carried the same bogus tag (the rest-email CI group ran
ZERO tests before): retagged `interop-rest-email`, host default
`127.0.0.1`.

### CI group tag audit (found while in here)
18 interop tests carried `@Tag("interop-rest")` — a non-existent group —
so 6 of 11 CI groups (rest-web, rest-database, rest-email,
rest-filetransfer, rest-messaging, rest-infra) discovered ZERO tests, and
the `failOnNoDiscoveredTests` guard is dead in Gradle 9 (an empty group
builds GREEN — verified locally). 14 classes retagged to their ci-groups.md
groups (all 12 re-enabled active tests were green in the 2026-12-21 local
full-suite run). The 7 local-only tests (dns, grpc, rtp, terminal×2,
ssh×2) keep the non-group tag by design — documented in doc/ci-groups.md
(Tag conventions).

### Verification (compose path = the CI path, `up -d --build`)
- interop-rest-email 12/12 — ImapInteropTest 5/5 + SmtpInteropTest 7/7,
  against Dovecot 2.4.1-4 (built) + mailpit; both containers healthy.
- Reference flow verified first with python imaplib (LOGIN/LIST/SELECT/
  SEARCH/FETCH/ENVELOPE/LOGOUT) — the evidence gate before the lego run.

## 2026-12-22: interops-ext — WAMP RPC interop fixed + re-enabled (4/4 with Crossbar 20.12.3); spec copies pinned in messaging/wamp

### Request
Fix `WampInteropTest.testRpcCall` (the last of the disabled WAMP tests) with
the Protocol Fix Discipline evidence gate (spec text + reference source +
live capture).

### Root cause — the recorded disabled reason was a misdiagnosis
The @Disabled reason claimed "the WAMP 2.0 spec says the INVOCATION request
ID should match the CALL's, but Crossbar 20.12.3 assigns a new ID". Three
independent sources show the opposite:

1. **Spec** (wamp-proto, WAMP 2.0 IETF draft, docName
   `draft-oberstet-hybi-crossbar-wamp-04`, 2025-09-16 — see
   `messaging/wamp/doc/specs/` for the pinned copies): the INVOCATION
   `Request` is "a sequential ID in the _session scope_, incremented by the
   Dealer and used to correlate the *Callee's* response with the request".
   Crossbar's fresh per-forwarding ID is spec-correct. The spec-mandated
   callee response is `[YIELD, INVOCATION.Request|id, Options|dict,
   YIELD.Arguments|list]` (code 70); RESULT (50) is router→caller only
   (`[RESULT, CALL.Request|id, ...]`).
2. **Reference source** (Crossbar 20.12.3, read from the RUNNING container —
   the 20.12.3 layout is `crossbar/router/dealer.py` + `router.py`;
   `_routerbase.py` no longer exists): `processCall` assigns
   `invocation_request_id = self._request_id_gen.next()`; `processYield`
   looks up `yield_.request` in `self._invocations` and replies
   `message.Result(invocation_request.call.request, ...)` — the original
   CALL id, per spec. An inbound `Result` from a client falls into the
   dispatch `else` → `ProtocolError("Unexpected message Result")` → the
   session is ABORTED.
3. **Live capture** — the fixed test against the running Crossbar: 4/4 pass,
   0 skipped.

**The actual bug**: the test's callee handler answered the INVOCATION with
`new WampMessage.Result(inv.requestId(), ...)` (code 50). The request ID was
already correct (`inv.requestId()` = the INVOCATION's own id); Crossbar
aborted the callee session on the inbound Result, so the caller's RESULT
latch timed out. One-line fix: `new WampMessage.Yield(inv.requestId(),
Map.of(), List.of(sum))`; @Disabled removed; the method now carries a
comment citing the spec section + the Crossbar dispatch behavior.

### No lego implementation change
`messaging/wamp`'s `Dealer` already implements the spec contract (own
invocation-id counter, pending map keyed by it, `handleYield` → RESULT with
the CALL request id). Spec copies moved into `messaging/wamp/doc/specs/`
(per user directive — protocol specs live in the protocol module) with
source URLs + clone commit in its README.

### Verification
- `./gradlew :interop-tests:test -PskipInteropTests=false -Pinterop.group=interop-wamp`
  → WampInteropTest 4 tests, 0 skipped, 0 failures (result XML verified —
  the group-tag lesson: exit code alone is not proof), against Crossbar
  v20.12.3 (`crossbario/crossbar:latest`, amd64 emulated on arm64 host).

## 2026-12-22: interops-ext — RTSP + SIP interops designed, implemented, verified (rest-infra group complete); macOS/Colima UDP operational note

### Scope
- **`RtspInteropTest` (4 tests, was disabled)** — reference `bluenviron/mediamtx:1.23.0` + `jrottenberg/ffmpeg` (endless lavfi testsrc over RTMP; the mediamtx RELEASE build has no built-in test source — verified absent from the binary). Neither container ships a shell, so readiness is polled by the test (bounded DESCRIBE retry, 30 s D-38 budget) and the ffmpeg entrypoint is a retry loop. Client = the new socket-branch `RtspConnection` (media/rtsp). The gortsplib contract was verified by RAW PROBES before the lego run (evidence gate): SETUP must target the media control URL from the SDP (`a=control:trackID=0`) — the base URL gets 400 (pinned as a test); `client_port` is mandatory in the Transport header even for interleaved; PLAY/TEARDOWN target the base URL with Session; PLAY answers with `RTP-Info: seq=,rtptime=`.
- **`SipInteropTest` (3 tests, was disabled)** — reference `andrius/asterisk` (Asterisk 24.0.0, pjsip 2.17). The image ships a BLANK sample pjsip.conf; `docker/asterisk/pjsip.conf` (UDP transport + endpoint/auth/AOR `1000`, `max_contacts=1`) is mounted, with the three verified Asterisk pitfalls in its comments (endpoint section ID = From username verbatim or the request is dropped; AOR section ID = username or 404; `max_contacts >= 1` or 403 before auth; plus the pre-routing default-realm 401 that does NOT prove the AOR exists). The full 401 → authenticated 200 (Contact echo, Expires, Server, To-tag) → authenticated unregister 200 flow is the register test; the unauthenticated-challenge test pins the Digest challenge shape; the wrong-password test pins a non-2xx. New `SipDigest` (media/sip, RFC 3261 §22.2.3) computes the credentials; `SipRegistrationClient` now sends a fresh branch per request — reusing one branch made pjsip answer 400 "Retransmission with different CSeq", the real blocker (visible only in a raw response dump). The client binds a FIXED port (`interop.sip.clientport`, 39001): a run interrupted after the 200 leaves a binding (expires 3599) that a fresh-ephemeral-port contact cannot enter (max_contacts=1 → 403), while an identical Contact URI REPLACES it.
- **`AGENTS.md`** — the per-group compose table completed (all rest-* groups) + the operational macOS/Colima environment note (per user request): the Colima default `ssh` port forwarder silently drops published UDP (CoAP/SIP/Syslog symptom: UDP port times out from the host while TCP works); fix `colima stop && colima start --port-forwarder=grpc` (persists in `~/.colima/default/colima.yaml`); validation = send a datagram and confirm receipt via the container's logs/behavior — a missing echo is NOT proof (nc -ul prints, does not echo). This also CORRECTS the earlier "Docker Desktop for macOS" attribution of the same symptom (WIP §8.6).
- **`doc/ci-groups.md`** — rest-infra row: mediamtx+ffmpeg and asterisk services, all four protocols active (RTSP/SIP no longer disabled); the now-empty "Disabled tests" section removed.
- **Build defaults**: `interop.rtsp.*` / `interop.sip.*` host defaults 127.0.0.1 (pom.xml + build.gradle.kts, mirrored per the dependency rule).

### Verification
- interop-rest-infra via the compose path (`up -d`, the CI path): RTSP 4/4, SIP 3/3 — result XML verified (exit code alone is not proof).
- Colima fix re-verified end-to-end: raw UDP REGISTER from the host → 401 Digest challenge from Asterisk; CoAP reachable through Docker again after the switch.
- `:lego-flow-sip:test` + `:lego-flow-rtsp:test` all green.

## 2026-12-22: interops-ext — CI 138133924006 fixed (kafka marker-send race, RTSP firstSent contract) + interop groups renamed: the "-rest" suffix dropped

### CI 138133924006 — three failing interop jobs (MqttMosquittoInteropTest fixed in messaging/mqtt + service, see those module entries)
- **`KafkaKRaftInteropTest.testTransactionAbort`** (interop-kafka) — the one-shot LEO read returned 1 instead of 2: the test's premise ("EndTxn success guarantees the marker was appended before the response") is FALSE for the reference broker — Kafka 3.6.0's (cp-kafka 7.6.1) `TransactionCoordinator` issues `responseCallback(Errors.NONE)` and only THEN queues the abort marker (`txnMarkerChannelManager.addTxnMarkersToSend` — an asynchronous, retried coordinator produce). A one-shot `ListOffsets` inside that window reads record-only (LEO=1); under CI load the window was open at check time. Fix: the check now POLLS `ListOffsets` to the eventual state (30 s D-38 scale, 500 ms cadence) and asserts LEO reaches 2; the comment cites the source behavior. A marker that never lands inside the budget is a real failure, not a flake.
- **`RtspInteropTest.testSessionFlowSetupPlayTeardown`** (interop-infra) — the PLAY 200's `RTP-Info` value was `url=rtsp://127.0.0.1:8554/testsrc/trackID=0` with no `seq=`/`rtptime=`. Evidenced in the gortsplib v5.8.0 source (the version mediamtx 1.23.0 pins): `serverStreamFormat.rtpInfoEntry(now)` returns nil until the format has sent its FIRST packet to a reader (`firstSent`), `generateRTPInfo` falls back to a URL-only entry, and the session writer starts only AFTER the PLAY response is sent (`chAsyncStartWriter`) — so the FIRST PLAY of a freshly created stream deterministically answers 200 OK with a URL-only entry. Invisible locally (dev runs had already set firstSent on the long-lived stream), 100% on a fresh CI container. Additionally: gortsplib sets RTP-Info ONLY on the PrePlay→Play transition — a re-PLAY answers 200 WITHOUT the header. Fix: the test pins the always-present part (`RTP-Info` with the media URL on the first PLAY) and drives the full entry (`url=,seq=,rtptime=`) with LATE-JOINING clients — while the first client keeps playing, or the stream's firstSent resets and the loop would never converge. 30 s budget; the last value is the assertion diagnostic.

### Rename: `-rest` dropped from all interop group names (user request — the groups are category-grouped now, "rest" no longer means anything)
- `interop-rest-{web,database,email,directory,filetransfer,messaging,infra}` → `interop-{web,database,email,directory,filetransfer,messaging,infra}`: `@Tag` on every affected test class, the `interoperability-tests` matrix (group values + comments) in `.github/workflows/ci.yml`, `doc/ci-groups.md`, `README.md`, `AGENTS.md`, `doc/ARCHITECTURE.md` (the compose table + CI section brought current — the doc predates the per-group compose era).
- Compose files renamed to match: `docker-compose.rest-<x>.yml` → `docker-compose.<x>.yml` (git mv), references updated (ci.yml matrix `file:`, all docs, the docker/dovecot Dockerfile, the asterisk pjsip.conf header).
- The bare `@Tag("interop-rest")` "not in any CI group" marker (7 local-only tests: dns, grpc, rtp, terminal×2, ssh×2) renamed `@Tag("interop-local-only")` — with no `interop-rest-*` groups left, the old name reads as a group it isn't; the Tag conventions in `doc/ci-groups.md` updated.
- History docs (REQUIREMENTS.md, REVIEW snapshots, plan ledgers' narrative sections) keep the old names — append-only.

### Verification
- `interop-infra` 9/9 × 4 runs including TWO cold starts (mediamtx+ffmpeg restarted → fresh stream → the URL-only first-PLAY path actually exercised); `interop-messaging-core` 15/15 × 3; `interop-kafka` 7/7 × 3; `interop-web` 5/5, `interop-directory` 8/8 — the renamed `-Pinterop.group=<name>` filter verified end-to-end against the renamed compose files. Result XML verified throughout.

## 2026-12-23: interops-ext — CI 138384964604 filetransfer job fixed (vsftpd passive ordering, one-login-per-session, FEAT-gated MLSD) + the interop verification protocol

### CI 138384964604 — "ftp-related interop fail regularly" — four distinct root causes, all proven live before fixing
1. **vsftpd passive data-connection ordering deadlock** — the client sent the transfer command and waited for 150 while vsftpd 3.0.5 waited for the client's passive data connection before answering 150 to ANY data command (NLST/LIST/MLSD — and RETR/STOR too: verified, the family-wide behavior). Fixed in `network/ftp` (`FtpClient.transferData`: passive data connection opens before the transfer command; active keeps 150-first). Entry: network/ftp/doc/REQUIREMENTS.md.
2. **One login per session** — vsftpd correctly (RFC 959) rejects USER on an already-authenticated session with 530 "Can't change from guest user". The per-test `client.login()` calls on the shared PER_CLASS connection failed from the second test on (JUnit's deterministic-but-unordered method run order). Fix: `ensureLoggedIn()` guarded by `FtpClient.isLoggedIn()`; the 230 assertion lives in the guard (runs on whichever test performs the session's first login — `testLogin` included, which previously kept an unconditional login).
3. **MLSD against a reference that lacks it** — vsftpd 3.0.5 (newest in both ubuntu:22.04 AND ubuntu:24.04 — `apt-cache policy` verified; the canonical release host vsftpd.beasts.org is dead) does not implement MLST/MLSD (RFC 3659): live `MLSD` → "500 Unknown command"; FEAT advertises EPRT/EPSV/MDTM/PASV/REST STREAM/SIZE/TVFS only. An unconditional MLSD test can never pass against this reference. Per RFC 3659 §2 the exercise is now CAPABILITY-GATED: `Assumptions.assumeTrue(client.supports("MLSD"))` → skip with the reason, never fail. New `testFeatReportsAdvertisedExtensions` asserts the adaptation contract against the live reference (the advertised set contains SIZE+MDTM; MLSD reads false — the client sees the limitation and adapts; the MLSD parser stays covered by the network/ftp unit surface).
4. **Telnet raw-echo test silently skipped on every run** — `readNBytes(256)` against busybox telnetd `-l /bin/login` (which sends a short login prompt then waits) socket-timeouts → TestAbortedException("not available") every run — the raw-echo surface had never been verified anywhere. Fix: a single best-effort read under soTimeout (a silent server is a valid RFC 854 state) + host default `localhost` → `127.0.0.1`. It now runs and passes.

### Environment findings (verify the environment before trusting the harness — user directive)
- `docker/ftp-server` config repairs, each proven live: (a) `anon_mkdir_write=YES` was a TYPO — vsftpd treats an unknown option as FATAL and dies at startup; this is the CI 138384964604 trigger (the container sat unhealthy for the full 180 s health budget with an EMPTY log — the message went to fd 0, see next bullet). Correct: `anon_mkdir_write_enable` / `anon_other_write_enable`. (b) `/run/vsftpd/empty` — the compiled-in `secure_chroot_dir` is created by the package postinst on a live system but NOT inside the image, so an anonymous login died with "500 OOPS: ... not found: directory given in 'secure_chroot_dir'" while the TCP healthcheck still passed. (c) `anon_umask=0000` — vsftpd's compiled-in anon_umask is 077 (tunables.c), so an anonymous STOR produced 0600 files and the next anonymous RETR failed with 550.
- Container `Exited (139)` × 3 during the work (vsftpd SIGSEGV: no kernel-log record, empty container log, `oom=false`). Has NOT recurred under sustained load (several full group runs + session probes); open observation — monitor, do not fix without a recurrence with evidence.
- `0<&2` in the image CMD: vsftpd writes fatal config errors to fd 0 — with the default stdin (/dev/null) they were silently swallowed (the original CI 138384964604 empty-log mystery); fd 0 → the stderr target makes them land in `docker logs`, and a crash now EXITS the container instead of being masked.
- Colima (limactl grpc forwarder) verified end-to-end for BOTH the control (21) and the passive (30000-30009) paths — container eth0 counters + pcap + VM-local A/B runs were used to separate host-boundary effects from container behavior; the forwarder was NOT the fault (the deadlock reproduced VM-local).
- Port-conflict lesson (user): check the environment for conflicts before configuring — a stale published-port mapping / second listener on 127.0.0.1:21 reads as a mystery server; the protocol gate now includes verifying which backend the forwarded port actually routes to (docker-proxy `-container-ip` in the VM).

### The interop verification protocol — now DEFAULT, never skipped (user directive; WIP.md execution tracking assumed)
Before ANY interop commit, for every group touched:
1. `docker compose -f <group>.yml up -d --build` — the group's services must reach healthy.
2. Run exactly the group: `./gradlew :interop-tests:test -PskipInteropTests=false -Pinterop.group=<group>`.
3. RECONCILE the per-class result XML: every test method of the group is accounted for — passed, explicitly skipped with a reason, or disabled with a reason. Exit code alone is not proof.
4. Record the group run (counts + date) in `doc/plans/WIP.md`; the commit message claims only what the XML proves.

Why it exists: the earlier "all interop groups now pass" close (2026-12-21, "252 tests, 0 failed") did not cover this group — the `@Tag("interop-rest")` hole (§8.9) excluded it from every CI group, and the local "full suite" line was not a per-group reconciliation — the deterministic 530/500 faults could never have passed, so the group was effectively never executed anywhere before CI 138384964604 surfaced it.

### Results (this entry)
`interop-filetransfer` — FtpInteropTest 10 (0 fail; 1 skip = MLSD capability-gated, explicit reason), TelnetClientInteropTest 6, TelnetServerInteropTest 23 (the previously-always-skipped raw echo now runs and passes) — **39 tests, 0 failures, 1 reasoned skip**. `:lego-flow-ftp:test` 550/550. Result XML verified.

## 2026-12-23: SNMP interop — implemented + verified against net-snmp (interop-infra)

`SnmpInteropTest` (group `interop-infra`, reference: net-snmp 5.9.4 agent built from `docker/snmpd`, pinned v2c community + v3 authPriv user) covers v2c on the socket branch (GET, GETNEXT walk step, absent-OID semantics per RFC 1901 §4.1.2 — noError + noSuchObject VALUE) and v3 on the service branch (the full RFC 3414 §4 bootstrap: noAuthNoPriv probe → agent REPORT (usmStatsUnknownEngineIDs) carrying the engine identity → key localization → authPriv GET round trip; wrong passphrase → REPORT (usmStatsWrongDigests) surfaced as `SnmpReportException` — never a success, never a hang).

Five wire-format defects in the `network/snmp` module, each proven against spec text + net-snmp source + live captures before fixing and pinned with golden vectors from reference bytes (the full record is in network/snmp/doc/REQUIREMENTS.md):
1. v2c/v3 PDU layout — extra inner SEQUENCE (RFC 1901 §3.3 is a direct-TLV context-tagged SEQUENCE); net-snmp silently dropped the wrapped form.
2. **RFC 3412 §4.3 ScopedPduData CHOICE** — with privacy the v3 msgData field is the bare ciphertext OCTET STRING (the whole ScopedPdu encrypted); the module encoded the ciphertext inside a ScopedPdu SEQUENCE (net-snmp silently discarded the request) and decoded only the SEQUENCE arm (every net-snmp encrypted response failed decode; the service manager's `onDatagram` swallowed the exception and the exchange read as a timeout). Both arms now encode and decode.
3. AES privacy was CFB8 (JCA `AES/CFB` default); RFC 3826 is CFB128 — same length, different bytes.
4. REPORT PDU (RFC 3416 tag [8]) unknown to the codec; net-snmp emits it for discovery and security rejections (varbind value Counter32, not Opaque).
5. v2c absent-OID test premise (v1-style errorStatus) — verified live, fixed to the v2c semantics.

Plus: dead 3-element v1/v2c message guard (rejected every v2c decode), and the RFC 3414 A.2 golden-key pin (1 MB expansion; independent-implementation values; proven live — the agent verified our request HMAC, we verified its response HMAC).

### Results (verification protocol: compose up + healthy → run the group → reconcile per-class XML → WIP.md §8.16)
`interop-infra` — CoapInteropTest 1, RtspInteropTest 4, SipInteropTest 3, SnmpInteropTest 5, SyslogInteropTest 1: **14 tests, 0 failures** (per-class result XML verified; server-side traces confirmed per service — rsyslog log entry, mediamtx RTSP session, asterisk REGISTER challenge/auth/unregister, net-snmp usmStats counter deltas, CoAP response content asserted client-side). `:lego-flow-snmp:test` 341/341 incl. the golden vectors.

## 2026-12-23: DNS interop — implemented + verified against bind9 (interop-infra)

`DnsInteropTest` (group `interop-infra`, reference: bind9 9.20 built from `docker/bind9` — the same ISC nameserver production deployments run; authoritative-only `recursion no` with a mounted fixture zone on non-standard port 51053) replaces the pre-effort test, which queried **8.8.8.8 externally** and asserted only the rCode — a green run proved the query left the machine, nothing about the records parsed. The fixture zone (`interop.example` + a conventional /24 `in-addr.arpa`) is the ground truth; every test asserts the exact values it placed there, with no outbound DNS (deterministic on CI runners without egress):

- A / AAAA (byte-compared — `Inet6Address.getHostAddress()` is platform-format-dependent) / CNAME + answer-section chase / MX (+A glue) / TXT / SOA (all seven fields) / NS / SRV (+A) / PTR.
- NXDOMAIN and NODATA with the zone SOA parsed from the AUTHORITY section (RFC 2308) — the authority section was never exercised before.
- The TCP-framed round trip (2-byte length prefix, one exchange per connection).
- **The TC→TCP fallback (RFC 1035 §4.2.2), proven dead against the wire and fixed**: lego's own server answers TC with a clean zero-record response (decodable); bind9 truncates the datagram at 512 bytes MID-RECORD (undecodable) and the client's decode-and-drop path timed out instead of falling back. Fix (network/dns): `DnsCodec.decodeHeader` recovers the intact 12-byte header from a truncated datagram in both client branches. Live proof: a 1069-byte answer (4×255 B TXT) that cannot fit in a 512-byte UDP datagram without EDNS — the pass IS the fallback. Plus EDNS0 OPT (RFC 6891): a 4096 buffer makes bind9 deliver the same answer whole over UDP.
- Fixture pitfall caught live: the first reverse zone used the full IP name as origin, where relative owner `1` dot-joins to `1.1.2.0.192.in-addr.arpa` (PTR served at the wrong name); the conventional /24 zone makes `1 IN PTR` correct and exercises real relative-owner semantics.

### Results (verification protocol: compose up + healthy → run the group → reconcile per-class XML → WIP.md §8.17)
`interop-infra` — CoapInteropTest 1, DnsInteropTest 14, RtspInteropTest 4, SipInteropTest 3, SnmpInteropTest 5, SyslogInteropTest 1: **28 tests, 0 failures** (per-class result XML verified, fresh timestamps; bind9 dig probes confirm the served values). `:lego-flow-dns:test` 525/525 (badge 521 → 525) incl. `DnsClientTruncatedResponseFallbackTest` (the raw bind9 truncated-dagram shape, self-hosted), the codec header-recovery pin, and the service-branch wire-truncation E2E pin.

## 2026-12-24: RTP interop — implemented + verified against a live ffmpeg H.264 stream (interop-infra); the REVERSE container→host direction under Colima

### Scope
`RtpInteropTest` (group `interop-infra`, 2 tests) replaces the pre-effort 1-test in-memory stub (tagged local-only) — the RTP surface had never been verified against the wire. The reference is a NEW compose service `ffmpeg-rtp` (jrottenberg/ffmpeg, an endless lavfi testsrc → libx264 → `udp://host.docker.internal:51060`, entrypoint retry loop, cmdline healthcheck). It is the REVERSE direction of every other interop in this module: the CONTAINER publishes and the TEST binds the host port (wildcard `0.0.0.0:51060` — datagrams arrive via the docker bridge, not loopback); no published port.

### What the tests assert live (the wire contract, verified against an independently captured reference)
1. `testReceivesFfmpegH264RtpStream` — a 100-packet sample of the live stream: PT 96 (the auto-negotiated `a=rtpmap:96 H264/90000`), payload non-empty, contiguous 16-bit CIRCULAR sequence span (signed-delta ordering from the sample median — reordering auto-normalized, wrap-safe), timestamp steps exact multiples of 3600 ticks (25 fps / 90 kHz clock), NAL frame-start bytes per RFC 6184 (SPS/PPS/IDR/STAP-A/FU-A types), marker semantics (marker ONLY on the final fragment of a frame; a complete frame boundary must end marked; the marker-mid-run count is zero), ≤1% in-transit loss (a vnet drop under a whole-JVM stall is environmental; a codec defect corrupts FIELDS and is asserted at 100%), duplicate/late zero, A.8 `participant.jitter()` in range, and the per-SSRC buffer accounting (the consumer is a SINK — it receives at insert and never polls, so `totalReceived`/`size` are asserted, not `totalPlayed`).
2. `testForeignSsrcIsIsolatedFromTheStream` — 200 foreign-SSRC datagrams (stream-adjacent sequence numbers, real last timestamp, 20-byte payload, raw `RtpCodec.encode`d) injected on the same port: the foreign source gets its own buffer (≥198 received) and the stream's duplicate/late counters stay zero. This is REAL — stray SSRCs (a PT72 16-byte packet, 0xeed6* SSRCs, one packet each) appear in every live capture of this host; the module's single-shared-buffer state (pre-fix) would have been corrupted by them.

### Module defects fixed on the way (full record: media/rtp/doc/REQUIREMENTS.md)
D1 per-SSRC jitter buffers (RFC 3550 §3.6/§6.4.2), D2 real A.8 jitter (the compliance matrix had claimed "✅ Implemented" citing `adaptDelay()` — a DIFFERENT mechanism; the smnp "assumed, not verified" shape), D3 receiver E2E, D4 real RFC 8.2 collision resolution, D7 codec fresh-buffer-per-call, D8 SO_REUSEADDR on the transport.

### Colima flow-lifecycle finding (operational — in `AGENTS.md` + WIP.md §8.18)
The grpc forwarder (limactl) holds a relay socket `127.0.0.1:51060` on the host and TEARS DOWN the container→host flow when the last host-side app socket closes; re-binding does NOT revive it (ffmpeg's 5-tuple is unchanged). Evidence: in-container UDP counters (OutDatagrams↑ while InErrors/RcvbufErrors↑ at the same rate = the stream looping into ffmpeg's own bound socket) + repeated 0-packet host captures right after probe-socket churn. Consequences, both handled: (1) the receiver must bind with SO_REUSEADDR to coexist with the relay socket (module-level fix + pin test); (2) the container must be RECREATED before each run — `docker compose -f interop-tests/docker-compose.infra.yml up -d --force-recreate ffmpeg-rtp` (the readiness failure message carries the command). CI ubuntu is unaffected (no forwarder). The healthcheck cannot see a dead ffmpeg (it greps the sh -c retry-loop cmdline).

### The reference was characterized before the assertions were written (evidence gate)
Independent python captures (308 packets/12 s, 383/15 s, 1146/45 s) established: RTP ONLY — no RTCP, not even BYE (so RTCP stays golden-pinned, documented in media/rtp/doc/COMPLIANCE.md's verification-level legend); H.264 → PT 96; 3600 ticks/frame; small frames = single STAP-A (NAL 24); IDR = SPS/PPS STAP-A (28) + 5 FU-A fragments sharing the frame ts; marker only on the final fragment; single-packet frames carry M=1; ~25 packets/s. (A "mid-run markers" phantom in the first probe was the probe's own run-detector off-by-one stealing each next frame's first packet — the Java detector in the interop is correct, proven by the 45 s dump showing the 4 IDR frames correctly marked.)

### Results (verification protocol: compose up + healthy → run the group → reconcile per-class XML → WIP.md §8.18)
`interop-infra` — CoapInteropTest 1, DnsInteropTest 14, RtpInteropTest 2, RtspInteropTest 4, SipInteropTest 3, SnmpInteropTest 5, SyslogInteropTest 1: **30 tests, 0 failures** — GREEN IN TWO GENUINE RUNS (the second forced with `--rerun-tasks`: a fresh-looking XML timestamp does NOT prove a run — a 434 ms UP-TO-DATE no-op and a 463 ms build-cache-restore both produced green-looking XML without executing; the XML reconciliation catches it). `:lego-flow-rtp:test` 127/127 (badge 126 → 127).

## 2026-12-24: HTTP forward-proxy interop — implemented + verified against curl + live nginx (interop-web 14/14)

### Scope
`HttpProxyInteropTest` (group `interop-web`, 9 tests) covers the lego HTTP forward proxy as a REAL proxy: the new `ForwardProxyServer` (web/http-proxy) binds an ephemeral 127.0.0.1 port, the reference client is **curl 8.x** (RFC 7230/7231/7235 proxy client), and the origin is the group's live **nginx 1.27** on 8080. No compose change (nginx was already the group's service; curl is a host binary).

### What the module work surfaced (full record: web/http-proxy/doc/REQUIREMENTS.md)
The forward proxy had no socket-bound server component and its real upstream path (JDK HttpClient inside `simulateUpstreamRequest`) had never been exercised — the unit tests overrode it with a mock, and the advertised CONNECT relay was wired nowhere (`handleConnect` returned a bare 200; `ConnectTunnel` was isolated). New `ForwardProxyServer` (accept loop on virtual threads, `HttpProtocolCodec` parsing, CONNECT relay on a real socket) + 10 loopback E2E unit tests + the `ConnectTunnel` EOF-propagation fix (an upstream close must tear the tunnel down in BOTH directions — the interop's first run caught the parked client read timing out at 30 s against live nginx).

### What the interop asserts live
1. Forwarded GET reaches nginx (`/health` body + the response `Via: 1.1 <proxy-name>` header).
2. The proxy rewrites the absolute-form request to ORIGIN FORM (nginx `/echo` answers `GET /echo` — not the absolute URL).
3. Body + Content-Type pass through exactly (`/api/data` JSON byte-equal).
4. Unauthenticated → 407 + `Proxy-Authenticate: Basic realm="lego-interop"`.
5. `--proxy-user` round trip → 200 + body (RFC 7235 §4.3-4.4, RFC 7617).
6. Wrong proxy password → 407 challenge.
7. Allow-listed proxy without the origin host → 403.
8. Unreachable upstream → 502.
9. CONNECT (RFC 7231 §4.3.6): raw socket → `200 Connection Established` → a real HTTP exchange relayed through the tunnel to live nginx (200 + body), tunnel count asserted.

### Results (verification protocol: compose up + healthy → run the group → reconcile per-class XML → WIP.md §8.19)
`interop-web` — HttpProxyInteropTest 9, HttpNginxInteropTest 4, HttpInteropTest 1: **14 tests, 0 failures** — GREEN IN TWO GENUINE RUNS (the second `--rerun-tasks`; per-class result XML reconciled, fresh timestamps). `:lego-flow-http-proxy:test` 247/247 (badge 237 → 247). Dependency mirror updated: `lego-flow-http-proxy` in `interop-tests/pom.xml` + the root `build.gradle.kts` interop list.

## 2026-12-24: HTTP client + Basic-auth interop — the stub client made real, auth in both roles (interop-web 25/25)

### Scope
Two interop classes in `interop-web` after this entry: `HttpInteropTest` (5, REWRITTEN) and `HttpAuthInteropTest` (7, NEW) — alongside the existing `HttpProxyInteropTest` (9) and `HttpNginxInteropTest` (4): **25 tests total**.

### What the module work surfaced (full record: web/http/doc/REQUIREMENTS.md)
`HttpClient.send(HttpRequest)` was a STUB (canned 200) — the lego HTTP client had never touched a wire, and this group's old `HttpInteropTest` (1 test) was green solely because of the stub. Built: `SocketHttpTransport` (the wire `HttpTransport`), the real `HttpClient.send(host, port, request)` (+ `sendAsync`), and `HttpServerHost` (the socket-bound server for any `HttpRequestHandler`). The first POST round-trip caught the client's missing `Content-Length` (the server-side reader truncates a body without a length) — fixed in the client.

### What the interop asserts live
1. `HttpInteropTest` — lego client on a real socket → nginx: GET / (200 + body), `/api/data` (exact JSON + Content-Type), `/echo` (origin-form target proof), 404 (the fixture's catch-all `location /` was narrowed to an EXACT match, or 404 could never fire), `sendAsync`.
2. `HttpAuthInteropTest`, SERVER role — lego `HttpServerHost` + `AuthMiddleware` + `BasicAuthScheme` (InMemoryUserStore, realm `lego-interop-auth`) on an ephemeral port, driven by curl: 401 + `WWW-Authenticate: Basic realm="lego-interop-auth"` (no body leak), `-u legouser:legopass` → 200 + "protected data", wrong password → 401, excluded `/public` → 200 without credentials.
3. `HttpAuthInteropTest`, CLIENT role — lego `HttpClient` presenting `Authorization: Basic` (encoded via `BasicAuthScheme.encodeCredentials`) to nginx `auth_basic` on `/protected`: 401 + `WWW-Authenticate: Basic realm="Lego Interop"` without credentials, 200 + "protected ok" with credentials, 401 on a wrong password.

### Fixture lessons (caught live by pre-run probes, before any test run)
- nginx `return` runs in the REWRITE phase, which PRECEDES the `auth_basic` preaccess phase — a `return`-based protected location skips authentication entirely (first probe: 200 without credentials). The fixture serves a STATIC FILE (`alias /etc/nginx/protected.txt`).
- Committed fixtures: `docker/htpasswd` (APR1-MD5, `openssl passwd -apr1` — deterministic, no tooling in the container), `docker/protected.txt`; `docker-compose.web.yml` mounts both.

### Demo coupling (user directive for this entry)
The http-proxy/http-auth add-ons extend the http core — the missing coupling is now demoed: `demos` `multi/AuthenticatedClientServerDemo` (7 scenarios on real loopback sockets: direct client↔authed server 401/200/wrong-401/excluded-200, and client → `ForwardProxyServer` with Basic proxy auth → same authed origin 407/origin-401/full-chain-200) + `AuthenticatedClientServerDemoTest`.

### Results (verification protocol: compose up + healthy → probe → run the group → reconcile per-class XML → WIP.md §8.20)
`interop-web` — HttpAuthInteropTest 7, HttpProxyInteropTest 9, HttpNginxInteropTest 4, HttpInteropTest 5: **25 tests, 0 failures** — GREEN IN TWO GENUINE RUNS (the second `--rerun-tasks`; per-class XML reconciled, fresh timestamps — the unforced re-run after the fixture change was a UP-TO-DATE no-op, caught before it could read as a pass). `:lego-flow-http:test` 627/627 (was 606); `:demos:test` 784/784 (includes the pre-existing `DemoRtpAll` stale-collision-assertion fix — verified pre-existing on pristine HEAD in a throwaway worktree). Dual build systems: Gradle interop-web + module suites, Maven full compile + `test-compile -pl interop-tests,demos -am` clean. Dependency mirror: `lego-flow-http-auth-core` + `lego-flow-http-auth-basic-digest` in `interop-tests/pom.xml` + root `build.gradle.kts`.

## 2026-12-24: HTTP service-branch interop — `HttpServerService` + `HttpClientService` verified live in both roles (interop-web 33/33)

### Scope
`interop-web` carries five classes / 33 tests after this entry: `HttpServiceBranchInteropTest` (8, NEW), `HttpAuthInteropTest` (7), `HttpProxyInteropTest` (9), `HttpNginxInteropTest` (4), `HttpInteropTest` (5).

### What the module work surfaced (full record: web/http/doc/REQUIREMENTS.md)
`PipelineHttpTransport` was a placeholder with ZERO usages — the HTTP module had no service branch at all (the fourth "assumed, not verified" instance of the effort). Built per the D-14 "both branches, one core" decision: the branch-neutral exchange logic factored into `HttpExchangeCore` (the socket branch now delegates to it, behavior preserved), `HttpServerService` + `HttpServerChannelHandler` (channel-manager-selector-driven server; per-connection `PipelineHttpTransport`, D-16 idempotent creation, D-12 flush-before-close teardown, 90 s per-connection read/flush budget), and `HttpClientService` (per-exchange connection, the DNS one-shot shape, a unique per-exchange service name — the manager keys channels by name).

### What the interop asserts live
1. CLIENT role — lego `HttpClientService` → nginx 1.27: GET / (200 + body), `/api/data` (exact JSON + `content-type: application/json`), `/echo` (origin-form target proof), 404, `Authorization: Basic` → 200 + "protected ok" against nginx `auth_basic` on `/protected`.
2. SERVER role — lego `HttpServerService` on an ephemeral 127.0.0.1 port driven by curl: GET / (200 + "lego service branch"), `curl -X POST -d <body>` (200 + exact body echo), GET unknown path → 404 + "Not Found".

### Demo coupling (user directive for this entry)
`demos` `ssg.legoflow.http.demo.ServiceBranchServerClientDemo` (service client ↔ service server on the channel-manager rig: GET, POST body echo, 404, request-count settle) + `ServiceBranchServerClientDemoTest` (3) — a row in the demos/README.md composition table.

### Results (verification protocol: compose up + healthy → run the group → reconcile per-class XML → WIP.md §8.22)
`interop-web` — HttpServiceBranchInteropTest 8, HttpAuthInteropTest 7, HttpProxyInteropTest 9, HttpNginxInteropTest 4, HttpInteropTest 5: **33 tests, 0 failures** — genuine `--rerun-tasks` run, per-class XML reconciled with fresh timestamps for all five classes. `:lego-flow-http:test` 644/644 (was 627 — the 17 new in-module tests include the 9-test `HttpServiceBranchE2ETest`); `:demos:test --tests ServiceBranchServerClientDemoTest` 3/3. Dependency mirror: UNCHANGED (lego-flow-http + lego-flow-service already in both mirror files).

## 2026-12-24: combined http ↔ http-proxy interop — the lego client → lego proxy → nginx direction (WIP §8.23)

### What was added
`HttpProxyCombinedInteropTest` (9 tests) in the `interop-web` group: the lego-flow `HttpClient` (socket branch) drives the http-proxy module's servers with nginx 1.27 as the reference origin — the direction the sibling `HttpProxyInteropTest` (curl → lego proxy) cannot reach. Forward chain: absolute-form GET with the `Via` announcement, origin-form rewrite proof (`GET /echo`), the exact `/api/data` JSON bytes, POST, the RFC 7235 407 → `Proxy-Authenticate: Basic realm="lego-interop"` → `Proxy-Authorization` → 200 round trip through the REAL lego-client upstream leg, 502 on a dead upstream (genuine connection refusal through that same leg), 403 allow-list denial. Reverse chain: lego client → lego `HttpServerHost` running the `ProxyHandler` edge → nginx backend (200 + exact JSON; 503 when the backend is marked unhealthy).

### What the module work surfaced (full record: web/http-proxy/doc/REQUIREMENTS.md)
The hidden fakes of the "assumed, not verified" shape: the forward "upstream" was a canned response, the reverse "backend" the same, the HealthChecker's DEFAULT probe was `_ -> true`, the ClusterHealthMonitor probe was a flag echo, and TLS was guessed from port 443. All replaced with the real lego-`HttpClient` legs / real HTTP probes / explicit 502 edges; the handler-path CONNECT and the WebSocket upgrade answer are now explicitly marked STUBs. The root AGENTS.md gained the "Stub & Prototype Discipline" section (the strict rule codified).

### Results (verification protocol: compose up + healthy → run the group → reconcile per-class XML → WIP.md §8.23)
`interop-web` — HttpProxyCombinedInteropTest 9, HttpProxyInteropTest 9, HttpAuthInteropTest 7, HttpServiceBranchInteropTest 8, HttpInteropTest 5, HttpNginxInteropTest 4: **42 tests, 0 failures** — genuine `--rerun-tasks` run, nginx verified healthy BEFORE the run, per-class XML reconciled with fresh timestamps for all six classes, nginx stopped after. `:lego-flow-http-proxy:test` 256/256; `:lego-flow-http:test` 644/644. Dependency mirror: UNCHANGED (lego-flow-http + lego-flow-http-proxy already in both mirror files).

## 2026-12-24: CI 139393713886 — filetransfer: the published privileged control port moves to 2121 (WIP §8.24)

### Failure and evidence
The `interoperability-tests` interop-filetransfer job failed with `FtpInteropTest > initializationError` — `ConnectException: Connection refused (connect failed)` at the `@BeforeAll` control connect to `localhost:21` — while all 29 telnet tests in the same JVM passed. The environment was verified before attributing: the in-container healthcheck (`/dev/tcp/127.0.0.1/21`) had passed 54 s earlier and `docker compose ps` showed `0.0.0.0:21->21/tcp` published; `docker compose down` 21 s after the failure printed `Stopping → Stopped` for ftp-test — the container (and vsftpd) was alive the whole window. The differential: the telnet tests dialed `localhost:2223` in the same JVM, the same second, through the same docker host — and connected. Same hostname resolution, same runner, same daemon; the only differential was the published host port. The RST arrived at `connect()` level (no kernel-level listener on the dialed addr:port). The in-container healthcheck proves the in-container listener; the PUBLISHED leg (host:21 → container:21) was assumed, not verified — and on this GH-hosted runner it was intermittently refused (port-21-specific host behavior; the unprivileged published port on the same host worked in the same second).

### Classification and fix
Environmental coupling (Flake-Fix Discipline: fix the coupling, not the symptom) — user proposal: custom port range rather than standard FTP ports, with the precedent already in this compose file (telnet `2223:23` "to avoid conflict"). `docker-compose.filetransfer.yml`: host mapping `21:21` → `2121:21` (2121 free across every group compose file; the container stays on 21 internally — the conflict is host-level). The passive range `30000-30009` stays identity-mapped — the PASV reply advertises those ports with `pasv_address=127.0.0.1`, so the host side must equal the container side. `FtpInteropTest` default `interop.ftp.port` 21 → 2121 (+ javadoc); `interop-tests/pom.xml` (the Maven path pins the property — both occurrences). The Gradle path has no `interop.ftp.*` in the root build — the test default is its single source.

### Results (verification protocol)
Environment checked (no running containers, no 2121 conflict) → compose up, both healthy → the published leg verified FROM THE HOST (the previously unverified hop): `127.0.0.1:2121`, `127.0.0.1:30000` (pre-bound passive range), `127.0.0.1:2223` all accept → `./gradlew :interop-tests:test -PskipInteropTests=false -Pinterop.group=interop-filetransfer --rerun-tasks` BUILD SUCCESSFUL (99 executed, no FROM-CACHE) → per-class XML reconciled with fresh mtimes: FtpInteropTest 10 = 9 pass + 1 reasoned skip (MLSD capability gate — vsftpd 3.0.5), all 10 methods accounted for; TelnetClientInteropTest 6/6; TelnetServerInteropTest 23/23 — 39 tests, 38 pass, 1 reasoned skip (the group's established baseline; the LIST/NLST exercises prove the passive data leg end-to-end) → containers stopped, none left. README compose table row updated (`vsftpd (2121:21), telnetd (2223:23)`).

## 2026-12-24: Modbus interop — new `interop-iot` group, lego `ModbusClient` ↔ pymodbus 3.17 (WIP §8.25)

### Scope
First live interop for `network/modbus` (the in-module tests covered lego-against-lego socket pairs only) and the first IoT-protocol CI group. `ModbusInteropTest` (10 tests, `@Tag("interop-iot")`) drives the lego `ModbusClient` (socket branch) against a pymodbus reference device: initial-state reads across all four tables (coils, discrete inputs, input registers, holding registers), single/multi write-readback on coils and holding registers, the FC 23 atomic read-write, and the out-of-range exception frame.

### The reference (evidence gate — verified live before pinning)
pymodbus **3.17.0** (the de-facto industry Modbus stack) built into `docker/modbus-server` from `python:3.12-slim`: the 3.x server contract `ModbusDeviceContext(di=,co=,ir=,hr=)` + `ModbusSequentialDataBlock(address, values)` — 1-INDEXED (`SimData(address-1)` internally, so `address=1` starts at PDU address 0) + `ModbusServerContext({1: device})` + `ModbusTcpServer(address=("0.0.0.0",502))` (framer default `FramerType.SOCKET`) under `asyncio.run`; the `pymodbus.device` module does not exist in 3.17. Reference behavior pinned live: out-of-range read → exception frame function_code 131 + exception_code 2 (ILLEGAL DATA ADDRESS); unknown unit id → exception_code 11, a pymodbus-specific NON-STANDARD code (lego `ExceptionCode.of(11)` throws `IllegalArgumentException`) — the no-device case is deliberately not tested (unit-id-1 routing is the primary assertion).

### Design decisions
- **Host port 5020, NOT 502** — a standard published port is an environmental coupling on the GH-hosted runner (the §8.24 port-21 lesson): the container keeps 502 internally, only the host side moves (the filetransfer `2121:21` pattern). Healthcheck = bare TCP connect (persistent-connection protocol; slim image has no bash/nc).
- **Order independence (region ownership)** — JUnit's deterministic-but-unordered method order must not let one test's write read another test's state (the filetransfer one-login lesson): the initial-state reads touch only regions no write test writes (coils 16..31; discrete inputs + input registers are READ-ONLY tables — no write FC exists; holding 16..23); each write test owns a disjoint sub-range (coil 8; coils 9..15; register 8; registers 9..11; FC 23 reads 14..15 / writes 12..13) and re-establishes/reads its own state.

### Changes
- NEW `docker/modbus-server/{Dockerfile,server.py}` — the reference device (unit id 1; a `trace_pdu` hook logs every request PDU — the reference-side view for a failed run).
- NEW `docker-compose.iot.yml` — the `interop-iot` group file (`modbus-test`, `5020:502`).
- NEW `src/test/java/ssg/legoflow/interop/modbus/ModbusInteropTest.java` — 10 tests, PER_CLASS lifecycle.
- Dependency mirror (both files): `lego-flow-modbus` in `interop-tests/pom.xml` + root `build.gradle.kts` (`setupInteropTestsModule`).
- `.github/workflows/ci.yml` — new `interop-iot` matrix entry (`failIfNoTests: "true"`); the two stale `rest-*` legend comments updated to the current group names.
- Docs: `doc/ci-groups.md` (Groups + Service isolation tables), `README.md` (compose table, quick start, CI table — 11 groups), `AGENTS.md` (compose table), `doc/plans/WIP.md` §8.25.

### Results (verification protocol)
Environment checked (no 5020 conflict) → compose up, healthy → the published leg verified FROM THE HOST (`127.0.0.1:5020` accepts) → `./gradlew :interop-tests:test -PskipInteropTests=false -Pinterop.group=interop-iot --rerun-tasks` BUILD SUCCESSFUL (101 executed, no FROM-CACHE) → per-class XML reconciled (fresh mtime): ModbusInteropTest **10 = 10 pass**, all 10 methods accounted for → reference-side cross-check: `docker logs modbus-test` shows all 19 request exchanges (transaction ids 1..19: FC 1, 2, 3, 4, 5, 6, 15, 16, 23) covering all 10 tests, including the out-of-range frame → containers stopped. Two pre-run compile failures (AssertJ 3.24 predates `allTrue()`/`allFalse()` for boolean[]; the constructor's checked `IOException` on `@BeforeAll`) were compile-only — no tests executed, the container state stayed pristine, and the passing run was the pristine-state verification.

## 2026-12-25: HTTP/2 h2c interop — lego `Http2ClientService` (service branch) ↔ caddy:2 (WIP §8.27)

### Scope
First live interop for `web/http2` — the module had NO socket path (all 230 tests ran on the in-memory transport, and the service branch had no h2 server/client service). Caddy joins nginx in the existing `interop-web` group (no new group). `Http2InteropTest` (5 tests, `@Tag("interop-web")`, PER_CLASS) runs the lego `Http2ClientService` (the manager-driven datapath, the persistent multiplexed connection) against caddy:2 prior-knowledge h2c: (1) the full h2c exchange (`/hello`); (2) the HPACK new-name round trip BOTH directions — a custom request header encoded by lego, DECODED by Caddy, echoed back as the `X-Echo-Probe` response header and DECODED by lego (the exact wire path of the GOAWAY-9 compression-error defect class); (3) a 64 KiB POST body = 4× the max frame (request-side multi-DATA); (4) the 61440-byte `/large` body reassembled byte-exact (response-side, all 1024 lines asserted); (5) 3 sequential requests over the one persistent connection.

### The reference (evidence gate — verified live before pinning)
**caddy:2** (v2.11.9), JSON config `protocols: ["h1","h2c"]` on one listener (h2c is a JSON-config-only capability — the Caddyfile cannot express it; `h1` must be included). Prior-knowledge h2c ONLY — Caddy does not implement the RFC 7540 "HTTP/1.1" preface variant (answers it with an HTTP/1.1 400) nor the `Upgrade: h2c` mechanism. Pinned live: SETTINGS all RFC 9113 §6.5.2.1 standard values (an earlier decode misread them as non-standard); Caddy placeholder semantics — `static_response` bodies do NOT expand placeholders, the `headers` handler `response.set` values DO, and the request-header placeholder is `{http.request.header.<name>}` (the short `{header.<name>}` form is a literal). **The GOAWAY-9 (compression error) mystery is CLOSED**: lego's hpack is RFC-compliant (verified live BOTH directions against Caddy) — the earlier failure was a HAND-BUILT probe with a wrong incremental new-name type byte (`0x25` = a dynamic-table-size update in that HPACK layout, not a new-name literal; the correct byte is `0x40` — x/net v0.60.0 `encodeTypeByte` + RFC 7541 C.2.1 vector + a live Caddy 200).

### Module changes found on the way (in `web/http2`)
- `:scheme` was hardcoded "https" → `Http2Config.scheme()` + `Http2Config.h2c()` (h2c MUST send "http", RFC 9113 §8.1.2.3).
- `Http2FrameCodec.decode(ByteBuffer)` — streaming decode for the socket loop (TCP delivers arbitrary chunks, never frame-aligned units).
- `Http2Server.responseFrames(...)` shared static (in-memory server + channel handler build responses identically).
- `PipelineHttp2Transport(DataChannel, initialRingCapacity)` — the 8 KB ring start (the 64 KB pre-allocation × accepted-connections OOM shape).
- NEW service branch: `Http2ServerService` + `Http2ServerChannelHandler` (long-lived per-connection vthread frame loop, idempotent session creation from `onConnect`/first-`onRead`, dispatch on HALF_CLOSED_REMOTE, D-12 GOAWAY-flush-before-close) and `Http2ClientService` (one persistent connection, preface in `connect()`, RST_STREAM → IOException).
- New in-module E2E `Http2ServiceBranchE2ETest` (8 tests, loopback manager rig). Module suite 230 → 238, 0 failures.

### Changes
- NEW `interop-tests/docker/caddy/{caddy.json,large.txt}` — the h2c reference (four routes) + the 61440-byte large body (1024 deterministic lines).
- `docker-compose.web.yml` — the `caddy` service (`caddy-test`, `8443:8443`, in-container `curl` healthcheck over h1).
- NEW `src/test/java/ssg/legoflow/interop/http/Http2InteropTest.java` — 5 tests, PER_CLASS lifecycle.
- Build wiring: `interop.caddy.host`/`interop.caddy.port` in BOTH the root `build.gradle.kts` and `interop-tests/pom.xml` (the mirror rule); `lego-flow-http2` was already in both interop dependency lists (mirror verified, no change).
- Docs: `doc/ci-groups.md` (Groups + Service isolation tables), `README.md` (compose table, quick start, CI table, counts 40→41 / ~370→~375), `AGENTS.md` (compose table), `doc/plans/WIP.md` §8.27, `web/http2` README/ARCHITECTURE/COMPLIANCE/REQUIREMENTS/AGENTS.

### Results (verification protocol)
The reference verified live BEFORE any test ran (all four routes over h1 AND h2c — `/large` byte-exact via `cmp`, the header echo over both) → environment checked (colima up, no 8443/8080 conflict, no running containers) → compose up, BOTH healthy → `./gradlew :interop-tests:test -PskipInteropTests=false -Pinterop.group=interop-web` BUILD SUCCESSFUL → per-class XML reconciled (fresh mtimes): Http2InteropTest **5/5**, HttpAuthInteropTest 7/7, HttpInteropTest 5/5, HttpNginxInteropTest 4/4, HttpProxyCombinedInteropTest 9/9, HttpProxyInteropTest 9/9, HttpServiceBranchInteropTest 8/8 — **47 tests, 0 failures** → containers stopped, none left. Three PRE-RUN interop-test assertion-literal bugs (a 6-zero prefix vs the fixture's 5, the missing trailing-newline tail, `"|x".repeat(24)` repeating `|x` instead of 24 x's) — the wire body was byte-exact in every run, the assertions were the defect; the in-module E2E also had two pre-run test bugs (a late-client connect expected to succeed; a single-arm closed-connection pin flipped under full-suite load → both arms pinned, D-55).

## 2026-12-24: GraphQL interop — new `interop-rpc` group, lego GraphQL client/handler ↔ graphql-yoga + graphql-ws (WIP §8.26)

### Scope
First live interop for `rpc/graphql` (the in-module E2E tests run against a canned JDK `HttpServer` and a scripted in-test RFC 6455 server — round-trip, same codebase) and the first RPC-protocol CI group (`interop-rpc`, the 12th in `interoperability-tests`). `GraphqlInteropTest` (14 tests, `@Tag("interop-rpc")`) runs three legs: lego `GraphQLHttpClient` → graphql-yoga (7 tests), curl → lego `GraphQLHttpHandler` over the service-branch socket (4 tests — the server role), lego `GraphQLWebSocketClient` → graphql-ws (3 tests — subscriptions).

### The reference (evidence gate — verified live before pinning)
One container (`docker/graphql-server`, node:22-slim) serves both legs from one canonical schema (User/Query/Mutation/Subscription, seed users 1..3): **graphql-yoga 5.24.6** (HTTP) + **graphql-ws 5.16.2** (subscriptions; ws 8.23.4, graphql 16.10.0 — exact pins). The dual stack is FORCED by a verified ecosystem fact: **graphql-yoga 5.x carries NO websocket transport at all** — checked live across 5.24.6, 4.0.5, 3.9.2 (whole dependency trees: no transport-ws implementation, no `ws` package; an upgrade request is answered as a plain HTTP 200). yoga 5's `createYoga()` returns a bare request handler (no `.listen()`) — the node:http server is owned by server.mjs. Pinned live behaviors, each a test assertion: yoga REDACTS resolver errors (`"Unexpected error."` + `INTERNAL_SERVER_ERROR` — the lego handler surfaces the full message; each leg asserts its own reference's shape); content-type `application/json; charset=utf-8`; validation text `Cannot query field "bogus" on type "User".`; WS frames `connection_ack` → `next`×3 → `complete`, error frames carry a LIST payload.

### Design decisions
- **Host port 8400, NOT 4000** — the §8.24/§8.25 environmental-coupling lesson: the container keeps 4000 internally, only the host side moves; 8400 is free across every group compose file. Healthcheck = node 22 `fetch()` one-liner (slim image has no curl/nc).
- **Order independence** — the reference store is append-only; the single `createUser` mutation is owned by exactly one test per leg (client: "marie", server: "neo") asserting the deterministic id "4"; list assertions assert the STABLE PREFIX (seeds 1..3), never the exact tail.
- **Test-code trap (documented in the test)** — `String.valueOf(env.getArgument("id"))` with generic `getArgument`: javac infers `T := char[]` (the more specific `String.valueOf(char[])` overload) → `checkcast [C` → live CCE on String values. Proven with a pure-engine scratch repro; the module code is grep-verified clean; the idiom is the two-step `var idArg = …`.

### Module defect found on the way (in `rpc/graphql`)
`GraphQLHttpClient` used the default JDK `HttpClient` (Version.HTTP_2): over cleartext the JDK opens each connection with a **h2c UPGRADE probe** (`Connection: Upgrade` + `Upgrade: h2c`, captured raw); node-based GraphQL servers route that probe to their websocket `upgrade` handler, which destroys non-websocket upgrades — the request never executes and the JDK receives zero bytes. Bisection: curl with lego's exact headers works; the JDK without the probe works; with it, fails. Fix: pin `HttpClient.Version.HTTP_1_1` (GraphQL over cleartext without h2c prior knowledge is HTTP/1.1). Scope check: the only other version-less production `HttpClient` is `network/dns` `DohTransport` — TLS/ALPN, no cleartext probe (noted for the #36 sweep).

### Changes
- NEW `docker/graphql-server/{Dockerfile,server.mjs,schema.graphql,package.json}` — the dual-stack reference (the noServer graphql-ws wiring on `graphql-ws/lib/use/ws` — NOT `graphql-ws/use/ws`).
- NEW `docker-compose.rpc.yml` — the `interop-rpc` group file (`graphql-test`, `8400:4000`).
- NEW `src/test/java/ssg/legoflow/interop/graphql/GraphqlInteropTest.java` — 14 tests, PER_CLASS lifecycle.
- `rpc/graphql` `GraphQLHttpClient` — the `HTTP_1_1` pin (module code change).
- Dependency mirror (both files): `lego-flow-graphql` in `interop-tests/pom.xml` + root `build.gradle.kts` (`setupInteropTestsModule`).
- `.github/workflows/ci.yml` — new `interop-rpc` matrix entry (`failIfNoTests: "true"`) + both legend blocks.
- Docs: `doc/ci-groups.md` (Groups + Service isolation tables), `README.md` (compose table, quick start, CI table — 12 groups, class/test counts 40/371), `AGENTS.md` (compose table), `doc/plans/WIP.md` §8.26.

### Results (verification protocol)
The reference verified live before any test ran (every pinned shape observed from the container directly, then asserted) → environment checked (no 8400 conflict) → compose up, healthy (container recreated pristine before the run) → `./gradlew :interop-tests:test -PskipInteropTests=false -Pinterop.group=interop-rpc --rerun-tasks` BUILD SUCCESSFUL → per-class XML reconciled (fresh mtime): GraphqlInteropTest **14 = 14 pass**, 0 skipped, 0 failures, 0 errors, all 14 methods accounted for. Reference-side cross-check note: yoga / graphql-ws do NOT log requests (unlike pymodbus `trace_pdu`) — the exact-value assertions ARE the reference-side evidence. Module suite genuinely re-ran (fresh XMLs): `:lego-flow-graphql:test` 334 tests, 0 failures. Maven mirror `test-compile -pl interop-tests -am` clean. One pre-run compile failure (the four curl test methods missing `throws Exception`) was compile-only — pristine container state, the passing run was the pristine-state verification. Containers stopped after.

## 2026-12-25: interops-ext — CI 139532935985 fixed: the FTP published-leg connect retry (2nd flake) + the WAMP positive-path latches on the D-38 30 s scale (WIP §8.28)

### Scope
The master run had two red interop jobs: `interop-filetransfer` (`FtpInteropTest` `initializationError` — `ConnectException: Connection refused` at `FtpClient.connect`) and `interop-wamp` (`WampInteropTest.testPubSub` — the EVENT latch `await(5 s)` starved, 5.1 s wall = exactly the budget).

### The FTP mechanism (evidence-gated — 2nd flake → Flake-Fix trigger rule: redesign the isolation, do not patch)
Both CI runs show the same signature: CI 139393713886 (#48) refused on the privileged `21:21` mapping (the fix then: custom host port 2121, the "privileged port on the runner" theory); CI 139532935985 refused on the custom `2121:21` mapping with the container healthy in the job's compose ps (the in-container `/dev/tcp/127.0.0.1/21` check passing), alive until the clean stop 21 s after the test failure, a clean RST refusal from the test JVM, and the 29 telnet tests passing in the same window (6 of them against `localhost:2223` in the same JVM). Conclusion: the **host-side published-leg hop itself** is intermittently non-accepting on GH-hosted runners — on privileged AND custom host ports alike; the in-container healthcheck validates the wrong hop. The port number is not the coupling, the published leg is.

### The WAMP mechanism (evidence-gated — undersized budget, D-38)
Three sibling tests passed in the same window, including `testRpcCall`'s full CALL → INVOCATION → YIELD → RESULT round trip: the Crossbar router, the published 8081 leg, and WAMP sessions were all healthy. What starved is the EVENT latch (5 s) AFTER the SUBSCRIBED latch (5 s) passed — a positive-path E2E receive on a loaded runner (ten interop jobs in parallel + a single-worker Python router): load-induced delivery delay, not a protocol defect (a malformed PUBLISH/SUBSCRIBE would fail deterministically; the test passed in every prior run).

### Changes
- `FtpInteropTest` — the `@BeforeAll` connect is now a BOUNDED RETRY (the D-31/D-54 shape): 5 attempts, growing backoff 200/500/1000/2000 ms, retrying ONLY on `ConnectException` (the demonstrated transient; other IOExceptions fail fast — no masking), on exhaustion an `IllegalStateException` ("…refused on all 5 attempts — the published-leg hop is down, not transient") with the last `ConnectException` as cause. Fast-fail contract preserved: five refused attempts + backoff ≈ 3.8 s (verified by the negative run below).
- `WampInteropTest` — ALL positive-path receive latches (SUBSCRIBED, EVENT, REGISTERED, RESULT) 5 s → 30 s (the D-38 policy scale — a hang detector that must outlast the documented 5–15 s dispatch regime); class backstop `@Timeout(240)` outlasting a test's worst-case latch sum (2 connects at 60 s + 2 latches at 30 s = 180 s).
- `WampWebSocketClient` — the connect-side budgets (WS handshake `get`, WELCOME `await`) 10 s → 30 s; the HELLO write is now AWAITED in `connect()` (test-thread context — a failed write fails loudly instead of surfacing as a starved WELCOME latch); `send()`'s discarded `sendText` CompletionStage (the latent silent-failure shape — a failed write would have starved a receive latch) is surfaced via a NON-BLOCKING handler (log ERROR): `send()` must not await the stage — `testRpcCall`'s YIELD sends from inside `onMessage` (the JDK listener thread), which is the only thread that completes the write, so awaiting would deadlock.
- `build.gradle.kts` (`setupInteropTestsModule`) — the stale-mirror gap: `interop.ftp.host/port` + `interop.telnet.host/port` were in the Maven failsafe config but missing from the Gradle systemProperty block (the documented properties were silently no-ops under Gradle). All four added.

### Results (verification protocol)
Environment checked FIRST (no 2121/30000-30009/2223/8081 conflicts, no stray containers; colima up). Local-env note: the locally built ftp container (native arm64) segfaulted once after ~7.5 min idle with every healthcheck passing (exit 139, no OOM, no logs — vsftpd logs to syslog, absent in the container; the Colima VM lacks CAP_SYSLOG, so no kernel evidence) — treated as local environmental instability, the container recreated pristine per protocol (the CI failure was a connect REFUSAL, not a container crash — it does not implicate the fix).
- `docker compose -f docker-compose.filetransfer.yml up -d` + `-f docker-compose.wamp.yml up -d` — all healthy → `./gradlew :interop-tests:test -PskipInteropTests=false -Pinterop.group=interop-filetransfer --rerun-tasks` — FRESH per-class XML: FtpInteropTest **10/10** (1 assumption-skip = the FEAT-gated MLSD exercise, expected on vsftpd 3.0.5), TelnetClientInteropTest 6/6, TelnetServerInteropTest 23/23 — **39 tests, 0 failures**.
- **Negative run** (the retry path is NEW code — exercised, not assumed): same group with `-Pinterop.ftp.port=21299` (closed port) → `initializationError` at **3.77 s** (bounded — five refusals + 3.7 s backoff, no hang) with the designed message caused by `ConnectException`; the telnet classes passed in the same window.
- `./gradlew :interop-tests:test -PskipInteropTests=false -Pinterop.group=interop-wamp --rerun-tasks` — FRESH XML: WampInteropTest **4/4** (testSessionEstablishment, testMultiRealm, testRpcCall, testPubSub), 0 failures.
- Plain `docker compose down` on both files; no containers left.

## 2026-12-25: interops-ext — CI 139875670989 fixed: the interop Docker gate redesigned (3rd consecutive FTP failure) — per-group compose projects, stale-container pre-clean, bounded self-healing reset, self-diagnosing failure dumps (WIP §8.29)

### Scope
The `interop-filetransfer` job of run 139875670989 died in the "Start Docker services" step BEFORE any test ran: `ftp-test` read `unhealthy` for the entire 180 s health wait (telnet-test healthy), `docker logs` empty. Third consecutive FTP CI failure (139393713886 — host-side published-leg refusal on privileged 21; 139532935985 — same on custom 2121; this one — in-container health never passing). Three runs, three shapes → the Flake-Fix trigger rule applies: redesign the isolation, do not patch.

### The anomaly (evidence-gated)
The compose healthcheck is `retries: 15, start_period: 10s, interval: 5s`. Moby's health semantics (verified against the daemon source: the first probe fires at t≈5 s; failures before `start_period` do not count; `unhealthy` requires `retries` CONSECUTIVE counted failures) make it impossible for a FRESH container to read `unhealthy` within 10 s of start — that takes ~80 s of sustained probe failure. The gate read `unhealthy` at t≈10 s (container `Started` 08:31:38; first `unhealthy` poll 08:31:48; the merge commit's compose file fetched from GitHub to rule out a config difference — it is `retries: 15`). The gate was therefore not looking at the freshly started container's state — it polled a container state with a PRIOR unhealthy history (a stale container on the recycled runner) or hit transient daemon-level contamination. The old gate's diagnostics (`docker logs | tail -30`) captured none of the state that would tell which. The failure class is environmental; the blocking defect was the gate's blindness to it.

### The coupling
Every interop job runs `docker compose` from the `interop-tests/` directory, so on a shared GH-hosted VM all groups share ONE compose project (named after the directory): (a) a group's Stop step `down --remove-orphans` removes the OTHER groups' running containers (a mid-run teardown bomb when two jobs co-locate); (b) a recycled VM may carry a stale container from a prior run force-killed before its Stop step. Verified locally: a stale `ftp-test` (exited, frozen `unhealthy` health) makes the plain `docker compose up -d --build` ABORT on a name collision (no project label → compose neither reuses nor removes it) — a fourth, unobserved-in-CI failure shape of the same coupling.

### Changes (`.github/workflows/ci.yml`, `interoperability-tests` job)
- **Project isolation** — job-level `COMPOSE_PROJECT_NAME: lego-<group>`: per-group projects, no cross-group `down --remove-orphans` reach, per-group networks. The Stop step is unchanged (now safely scoped to its own group).
- **Stale pre-clean** — before `up`: `docker rm -f <this group's container names>`. Names are unique per group (a de-facto CI invariant), so this never touches another group's services, and it removes stale containers regardless of label state (the case `down` cannot reach).
- **Self-healing gate** — the 180 s wait is a `wait_healthy` function; on timeout → diagnostic dump → ONE bounded environment reset (`down --remove-orphans` + `up -d --build` + a full fresh 180 s wait) → on second timeout → dump + fail. The transient-event answer is a reset, not a longer wait (the failure is death/contamination, not slow start). Worst case (2 × 180 s + builds) fits the job's 30-min timeout.
- **Self-diagnosing gate** — `diagnose()` on every failure path (up failure, both wait timeouts): VM cores/memory, project-scoped `docker ps -a`, per-container `State` via `index`-templating (`RestartCount`/`ExitCode`/`OOMKilled` are omitempty — a bare `{{.State.X}}` reference errors on the missing map key and kills the whole format; verified locally) + the full health JSON (per-check probe output/exit code — the evidence this run lacked) + `docker logs --tail 100`; `tee`-appended to `interop-diag-<group>-<attempt>.log`, uploaded as the `interop-diag-<group>` artifact on failure (upload-artifact v6, unique name per group).

### Verification (protocol)
- Environment checked FIRST (colima up; no name/port conflicts; no stray containers; the amd64 telnet image runs under qemu locally — slow but functional, CI is x64-native).
- Baseline: `compose up -d --build` → both healthy in ~25 s → `./gradlew :interop-tests:test -PskipInteropTests=false -Pinterop.group=interop-filetransfer --rerun-tasks` — FRESH per-class XML: FtpInteropTest 10 tests / 0 failures (1 assumption-skip = the FEAT-gated MLSD exercise, expected on vsftpd 3.0.5), TelnetClientInteropTest 6/6, TelnetServerInteropTest 23/23.
- **Stale-container repro (the demonstrated shape)** — stale `ftp-test` created (sleep entrypoint + aggressive healthcheck → exited, frozen `unhealthy`): the OLD gate's `up -d --build` ABORTS (name collision, verified); the NEW gate (shipped text extracted verbatim from ci.yml, matrix values substituted) pre-cleans the stale container → clean `up` → healthy → exit 0, no artifact.
- **Failure path (shipped text; budget shortened to 20 s locally)** — never-healthy compose variant → first wait timeout → diagnostic dump → bounded reset → second wait timeout → dump → exit 1; the artifact contains both dumps: index-templated state lines (no template errors), per-check probe output, `FailingStreak`, VM memory.
- The Stop step's exact invocation (`COMPOSE_PROJECT_NAME=... docker compose -f ... down --remove-orphans`) cleans the per-group project fully — no containers left.

## 2026-12-29: interops-ext — the 4th/5th FTP CI failures (140001071652, 140286872360): the ftp container died AFTER the healthy gate — bind pin + `unless-stopped` self-heal + host-leg gate verification with host-side diagnostics (WIP §8.38)

### Scope
Two more consecutive `interop-filetransfer` failures after the D-56 gate redesign (12-25 entry above), in a shape the redesigned gate could not see: the gate read `All services healthy!` at t≈5-6 s, then 32-52 s later `FtpInteropTest`'s class-init connect to `localhost:2121` was refused on all 5 attempts while the telnet tests on `localhost:2223` passed in the same window. Task #56 (deep investigation, "why ftp may fail while telnet is ok") + the user directive (pin the all-interfaces bind — "127.0.0.1 → 0.0.0.0 as ftp is not accessible outside of container in pipeline").

### Root cause (evidence chain)
The ftp container DIED in-container after the gate passed (vsftpd 3.0.5 instability — the same pipeline image has segfaulted in-container locally, exit 139, recorded in the 12-25 entry), the port publish tore down, and the in-container loopback healthcheck's world went with it:
- The CI Stop-step stop times discriminate an already-exited container from a running one: ftp `Stopping→Stopped` in **0.7-1 ms** in both runs, telnet **10.1-10.2 s**; the local baseline for stopping a RUNNING vsftpd container is **10.4 s** (vsftpd ignores SIGTERM → SIGKILL at the 10 s grace) — ftp was already exited when its Stop step ran.
- Moby semantics verified locally (three exit shapes): an exited container gets `Health.Status="unhealthy"` — NOT frozen `healthy` (the frozen-healthy hypothesis is ruled out); a probe SUCCESS during `start_period` sets `healthy` immediately (start_period 10 s / interval 5 s → healthy at t≈6 s from one probe — the CI t+5 s read).
- The in-container loopback-bind hypothesis is ruled out by run 140286872360's build log: the exact printf config (no `listen_address` → wildcard; `00000000:0015` verified in `/proc/net/tcp` in the pipeline image).
- The gate hole: `wait_healthy` polls until the FIRST all-healthy and never re-verifies, and has no host-side view of the published leg (host 127.0.0.1:2121 → docker-proxy → container eth0:21) — invisible to the in-container loopback probe.
- Probe-artifact lessons from this investigation: zsh has no `/dev/tcp` and macOS has no coreutils `timeout` — both silently failed early probes and produced false "port CLOSED" verdicts (one briefly caused an unnecessary colima restart). Verify the probe before trusting the verdict.

### Changes
- `interop-tests/docker/ftp-server/Dockerfile` — explicit `listen_address=0.0.0.0`: the default is also a wildcard, but the in-container healthcheck probes `127.0.0.1:21` and would pass for a loopback-only listener while the published leg is refused (the 4th/5th shape) — pin the all-interfaces bind where it matters. `pasv_address=127.0.0.1` stays (the identity-mapped 30000-30009 data leg for the host-local test client).
- `interop-tests/docker-compose.filetransfer.yml` — `restart: unless-stopped` on ftp + telnet: a demonstrated in-container daemon death self-heals in seconds; a user `stop`/`kill` sets `UserStopped` and is never revived, so the Stop step is untouched (both directions verified with a throwaway container).
- `.github/workflows/ci.yml` (the interop gate) — (a) matrix field `expectHostPorts` (filetransfer: `2121` + `30000-30009`; other groups omit it → no-op); (b) `wait_host_legs()` — bounded 60 s host-side probe of each expected port from `127.0.0.1` (the same endpoint + IPv4-explicit rule as the tests; the passive range's host-side liveness is the docker-proxy's — vsftpd binds in-container on demand per PASV); (c) `wait_all_ready()` = in-container healthy AND host legs accepting, ONE unified failure flow (diag + ONE bounded reset + full re-verify of BOTH views → diag + fail); (d) the diagnostic dump becomes a shared `.interop-diagnose.sh` (sourced by the gate AND the new "Dump interop diagnostics (on test failure)" step — each step is a fresh shell), extended with host-side listener state (`ss`/`netstat`) + per-container `docker port`; the upload step moves after the tests so a mid-run leg death is diagnosed and uploaded.
- Root `CLAUDE.md` — the D-57 CI bullet.

### Verification (local, Colima, the pipeline image)
- vsftpd accepts the explicit `listen_address=0.0.0.0`; in-container `/proc/net/tcp` = `00000000:0015` (wildcard :21); all 11 ftp host legs + 2223 OPEN from the host via the gate's exact probe shape.
- The shipped `diag` run under bash: per-container state (omitempty-safe fields), health JSON, host listeners (netstat fallback here; the ss line shape regex-verified against both column forms + the 300001 negative), `docker port`.
- Gate happy path — shipped text extracted verbatim, matrix values substituted → healthy + host legs → exit 0. New failure shape — a never-opening port in `expectHostPorts` → healthy passes, host legs fail → diag#1 (the 4th/5th signature: container healthy, only live ports LISTEN) → bounded reset → diag#2 → exit 1; the `up failed → diag → exit 1` path too.
- interop group: FtpInteropTest 10 (0 failures; 1 assumption-skip = the FEAT-gated MLSD exercise — vsftpd 3.0.5 has no MLSD, the recorded baseline), TelnetClientInteropTest 6/6, TelnetServerInteropTest 23/23; the server-side xferlog burst reconciles against the XML timestamp.
- Teardown clean — no containers left running.

### Unresolved (caught next time, not inferred)
WHY vsftpd dies on the GH VM within ~30-50 s (local instability demonstrated; GH-VM kernel/load differences not provable from here) — the gate now records `ExitCode`/`OOMKilled`/`RestartCount` + host-side state, and the test-failure dump covers the mid-run window.

## 2026-12-29: interops-ext — the missing REAL gRPC reference interop (task #32): the `interop-grpc` CI group against grpcio 1.62.1 in BOTH roles — the grpcio image (built, one-shot reverse-cell client) + the lego service-branch socket transport that makes the interop possible; 8 host-side interop tests (WIP §8.39)

### Scope

Task #32 / #29 (the user directive "do implement missing actual interop tests (at least for gRPC)"): gRPC had NO reference interop — only the legacy in-memory `GrpcInteropTest` (tagged `interop-local-only`), which round-trips lego↔lego in-process and proves nothing about the wire. The gap analysis found the lego gRPC module had no real socket transport at all (the authority-based `GrpcChannel` is a frame-level in-memory simulation), so the interop required the service branch first (G1, the `rpc/grpc` module commit) and then the reference rig (G2/G3, this module + CI).

### Changes

- `docker/grpcio/` (new) — the grpcio 1.62.1 reference: `Dockerfile` (python:3.12-slim, pinned grpcio==1.62.1 + grpcio-tools==1.62.1, build-time protoc codegen from `interop.proto`), `server.py` (the `interop.Calc` servicer — unary Add, server-streaming EchoChunks, client-streaming Sum, bidi Chat, the INVALID_ARGUMENT abort "boom interop", and the `x-interop-*` → trailing-metadata echo; `--probe` mode = a one-shot gRPC round trip as the healthcheck), `client.py` (the one-shot reverse-cell client: 6 scenarios against the lego origin, writes its verdict to the shared `results/` volume; the host-side test polls the FILE — no docker CLI in the JVM). `interop.proto` is the WIRE TRUTH — the exact field numbers the lego runtime descriptors mirror.
- `docker-compose.grpc.yml` (new) — ONE image, TWO services: `grpcio` (the reference server on 51070, healthchecked by a real gRPC round trip) + `grpcio-client` (the one-shot reverse cell: dials `host.docker.internal:51071` where the lego origin binds in-process AFTER the gate, retries to a 180 s deadline, `restart: "no"`). The client's 180 s deadline (starting at `compose up`, before the gate finishes and the test JVM starts) and the host-side test's 240 s poll budget ride the client-outlasts ladder: the client must outlast the origin's bind delay (gate + JVM startup + class init), and the test must outlast the client's own deadline so a no-connection failure arrives WITH the client's FAIL file instead of a test timeout.
- `src/test/java/ssg/legoflow/interop/grpc/` (new) — `GrpcGrpcioClientInteropTest` (7 tests, the forward cell against 51070: all four call types + INVALID_ARGUMENT trailers-only + the metadata echo in the trailing metadata + UNIMPLEMENTED) and `GrpcGrpcioServerInteropTest` (1 test, the reverse cell: polls `results/client-result.txt` for "OK 6/6" and cross-checks the lego server's independent record — `getRequestCount()==6` + the exact per-call request fields — the two independent halves of the wire-compatibility proof). Both classes the lego runtime descriptors mirror `interop.proto` exactly (package `interop.Calc`).
- `.github/workflows/ci.yml` (new group) — `interop-grpc`: `containers: "grpcio-test"` (the health-wait list — the one-shot client has no healthcheck and is NOT in the wait list), `diagContainers: "grpcio-test grpcio-client-test"` (the NEW optional matrix field — the diagnostic dump + stale pre-clean cover BOTH containers, defaulting to `containers` where absent), `expectHostPorts: "51070"` (the D-57 host-leg verification for the forward cell; 51071 is NOT a gate port — the lego origin binds it in-process after the gate).
- Dep mirror (BOTH files, the standing rule): `interop-tests/pom.xml` + root `build.gradle.kts` `setupInteropTestsModule` — the `lego-flow-grpc` module (the interop's client is the lego service branch; grpcio is a container, not a JVM dep).
- `doc/ci-groups.md` — the `interop-grpc` row (both roles, the diagContainers/expectHostPorts notes), the service-isolation row, the tag-convention note (the legacy in-memory `GrpcInteropTest` stays local-only). `.gitignore` — `interop-tests/results/` (the local reverse-cell verdict volume).

### Verification (local, Colima)

- G1 (lego side, the `rpc/grpc` commit): 389 module tests / 0 failures; the 9-test L3 E2E over loopback TCP.
- Forward cell: `GrpcGrpcioClientInteropTest` 7/7 against the live grpcio server — the reference's parser is the independent oracle for lego's client wire bytes.
- Reverse cell: `GrpcGrpcioServerInteropTest` 1/1 — the grpcio client verdict "OK 6/6" + the lego server recorded exactly 6 calls with exact request fields (`Add:2,3`, `EchoChunks:3`, `Sum:5:15`, `Chat:3`, `Fail`, `Add:1,1`); the client container exited 0.
- Bug found live in the reverse cell: grpcio's `stub.Add.with_call(...)` returns a `(response, call)` TUPLE — the first client version treated it as the call object (`AttributeError: 'tuple' object has no attribute 'trailing_metadata'`); the lego server was proven correct in the same log (all other 5 scenarios OK). Fixed with `_, call = ...`.
- XML reconciliation: 8 tests / 0 failures across the two classes, fresh timestamps.
- Budget decision recorded (two relaxations): the local 8/8 initially ran at 60/90 s; the first local run showed the client exhausting its connect-retry window before the lego origin bound (the compose `up` and the test start are not synchronized locally) → 90/120 s; then the CI SEQUENCE analysis — the client starts at `compose up` inside the gate, the lego origin binds at the test's class init AFTER the gate finishes (gate wait + JVM startup + class init in between, zero margin at 90 s under the documented CI load regime) → the SHIPPED budgets are 180 s client deadline / 240 s host-side poll (the 180 s ladder cap, the poll at 8× the 30 s policy scale). Re-verified at the shipped values before the commit: fresh 8/8 XML + the client's "OK 6/6".
- Teardown clean — no containers left running.

## 2026-12-29: interops-ext — the missing REAL UPnP reference interop (task #30): the `interop-upnp` CI group against miniupnpd 2.3.1 + upnpclient 2.0.3 in BOTH roles — the first group whose discovery leg is L2 multicast (host-net netns); 11 host-side interop tests (WIP §8.40)

### Scope

Task #30 (next after gRPC #32 in the 141835367755 completeness audit): the upnp module had NO real-reference interop — its E2E suites exercise lego-against-lego. Reference choice (evidence gate): the original `upnpd` is dead at 1.1.1/2013 → **miniupnpd 2.3.1** (Debian package, the maintained IGD lineage; `upnpc` = the in-VM live-verification oracle) as the reference IGD, **upnpclient 2.0.3** (python, SCPD-validated SOAP) as the reference control point. UPnP discovery is L2 MULTICAST (SSDP 239.255.255.250:1900) — the FIRST interop group where the reference and the lego side must share ONE network namespace: both services `network_mode: host` (CI ubuntu: the container IS the runner's netns; local Colima: the VM's netns is unreachable from the Mac — the tests' reachability gate SKIPs locally, the in-VM JUnit-console run is the local verification path).

### Changes

- `docker/upnpd/` (new) — the reference IGD: `Dockerfile` (debian:bookworm-slim, the miniupnpd + miniupnpc packages, `force_igd_desc_v1=yes` pinning the IGDv1 description), `entrypoint.sh` (resolves the netns LAN IP into the miniupnpd config — the httpd refuses 127.0.0.1 peers: "is not from a LAN"). Healthcheck = a real `GET /rootDesc.xml` from that LAN IP (GET / is 404; the SSDP LOCATION is the probe).
- `docker/upnpclient/` (new) — the reference control point: `Dockerfile` (python:3.11-slim, `upnpclient==2.0.3` pinned), `client.py` (the one-shot reverse cell: discovers the lego `MediaServerDevice` over SSDP to a 180 s deadline, Browses through the library's SCPD-validated SOAP path with the spec's `BrowseDirectChildren` flag, fetches a content item byte-exact, calls GetProtocolInfo, writes its verdict to the shared `results/` volume; the marker file is REWRITTEN on every discovery retry — the host test's @BeforeAll deletes it and waits for the rewrite as proof the client is alive THIS run).
- `docker-compose.upnp.yml` (new) — `upnpd` (reference IGD, healthchecked, `restart: unless-stopped`) + `upnpclient` (one-shot, `restart: "no"`, NO healthcheck — the verdict FILE is the gate's signal). Both `network_mode: host`; no published ports.
- `src/test/java/ssg/legoflow/interop/upnp/` (new) — `UpnpUpnpdClientInteropTest` (10 tests, the forward cell: lego `ControlPoint`/`SoapClient`/`GenaSubscriber` → miniupnpd — the SSDP M-SEARCH legs incl. the ssdp:all USN set + the bare-UDN USN (UDA §1.5.1) + the 200 OK ST-echo shape, the description fetch, SCPD validation, the four read-only SOAP actions with exact output-argument names, the GENA SUBSCRIBE/NOTIFY/UNSUBSCRIBE lifecycle with the five `sendEvents` variables) and `UpnpMediaServerInteropTest` (1 test, the reverse cell: polls `results/upnp-client-result.txt` for the OK verdict + the netns hostname identity gate). Every wire assertion is pinned against the live-captured reference shape (recorded in the class javadoc); the NOTIFY leg is measure-or-skip gated — the reference egresses NOTIFY with `IP_MULTICAST_LOOP=0` (upstream `minissdp.c` `loopchar = 0`, verified with a self-sent LOOP=1 control), so discovery is pinned by the M-SEARCH leg (RFC 6331). **READ-ONLY contract**: no AddPortMapping — on a shared runner that mutates the host's NAT rules.
- **Module fix found by the reverse cell** (`iot/upnp`, its own commit): `ContentDirectory.addContent` of a CONTAINER-typed item never registered the container in the container index → Browse returned a SILENTLY EMPTY child list to the live upnpclient. Fixed + unit-pinned (the user directive: the missing basic-functionality unit tests were added); plus the SCPD model-generation enforcement (the hardcoded SCPD text blocks replaced by spec-pinned `ScpdDocument` models, +10 generation/parsing/spec-pin tests, 556 → 566 module tests).
- **Test fix (caught by the fresh pre-commit local XML run)** — `UpnpMediaServerInteropTest` first read the verdict file at `interop-tests/results/...` relative to the JVM working directory (the repo-root convention of the in-VM console launcher), but Gradle sets the test worker's cwd to the interop-tests PROJECT directory (the gRPC reverse-cell convention: `results/client-result.txt`) — the marker was never found, the 60 s marker wait timed out, and the cell would have silently SKIPPED in every gradle run (locally AND in CI). Fixed to `results/upnp-client-result.txt` (the compose `./results:/results` mount is that same directory); the in-VM console run needs `-w` on the interop-tests directory for the relative path. Post-fix verification: the marker arrives within the client's ~7 s retry cadence and the local run SKIPs on the intended gates (reverse: netns-identity gate in ~2 s — the suite time dropped 60.2 s → 2.0 s).
- `.github/workflows/ci.yml` (new group) — `interop-upnp`: `containers: "upnpd-test"` (the health-wait list), `diagContainers: "upnpd-test upnpclient-test"` (the one-shot client has no healthcheck → the grpc pattern: diagnostics + stale pre-clean only), `expectHostPorts: "5000"` (miniupnpd httpd listens all-interfaces `*:5000` — verified live via `ss`; the gate's 127.0.0.1 TCP probe proves listener liveness and the LAN refusal is HTTP-request-level, so the loopback probe is not rejected), `failIfNoTests: "true"`.
- Dep mirror (BOTH files, the standing rule): `lego-flow-upnp` test dependency in `interop-tests/pom.xml` + root `build.gradle.kts` `setupInteropTestsModule` (upnpclient is container-internal — no JVM dependency).
- `doc/ci-groups.md` — the `interop-upnp` row (both roles, the host-net netns + expectHostPorts notes) and the service-isolation row; `AGENTS.md` Reference Servers row.

### Verification (local, Colima)

- Module (`iot/upnp` commit): 566 tests / 0 failures; +12 tests vs the 554 recorded baseline (2 container-index unit pins + 10 SCPD generation/parsing/spec-pin tests).
- Forward cell in-VM (the JUnit console launcher inside the netns — the local path the Colima Mac cannot take): 9/10 PASS + 1 documented skip (`testNotifyAlive` — the reference's LOOP=0 egress, measure-or-skip).
- Reverse cell in-VM: 1/1 PASS — the upnpclient verdict `OK` (UDN match, ROOT_ITEMS=1, CONTAINER_ITEMS=2, both titles, MEDIA_BYTES=131072, PROTOCOL_INFO `http-get` + DLNA.ORG_PN); the client container exited 0. Two live-caught defects fixed: the marker-rewrite contract (first version wrote the marker once → 60 s timeout + false SKIP) and the client's GetProtocolInfo pin (`SourceProtocolInfo` — unverified recall; the pinned CM v1.0.1 §2.4.1.1 Table 4 names the OUT arguments `Source`/`Sink` — lego was spec-correct, the client pin was wrong).
- Fresh local Mac XML (the CI-equivalent command, no in-VM): 11 tests / 11 skips, EXPECTED locally (host-net mode exposes no published ports into the VM's netns; the cross-stack leg is CI-verified). Two runs: the first exposed the results-file path defect above (the reverse cell's 60.2 s marker-timeout fingerprint); the post-fix run SKIPs on the intended gates — reverse on the netns-identity gate (suite time 2.0 s), forward on the reachability gate.
- Pinned spec (new, in `iot/upnp/doc/specs/`): `UPnP-av-ConnectionManager-v1-Service.pdf` (v1.0.1, 70 pp) — the `Source`/`Sink` naming evidence.
- Local environment finding (recorded, not fixed — it is Colima, not the rig): while the `upnpd` host-net container runs, Colima's `limactl` forwarder holds UDP `*:1900` on the Mac, and the upnp module's L3 E2E suites (which bind :1900) SKIP on the measure-or-skip gate until the container is torn down (the forwarder releases the socket ~20 s after `compose down`). CI ubuntu has no limactl and the interop group runs in a separate job from the module suites, so there is no collision there.
- Teardown clean — both containers removed, no containers left running.

## 2026-12-30: interops-ext — CI 141947879704 fixed: `WampInteropTest.testRpcCall`'s REGISTERED latch starved its full 30 s on a HEALTHY router — the listener-attachment race in the test helper, fixed structurally (WIP §8.41)

### Scope

The single failure of run 141947879704 (the pushed gRPC-era state — the UPnP commits were still unpushed, so the run has no `interop-upnp` job): the `interop-wamp` job, `WampInteropTest > testRpcCall()` — `AssertionFailedError: Expecting value to be true but was false` at `WampInteropTest.java:160` (`registerLatch.await(30, TimeUnit.SECONDS)`), "4 tests completed, 1 failed", BUILD FAILED 1m 17 s.

### Evidence-gated classification (Flake-Fix Discipline: classify before fixing)

The failure is a **test-side dispatch-layer loss**, not load and not protocol — three independent pieces of evidence:

1. **The router was healthy** — the job's diagnostic dump: `wamp-router-test Up About a minute (healthy)`, `state=running restarts=<no value> exit=0 oom=false`; VM 4 cores / 16 GB free. The D-56/D-57 gate machinery works: the service was alive and healthy through the whole test window.
2. **The regime was normal** — `testPubSub` (the OTHER full request/ack round trip: SUBSCRIBED ack + publish → EVENT delivery) **passed in 0.4 s immediately AFTER** testRpcCall's 30 s starve. A whole-machine stall would have slowed both; the load was not the coupling.
3. **The mechanism, read from the code** — `WampWebSocketClient` dispatches every received message to a SINGLE handler slot (`AtomicReference<Consumer<WampMessage>>`, `onMessage` REPLACES the slot in place), and `connect()` leaves its WELCOME handler in the slot. `testRpcCall` sent `callee.register("com.example.add")` (the REGISTER request) and ONLY THEN attached the latch handler — a timely REGISTERED arriving in the gap was dispatched to the stale WELCOME handler (a no-op for non-WELCOME types) and never reached the latch; the latch then starved its full 30 s budget for an ack that had already been delivered and dropped. The built-in control: `connect()` sets its WELCOME handler BEFORE sending HELLO, and that ack arrives on every run — the same dispatch path works when the listener precedes the trigger.

Class: listener attached after the trigger (a past event never re-fires for a listener attached afterwards) → **structural fix = the reorder**, NOT a budget change (the 30 s budget was correct; the message simply never reached the latch).

### Changes (`WampInteropTest.java` only — no production code involved)

- `testRpcCall` — the whole `callee.onMessage(...)` block (REGISTERED + INVOCATION handler) moved ABOVE `callee.register("com.example.add")` — the exact ordering that starved on CI. The INVOCATION branch is safe with the early attachment: an INVOCATION can only arrive after the caller's CALL, which happens after the register latch.
- `testPubSub` — the SUBSCRIBED `subscriber.onMessage(...)` block moved above `subscriber.subscribe("test.topic")` — the SAME latent race in the sibling test (the EVENT handler was already correctly ordered before `publisher.publish` — the asymmetry is exactly what made testRpcCall flake while testPubSub passed).
- Class javadoc — the standing invariant (the #50-style convention of citing the demonstrated CI run): every request/ack pair attaches its listener BEFORE sending the request, with the mechanism and the CI 141947879704 case recorded.
- Broader audit: `MqttMosquittoInteropTest` audited and SAFE (its `onMessage` is registered before the subscribe/publish triggers — no shared helper, each client's listener set before its first request) — the race is limited to the WAMP helper's single-slot dispatch plus the two send-then-attach sites in this class.

### Verification (local, Colima)

- `docker compose -f docker-compose.wamp.yml up -d` → crossbar healthy in ~3 s.
- `./gradlew :interop-tests:test -PskipInteropTests=false -Pinterop.group=interop-wamp --rerun-tasks --no-daemon` → BUILD SUCCESSFUL; FRESH XML: `WampInteropTest` **4/4, 0 failures, 0 errors, 0 skips** — testSessionEstablishment 0.234 s, testMultiRealm 0.028 s, **testRpcCall 0.066 s** (the formerly-starved path now resolves its latch in well under a second), testPubSub 0.062 s.
- `docker compose down --remove-orphans` — clean, no containers left.

### CI note

The fix rides the next push (the UPnP commits' push is pending; run 141947879704 predates them — its first `interop-upnp` run comes with the same push). The next wamp interop run confirms the reorder under the CI load regime; the class javadoc records the demonstrated case, so the listener-before-request ordering is a documented invariant, not a local convention.

## 2026-12-30: Documentation audit (task #27, S3/S4/S5) — the interop docs are now a single source of truth: COMPATIBILITY.md rewritten as the scoped matrix, COMPARISON.md dropped, README de-duplicated, ARCHITECTURE diagram rebuilt

- **S4** — doc/COMPARISON.md DROPPED: a ~130-row per-test-method inventory that referenced a nonexistent `SshServerInteropTest` and carried unverifiable external claims ("Apache MINA SSHD ✅ Tests OpenSSH"; "Netty Telnet ❌ No telnet module" while netty-codec-telnet exists in the repo); the telnet module's inbound reference repointed to doc/ci-groups.md.
- **S5** — doc/COMPATIBILITY.md REWRITTEN: the old version drifted into false "not implemented" claims (it was a per-feature checklist, which is each module's doc/COMPATIBILITY.md job). The new version is the scoped reference/role/group matrix — 29 "References verified in CI" rows (pinned reference, roles, CI group) + the local-only/assumption-gated section + the evidence discipline (the reference parser is the oracle). The MANDATORY maintenance rule (every interop change updates doc/ci-groups.md AND doc/COMPATIBILITY.md in the same commit) is wired into interop-tests/AGENTS.md as the "Docs sync rule".
- **S3** — README.md de-duplicated: the 12-row group table + SSH class table (duplicates of doc/ci-groups.md) and the stale "Test Coverage" section replaced with pointers; doc/ARCHITECTURE.md's mermaid rebuilt (7 test-side nodes → 11 reference-service nodes covering all 16 groups) and its 10-row compose table replaced with a pointer to the canonical table (the 4th copy).
- **S2** — the drifted TOC dropped from doc/REQUIREMENTS.md.

## 2026-12-30: CI 142379619428 (first interop-upnp CI run) — the `results/` bind-mount directory was daemon-created as root: `UpnpMediaServerInteropTest.setUp` could not clear the stale marker (AccessDeniedException), fixed structurally

The first `interop-upnp` CI run: `UpnpMediaServerInteropTest` died in
@BeforeAll — `Files.deleteIfExists("results/upnp-client-result.txt")` threw
`AccessDeniedException`. Mechanism (demonstrated): the compose
bind-mounts `./results:/results`; on a fresh CI workspace the directory is
absent, so the docker daemon creates it as root:root 0755 when the client
container first writes — the test user cannot unlink inside it. Locally the
directory pre-exists (user-owned) so the trap is fresh-workspace-only; grpc
(the sibling mounter) passed in the same run because its one-shot client
writes only after the test's setUp, so its deleteIfExists hit a nonexistent
file (no-op). EACCES reproduced locally (0555 directory → identical
exception). Classification: environmental coupling (workspace ownership) —
structural fix, not a budget: (1) the gate now `mkdir -p results` as the job
user before `compose up` (ci.yml `interoperability-tests` — covers both
mounters); (2) the test's guard fails LOUDLY on AccessDeniedException with
the exact remediation (a marker that cannot be cleared cannot be trusted as
"rewritten in this run", so the alive-check would be unsound). ci-groups.md
"Service isolation" documents the volume + rule. Verification: fresh local
XML — 11 tests / 11 skips / 0 failures (the intended local profile; the
cross-stack leg is CI-verified — the next interop-upnp run confirms the
marker is now clearable). WIP §8.42.

---

## Commit: interop-tests pom — remove duplicate dependency declarations (2026-12-31)

### Original Request
> "RWAMP pipeline failed. fix it." — the RWAMP CI `Install lego-flow to local
> Maven` step (run 143207927914) died loading this reactor: ubuntu + macOS
> jobs `##[error]exit code 1`, Windows green.

### Findings
- `pom.xml` carried THREE duplicate dependency declarations introduced by
  `03c967fa` (Cleanup protocols, 2026-12-14): `lego-flow-redis` (×2),
  `lego-flow-ftp` (×2), `lego-flow-ldap` (×2) — identical GAV + `test` scope.
- Model validation severity is Maven-version-dependent within 3.9.x: the
  ubuntu-24.04 runner image's Maven treats the duplicates as a FATAL error
  ("The build could not read 1 project") — ANY Maven command that loads the
  full reactor (incl. `-pl messaging/wamp -am`, which sibling projects' CI
  install steps use) fails. Newer 3.9.x (Windows image, local 3.9.16)
  downgrades the same condition to a WARNING, which is why Windows CI and
  local macOS builds passed while ubuntu/macos CI jobs failed.
- The POM was invalid on strict Maven regardless of the warning — fixed by
  removing one of each duplicate pair (no declaration changes otherwise).

### Verification
- `mvn -q validate -DskipTests` (full reactor load — the exact phase that
  failed in CI): clean, exit 0, no duplicate warnings.
