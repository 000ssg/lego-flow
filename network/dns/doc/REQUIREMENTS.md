# DNS Module — Requirements

## Timeline Overview

- **Module Added**: June 2026
- **Tests**: 25
- **Dependencies**: blocks (DP/DF), service (TCP/UDP transport), http (DoH transport)
- **Standards**: RFC 1034, RFC 1035, RFC 4033-4035 (DNSSEC), RFC 8484 (DoH), RFC 7858 (DoT)

---

## Requirements

### Wire Format Codec
1. Encode and decode DNS messages per RFC 1035, Section 4
2. Parse 12-byte header: ID, flags (QR, OPCODE, AA, TC, RD, RA, AD, CD, RCODE), section counts
3. Encode/decode domain names with label-length format and compression pointers (0xC0 prefix)
4. Handle compression pointer cycles with a maximum jump limit (128)
5. Decode questions (QNAME + QTYPE + QCLASS) and resource records (NAME + TYPE + CLASS + TTL + RDLENGTH + RDATA)
6. Support all 19 implemented record types in RDATA encode/decode
7. Big-endian byte ordering for all multi-byte integers
8. Validate message structure and reject malformed input with DnsFormatException

### Domain Names
1. Parse dotted string representation with optional trailing dot (FQDN)
2. Case-insensitive comparison per RFC 4343 (preserve original case, compare lowercase)
3. Enforce 63-byte maximum label length
4. Support root domain (empty label list, string ".")
5. Provide parent(), isSubdomainOf(), matchesWildcard(), prepend() operations
6. Compute wire-format length for name compression and buffer sizing
7. Canonical lowercase form for DNSSEC ordering

### Record Types
1. Standard types (RFC 1035): A, NS, CNAME, SOA, PTR, MX, TXT
2. Extended types: AAAA (RFC 3596), SRV (RFC 2782), NAPTR (RFC 3403), CAA (RFC 8659)
3. EDNS0: OPT pseudo-record (RFC 6891) with UDP payload size, extended RCODE, DNSSEC OK flag
4. DNSSEC types (RFC 4034): DNSKEY, RRSIG, DS, NSEC
5. NSEC3 types (RFC 5155): NSEC3, NSEC3PARAM
6. Pseudo-type: ANY (255) for wildcard queries
7. Sealed RDATA interface for exhaustive pattern matching

### Response Codes and Operation Codes
1. Response codes: NOERROR, FORMERR, SERVFAIL, NXDOMAIN, NOTIMP, REFUSED, YXDOMAIN, YXRRSET, NXRRSET, NOTAUTH, NOTZONE
2. Operation codes: QUERY, IQUERY (obsolete), STATUS, NOTIFY, UPDATE
3. Record classes: IN, CH, HS, ANY

### Authoritative Server
1. Bind to both UDP and TCP on the same address
2. Use virtual threads for concurrent query handling
3. Support pluggable query handler via DnsHandler functional interface
4. Zone-based query routing: walk domain name parents to find matching zone
5. Authoritative zone with SOA record, indexed record storage by name and type
6. Record lookup: exact match, wildcard match (*.parent), CNAME chasing
7. Correct NXDOMAIN handling: return SOA in authority section
8. No-data response: name exists but no matching type, return SOA
9. Include NS records in authority section for successful queries
10. UDP truncation: set TC flag when response exceeds 512 bytes
11. TCP: 2-byte big-endian length prefix per RFC 1035, Section 4.2.2
12. Statistics: query count and response count tracking

### Zone File Parser
1. Parse BIND-format zone files per RFC 1035, Section 5
2. Handle $ORIGIN directive for setting default origin
3. Handle $TTL directive for setting default TTL
4. Support @ shorthand for current origin
5. Support multi-line records with parentheses
6. Parse time suffixes (w, d, h, m, s) in TTL values
7. Support record types: A, AAAA, NS, CNAME, MX, SOA, TXT, SRV, PTR, CAA
8. Handle inline comments (semicolon)
9. Implicit name inheritance from previous record

### Zone Management
1. Programmatic zone creation with convenience methods: addA, addAAAA, addNS, addCNAME, addMX, addTXT, addSRV
2. Validate that records belong to the zone (subdomain check)
3. Thread-safe concurrent access using ConcurrentHashMap
4. Query handling directly on zone (handleQuery method)

### DNS Client
1. Send queries over UDP, fall back to TCP if response is truncated (TC flag)
2. Direct TCP query method for large responses
3. Configurable server address and query timeout
4. Async query via CompletableFuture

### High-Level Lookup
1. Resolve hostname to IPv4 addresses (A records)
2. Resolve hostname to IPv6 addresses (AAAA records)
3. Resolve hostname to all addresses (A + AAAA)
4. Look up MX records sorted by preference
5. Look up SRV records sorted by priority and weight
6. Look up TXT records
7. Reverse DNS lookup (PTR) for both IPv4 (in-addr.arpa) and IPv6 (ip6.arpa)

### Stub Resolver
1. Forward queries to configurable upstream DNS server
2. TTL-based response caching
3. Cache-first lookup: return cached records if available and not expired
4. Cache all sections of responses (answer, authority, additional)

### Recursive Resolver
1. Iterative resolution starting from root hints (13 root servers)
2. Follow NS referrals down the delegation chain
3. Extract glue records from additional section for referral addresses
4. Fall back to cache for NS name resolution when glue is missing
5. Maximum recursion depth (20) to prevent infinite referral loops
6. Configurable root servers and timeout per hop
7. Return SERVFAIL on resolution failure

### DNS Cache
1. TTL-based expiry: compute absolute expiry time from TTL at insertion
2. Automatic TTL adjustment on read: return remaining seconds
3. Lazy eviction on get(): remove expired entries during lookup
4. Explicit eviction via evictExpired()
5. Thread-safe concurrent access via ConcurrentHashMap
6. Configurable maximum entries (default 10,000)
7. Skip caching OPT pseudo-records and zero-TTL records

### Transport — UDP
1. Single datagram send/receive via DatagramChannel
2. Configurable receive timeout via SO_TIMEOUT

### Transport — TCP
1. 2-byte big-endian length prefix for framing
2. Configurable connect and read timeout
3. Full message read with truncation detection

### Transport — DNS-over-HTTPS (RFC 8484)
1. HTTP POST with Content-Type: application/dns-message
2. HTTP GET with base64url-encoded query in ?dns= parameter
3. Configurable DoH server URI
4. Custom HTTP client support

### Transport — DNS-over-TLS (RFC 7858)
1. TLS connection on port 853 (configurable)
2. Same 2-byte length prefix framing as TCP
3. Configurable SSLContext for custom trust stores
4. TLS handshake before DNS exchange

### DNSSEC Validation
1. RRSIG signature verification: check temporal validity, key tag, algorithm
2. Build canonical signed data: RRSIG fields + sorted canonical RRset
3. RSA-SHA256 (algorithm 8): parse exponent/modulus from DNSKEY, verify with JCA
4. ECDSA-P256-SHA256 (algorithm 13): parse X/Y coordinates, convert r||s to DER, verify with JCA
5. DS record validation: compute digest of wire-format owner name + DNSKEY RDATA
6. Support DS digest types: SHA-1 (type 1) and SHA-256 (type 2)
7. Type bit maps encoding/decoding for NSEC/NSEC3 records

### Demo Applications
1. DnsServerDemo: authoritative server with example.com zone, client lookups for A, MX, TXT
2. ZoneManagementDemo: BIND zone file parsing, zone queries, NXDOMAIN handling

---

## 2026-12-08: enforce_dpdf CI fix (WIP.md D-31) — `DnsServer` bind-pair retry, load-tolerant eval deadline

### Context
CI run 129734488109: (1) `TransportEvaluationTest.evalServiceBranch`
failed on macos+ubuntu — a single query exhausted the 5 s per-query
deadline under the full-graph parallel CI load (whole-JVM stalls of
>5 s); (2) `evalSocketBranch` failed on windows — `BindException` in
`DnsServer.start()`: the UDP bind allocates an ephemeral port, the
subsequent TCP bind to that port is not atomic, and under parallel
load another socket took the port in the gap.

### Change
- `DnsServer.start()` — bounded 3-attempt retry of the whole UDP+TCP
  bind pair (fresh kernel-assigned port per attempt); the vthreads
  now start only after BOTH binds succeeded (previously the UDP
  vthread started before the TCP bind); on final failure the state
  rolls back (running flag + executor) so `start()` can be retried
  cleanly.
- `TransportEvaluationTest` — per-query deadline 5 s → 30 s
  (`QUERY_DEADLINE`): a budget is a hang detector, not a rate
  limiter (the measured latency is the actual elapsed time); the
  class-level `@Timeout(300)` still catches a genuinely hung
  exchange.

### Verification
- dns module suite 442/442 green; `TransportEvaluationTest` rerun in
  the D-31 forced-rerun shake-out (0 failures)

See WIP.md D-31.

---

## 2026-12-08: CI run 130048558049 fix (WIP.md D-33) — 60 s eval query deadline, idempotent legacy `DnsService` teardown

### Context
CI run 130048558049 (macos-latest) failed `TransportEvaluationTest.
evalServiceBranch` — a single query exceeded even the D-31 30 s
`QUERY_DEADLINE` under a whole-JVM stall. Separately, the legacy
`DnsService` carried the same latent disconnect race the ssh E2E
exposed: `DnsChannelHandler.onDisconnect` (selector thread) and an
explicit `disconnect()` race to `transitionTo(STOPPED)` through the
`isConnected()` TOCTOU guard.

### Change
- **`TransportEvaluationTest`** — `QUERY_DEADLINE` 30 s → 60 s — a hang
  detector, not a rate limiter; the class-level `@Timeout(300)` still
  catches a genuinely hung exchange.
- **`DnsService`** — idempotent teardown: a one-shot `AtomicBoolean`
  claim at the top of `doDisconnect`; the racing disconnect is a no-op,
  not an exception (STOPPED is terminal; every other invalid transition
  still throws). Same fix as `SshClientService` (D-33).

### Verification
- `./gradlew :lego-flow-dns:test` — 442 tests, 0 failures

See WIP.md D-33.

---

## 2026-12-15: opt_2 P0-2 — no-timeout select wiring in the A/B eval + D-38-scale flush budget

### Background
The service-branch A/B p99 sat in the ~60 ms regime (= the bounded select poll window; opt_2 WIP B-2). The service module's P0-2 change made the no-timeout select mode the data-selection default; the eval now runs that mode, and the one-shot TCP fallback's flush-before-close budget (D-12) was re-scaled to the D-38 load-tolerance policy.

### Changes
- **`TransportEvaluationTest`** — both the server and client channel managers are now built with `SelectableChannelManager.NO_TIMEOUT_SELECT` (unbounded `select()` + the 1 s backstop scheduler) instead of the bounded 50 ms poll; the baseline (bounded) medians stay recorded in the opt_2 WIP ledger as the before-rows.
- **`DnsServerService.DEFAULT_TCP_READ_TIMEOUT_MS`** 5 s → 30 s: the value doubles as the flush-before-close budget of the one-shot TCP close path, and in the 7-module 10-worker parallel-suite run (the CI load regime) the drain task was starved past 5 s once — the flush expired and the close discarded the still-queued response (client: bare EOF, "Connection closed before message length"). A vanished peer does not hold the budget: the drain's write fails fast and the flush returns false at its open check.

### Verification
- A/B re-run (5 runs + warmup): service **8439.01 q/s** (baseline 190.75), p50 0.08 ms, **p99 0.59 ms** (baseline 60.87 — out of the ~60 ms regime, at/above the socket branch this run); socket branch unchanged code path (5121.04 q/s this run — machine noise vs the baseline's 2641.14).
- `./gradlew :lego-flow-dns:test` — 519 tests, 0 failures; re-verified in the 7-module parallel suite (2927 tests across dns/ftp/upnp/amqp/nats/xmpp/stomp, 0 failures) after the budget fix.

See doc/plans/opt_2/WIP.md (Phase 1, O2-6/O2-7/O2-8).

---

## 2026-12-15: D-16 accept-path race in the one-shot TC→TCP path — idempotent per-connection transport (opt_2 WIP O2-11)

### Background
The full-suite regression verifying opt_2 Phase 3 (P0-1) failed the dns service-branch one-shot TC→TCP exchange at ~1 % per exchange: the server's 30 s read budget expired and the client saw a bare EOF ("Connection closed before message length"). Per-event tracing (opt_2 WIP O2-11) showed the cause is the manager's accept path, which is not ordered with the first read (enforce_dpdf WIP D-16): `handleAccept` registers the accepted channel and wakes the selector **before** `fireConnect` runs, so a fast client's query can be read and dispatched as `onRead` before `onConnect` created the per-connection `PipelineByteTransport`. The pre-fix `onRead` did a map lookup and **dropped** the bytes on null — the exchange then died on its read budget. Bisection exonerated the Phase 3 code (P0-1/P0-2/P0-3); the registration-site wakeup of P0-2 widened a pre-existing window from a poll-boundary coincidence to a systematic interleave.

### Changes
- **`DnsServerServiceHandler`** — the per-channel `PipelineByteTransport` is now created through `transportByChannel.computeIfAbsent(channel, PipelineByteTransport::new)` from **both** `onConnect` and `onRead`: whichever event wins the race, the transport exists exactly once, and a first read that wins is buffered into it, never dropped. The manager keeps the registration → wakeup → `fireConnect` order (D-16: the handler's first `send()` needs the key registered to arm `OP_WRITE`).

### Verification
- New `DnsOneShotTcpConnectRaceTest` — 3000 one-shot TC→TCP exchanges (60-record bulk answers, `NO_TIMEOUT_SELECT` managers): pre-fix it failed within the first ~100 exchanges; post-fix 3000/3000 green.
- `./gradlew :lego-flow-dns:test --rerun` — 520 tests, 0 failures.

See doc/plans/opt_2/WIP.md (O2-11) and service `doc/ARCHITECTURE.md` § "Accept Path Contract (D-16)".

---

## 2026-12-16: Bind-pair retry gains a growing backoff and a 5th attempt (CI run 134111499609)

### Background
The windows test job of CI run 134111499609 (a labelled PR run under `--parallel` part-c-class load) failed the dns suite with three `BindException: Address already in use` on port-0 (ephemeral) UDP→TCP bind pairs — the D-31 race from a different angle: three IMMEDIATE retries (no backoff, 3 attempts) collided in a row because the contention window (a sibling socket's allocation in the UDP→TCP gap, plus dense ephemeral allocation under parallel load) outlives an immediate re-bind. This is the same regime as run 129734488109 (the D-31 original) with the retry budget proven insufficient under heavier parallel load.

### Changes
- **`DnsServer.start()`** — the UDP→TCP bind-pair retry now runs **5 attempts** (was 3) with a **growing backoff** between them (100/250/500/1000 ms, `bindBackoff`: the sibling's allocation needs time to settle). `bindBackoff` is package-visible so the service branch carries the same schedule.
- **`DnsServerService.doConnect()`** — the mirrored retry loop (D-31, run 131857053074) adopts the same 5-attempt + backoff schedule.
- **CI (`.github/workflows/ci.yml`, windows job)** — a best-effort `netsh int ipv4 set dynamicport start=10000 num=55000` step widens the Windows dynamic range (default 49152-65535, ~16k ports — the exhaustion floor for port-0 churn) before the tests; a refusal logs a warning and the in-test retry is the backstop.
- **CI (root `build.gradle.kts` + ubuntu part job)** — see the top `doc/REQUIREMENTS.md` entry for the global part: the OOM of the same run (native exhaustion of the 6-worker part-c agent) is addressed with a 1g per-worker heap cap on CI plus `-XX:+HeapDumpOnOutOfMemoryError` and a failure-time heap-dump upload.

### Verification
- `./gradlew :lego-flow-dns:test` — 520 tests, 0 failures locally (all suites bind port-0 pairs under the new loop; the backoff path fires only on a real collision, so no local timing change in the happy path).
- ci.yml YAML validation; the netsh step is best-effort by design (a refusal must never fail the job).

---

## 2026-12-16: one-shot TCP exchange — 90 s server read/flush scale + bounded client retries (CI run 134701147783 bare EOF)

### Background
CI run 134701147783 failed part c 1/518 (dns): `DnsOneShotTcpConnectRaceTest.oneShotTcpLoopStaysGreen` — `java.io.IOException: Connection closed before message length` at `DnsTcpFraming.read:50` (the client's first length byte read returned -1) inside the 3000-exchange one-shot TCP loop, inside the same ~3-min whole-machine stall window that starved the upnp SSDP discoveries on the same agent (the two failures' windows overlap at 15:32→15:35; the CI log carries no server-side log lines — the test JVM's logback output is not visible in the job log — so the exact server path is reasoned from the code: either the client's query write was starved in its outbound queue past the 30 s server read deadline — the server closed with nothing on the wire — or the response was still queued when the D-12 flush-before-close expired and `close()` discarded it. Both paths produce exactly the observed bare EOF; the D-12 javadoc records the same symptom at the earlier 5 s budget).

### Changes
- **`DnsServerService`** — the one-shot TCP per-connection read/flush budget (the D-12 flush-before-close rides the same constant) raised 30 s → 90 s, the D-38/D-39 heavy-regime scale (the db/mail precedent): the SERVER read must outlast the CLIENT's legitimate worst case — the query bytes stuck in the client's outbound queue past a selector-drain starvation — and the flush must outlast the writable-event drain starving. A vanished peer still fails fast at both (the read deadline; the drain's write failing and latching the transport closed).
- **`DnsClientService.queryTcp`** — the one-shot TCP exchange now retries up to **3 attempts** on any pre-response `IOException` (bare EOF, mid-message truncation, read/connect timeout): a DNS query is a pure read (idempotent), and an exchange that failed before a full response produced nothing the server could double-answer. Each attempt is a fresh connection/transport/registration; the interrupt path rethrows unchanged.

### Verification
- `./gradlew :lego-flow-dns:test --rerun` — 520 tests, 0 failures (incl. `DnsOneShotTcpConnectRaceTest` 1/0); no test pins the old single-attempt failure timing (the failure-path suites run against live loopback servers).

---

## Related Documentation

- [Module README](../README.md) | [Architecture](ARCHITECTURE.md) | [Compliance](COMPLIANCE.md)
- [Root README](../../README.md) | [Root Architecture](../../../doc/ARCHITECTURE.md)

---

**Last Updated**: 2026-12-16

## 2026-12-17: Documentation re-scope (root AGENTS.md "Documentation Scoping")

- `AGENTS.md` — volatile per-commit info removed (test count; the two CI-run IDs in the one-shot-TCP 90 s-scale and bind-backoff lines, now general stall/contention statements; per-suite counts in the D-41 contract-suite bullet; the module line-coverage-floor line); the count lives in the `README.md` Tests badge, run history in this document.

## 2026-12-18: docs — code-vs-doc verification sweep + badge sync

- `README.md` — Tests badge synced to 520; the package tree's `dnssec/` corrected to `rdata/dnssec/`.
- `doc/ARCHITECTURE.md` — the server bind retry is "up to 5 times" (the `DnsServer.bindBackoff` 5-attempt ladder), not 3.

## 2026-12-19: one-shot per-connection state — protocol-sized rings + deterministic accepted-channel close (CI run 136373492986 worker OOM)

### Background
CI run 136373492986 (the first coverage-enabled run of the branch — JaCoCo on
every worker, D-53 1 g heap cap) killed the `:lego-flow-dns:test` worker with
`Java heap space` (277 MB hprof artifact). The one-shot TC→TCP race loop
creates ~3000 accepted connections per run, and the per-connection state was
~160 KB+ — TWO 64 KB `PipelineByteTransport` inbound rings (client + server)
plus the 8 KB manager read buffers plus the channel object graph. There is NO
structural leak: a local leak probe (3200 exchanges, weak references, live-
heap sampling, manager-map reflection — under JaCoCo + the 1 g cap) showed a
flat ~5.8 MB live set, zero retained transports (`transportByChannel` always
0), and zero open accepted channels. The OOM is load-dependent: under the
documented 5–15 s vthread dispatch regime (a 3 min whole-machine stall has
been observed, run 134701147783) the in-flight/late connection state outlives
its exchange window on a 1 g + JaCoCo worker, and the accepted sockets were
never closed deterministically — the manager's EOF path cancels the selection
key and fires `fireDisconnect` but never closes the accepted channel, so the
sockets stayed open until the GC cleaner ran, parking fds, kernel buffers, and
the channel object graph for the whole run. 277 MB live ≈ 91 KB per
connection, the shape above.

### Changes
- **`DnsServerServiceHandler`** — the per-connection ring now starts at
  4 KB (`TCP_RING_INITIAL`): the one-shot exchange reads a ~60 B query and the
  ring grows on demand for a large response, so the 64 KB × ~3000-connection
  pre-allocation that OOMed the worker is gone (~5× smaller per-connection
  state; the growth semantics are unchanged).
- **`DnsServerServiceHandler`** — `onDisconnect`/`onError` now close the
  accepted socket deterministically (`closeAcceptedChannel`: idempotent — the
  manager's IOException path may have closed it already — and a failing close
  is contained at debug level, the map untouched). The one-shot server owns
  the accepted socket's lifecycle: it must not depend on the GC cleaner for
  socket release (the 277 MB live-heap shape).
- **`DnsClientService`** — the TC→TCP fallback ring starts at 4 KB
  (`TCP_FALLBACK_RING_INITIAL`), the same protocol sizing on the client side.
- **`DnsServerServiceEndToEndTest`** — +1 pin in the EXISTING class (owner
  directive: no new class, the branch has module coverage):
  `onDisconnectClosesAcceptedChannelAndContainsCloseFailure` — a healthy
  accepted socket is closed by `onDisconnect` (asserted on the real socket's
  `isOpen()`), and a close that throws is contained with the per-connection
  transport map intact for the next connection. The JDK 25 `SocketChannel`
  test double injects the failure through `implCloseSelectableChannel()` —
  `close()` is final in the SPI base and delegates through the final
  `implCloseChannel()` to that hook — and implements the full JDK 25 abstract
  set (gather/scatter included; `NetworkAddress` is gone). The catch arm has
  no E2E stimulus that reaches it, so it is pinned directly (D-55: the
  module's floor lives on a stable line set).

### Verification
- Local leak probe (3200 one-shot exchanges, JaCoCo + 1 g): live heap flat, no
  retained state — the fix removes the load-dependent surface, not a leak.
- `:lego-flow-dns:test` clean local run — 521 tests (was 520), 0 failures;
  line coverage 83.46 % (floor 0.83, +0.46 % headroom);
  `DnsServerServiceHandler` class coverage 52.6 % → 71.9 %.
- `:lego-flow-dns:test` under the CI regime (`CI` env + 1 g heap cap +
  JaCoCo) — green; the one-shot race suite re-run under concurrent 4-suite
  load, green.
- Mutation check: neutralizing `closeAcceptedChannel` fails the new pin at
  the healthy-arm assertion (restored).

README Tests badge: 520 → 521.

## 2026-12-19: one-shot socket closed at exchange completion + loop sized to pin strength, not machine load (CI run 136453263455 worker OOM — 3rd dns CI failure)

### Background
CI run 136453263455 (PR #6, merge of ee5a4ea8 — the 2026-12-19 fix commit
ABOVE — into the base; confirmed in the checkout log: "HEAD is now at
6fe0457 Merge ee5a4ea8...") killed the `:lego-flow-dns:test` worker again
with `Java heap space` (Test Executor 9, 13:46:09; 302 MB hprof artifact
17312153853). The 4 KB ring sizing + `closeAcceptedChannel` of the previous
entry were in the code and did not prevent it. Diagnosis from the log (evidence
gate — the mechanism is demonstrated in the run, not inferred):

- The machine (4 cores / 15 GB part-c agent, COVERAGE: true — JaCoCo on every
  worker) was in a sustained ~6 min MEMORY CRISIS: 13:40:20 the upnp E2E
  latch starved (90 s budget, both legs alive); 13:40:23 a worker OOM'd and
  dumped its heap (pid 2894); 13:43:29 `JPLISAgent !errorOutstanding` — the
  OS refused a NATIVE allocation machine-wide (the D-53 native-exhaustion
  signature); 13:46:09 the dns worker died of heap space. The dns worker was
  the last to fall, not the only victim.
- Both OOM runs of the branch (136373492986, 136453263455) were COVERAGE
  runs on this machine class; the D-53 1 g per-worker cap was sized WITHOUT
  JaCoCo (a single trivial dns test worker peaked at ~760 MB RSS locally
  under the 1 g cap + JaCoCo: heap commit + metaspace + threads + probes) —
  four of those in sustained peak on 15 GB crosses the ceiling.
- Structural audit of the dns suite (3rd dns CI failure in a short window
  triggered the full isolation review, Flake-Fix Discipline): the ONE
  heavy-churn workload is `DnsOneShotTcpConnectRaceTest` — 3000 real-socket
  one-shot exchanges, each a fresh socket pair + transports + manager
  registrations + a `TcpFallbackService` identity. Everything else in the
  suite is small loops (≤ 60) or in-memory; `TransportEvaluationTest`
  (1100 queries × 5) is CI-excluded (transport-eval tag). Two couplings
  made the loop the OOM amplifier: (1) the accepted socket's lifetime
  depended on the CLIENT'S FIN + the manager's EOF dispatch — under the
  5–15 s stall regime each one-shot connection's state stayed open for the
  whole stall window, and a backlog of in-closing connections accumulates;
  (2) the 3000 count sized the machine load, not the pin — the D-16 race
  the loop pins fails pre-fix at ~1 %/exchange (failures within the first
  ~100 of 3000), so 500 exchanges fail pre-fix with ≈ 99.4 % probability.

### Changes
- **`DnsServerServiceHandler.onConnect`** — the finally now calls
  `closeAcceptedChannel(channel)` after `pipeline.close()`: the one-shot
  exchange's COMPLETION closes the accepted socket deterministically (the
  kernel orders the FIN after the flushed response data — the E2E
  truncation test asserts the full 60-record answer survives this earlier
  close). The `onDisconnect`/`onError` close remains as the backstop for
  connections whose exchange never completed (client vanished mid-exchange).
  No more stall-window backlog of in-closing connections.
- **`DnsOneShotTcpConnectRaceTest`** — `EXCHANGES` 3000 → 500 (pin strength
  preserved per the class javadoc; the loop is the heaviest churn workload
  in its CI part and its count is a machine-load parameter).
- **`.github/workflows/ci.yml`** (ubuntu part job — GLOBAL, see the top
  `doc/REQUIREMENTS.md` entry): the coverage regime runs ONE WORKER DOWN
  (JaCoCo per-worker overhead on top of the D-53 1 g cap).

### Verification
- `:lego-flow-dns:test` clean local run — 521 tests, 0 failures (test count
  unchanged — the 500-exchange loop is the same single test).
- `:lego-flow-dns:test` under the CI regime (`CI` env + 1 g + JaCoCo) —
  green (519: the 2 transport-eval tests are CI-excluded).
- Concurrent 5-suite load (dns + service + ftp + upnp + postgresql, 4
  workers, 1 g + JaCoCo) — all green (dns 519/0, service 489/0, ftp
  546/0, upnp 549/0, postgresql 333/0).
- The E2E `serviceServerHandlesTcpFallbackOnTruncation` (the
  onConnect-completion close path: client receives the complete 60-record
  answer while the server closes the socket at exchange completion) is
  green in all three runs above.

**Open**: the 302 MB hprof of this run (artifact 17312153853) would confirm
the object histogram of the heap-full worker; the log-level evidence above
(the machine-wide crisis, both OOM runs coverage runs, the dns worker as
last victim) is the basis for the fixes. The upnp E2E failure of the same
run (the 90 s discovery latch starved mid-crisis, "fetch ran but the device
never registered") is a separate module's failure inside the same machine
crisis — tracked under iot/upnp, not part of this entry.

README Tests badge: unchanged (521).

---

## 2026-12-20: Contested-port test — a freed ephemeral port is a re-allocation target; the same-port retry is removed (CI run 136735245049)

### Background
CI run 136735245049's single failure: part c `:lego-flow-dns:test`,
`DnsServerRobustnessTest.startFailsOnContestedPortThenRetriesAfterRollback` —
`java.net.BindException: Address already in use` in the RETRY `start()`
(stack: `DnsServer.start(DnsServer.java:134)` via `java.net.ServerSocket.bind`
— the **TCP half** of the bind pair, called from the test line after the
blocker released the port). Classification (Flake-Fix Discipline):
environmental coupling in the TEST, demonstrated in the log + code path:
the test held `UDP:port` with a blocker channel, let the first `start()`
fail all 5 attempts against it, closed the blocker, and required the same
instance to start on the SAME numeric port. TCP and UDP are separate port
namespaces — a concurrent port-0 bind (a sibling test in another part-c
module JVM on the same runner, or any listener) could hold `TCP:port`
WITHOUT conflicting with the UDP blocker, so the retry's UDP bind succeeded
while its TCP bind hit the foreign holder. The D-31 5-attempt retry cannot
win against a holder that keeps the port for its own test's duration — no
backoff amount helps (a budget ladder would be symptom-patching).

### Changes
- **`DnsServerRobustnessTest.startFailsOnContestedPortThenRetriesAfterRollback`** —
  the port-identity coupling is removed; the D-31 contracts it pins are kept:
  (1) contested port → `start()` throws `IOException` (unchanged); (2) the
  ROLLBACK is pinned deterministically — a SECOND `start()` while the blocker
  still holds the port must re-enter the retry loop (`IOException`), never
  `IllegalStateException("Server already running")` (a missing
  `running.set(false)` in `failStart` would be caught by
  `isNotInstanceOf(IllegalStateException.class)`); (3) the positive start
  after the contention is gone rides a FRESH kernel-assigned port-0 instance
  — no assumption that the freed numeric port stays available.
- Sweep: this was the ONLY instance of the captured-port-release-rebind
  pattern in the repo (14 candidate files audited — all others either keep
  the holder alive for the test or connect clients to live servers).

### Verification
- Mutation arm: `running.set(false)` removed from `failStart` → the test is
  RED at the rollback assertion; restored → green. The pin has teeth.
- `:lego-flow-dns:test` full suite 3× green; `:lego-flow-dns:test`
  `:lego-flow-ftp:test` in `--parallel` (same-host concurrent port
  allocation — the CI part-c regime) green.

README Tests badge: unchanged (521).

## 2026-12-23: Truncated UDP response — TC recovery from the intact header (the documented TCP fallback could never fire against a real nameserver)

### Background
The client's documented TC→TCP fallback (RFC 1035 §4.2.2) was verified
only against lego's own server, which answers TC with a CLEAN zero-record
response — decodable as a whole message. A real nameserver (bind9 9.20,
the interop reference) truncates the datagram at 512 bytes MID-RECORD:
the tail is undecodable, and the client's decode-and-drop path in
`UdpTransport.send` / `DnsClientService.onDatagram` discarded it, so the
query timed out instead of falling back. The fallback existed in code but
was dead against the wire — the assumption-based-verification shape the
interops-ext effort is eliminating.

### Changes
- **`DnsCodec.decodeHeader(byte[])`** — decodes the intact 12-byte header
  of a (possibly truncated) message; the truncation signal (TC) is
  recoverable from the datagram even when the whole message is not.
  `decode` shares the same `readHeader` path.
- **`UdpTransport.send`** — on a decode failure, recovers the header; a
  matching-ID TC=1 datagram is returned as a header-only message so
  `DnsClient`'s `isTruncated()` fires the TCP fallback; any other
  undecodable datagram is still dropped (stray-datagram discipline kept).
- **`DnsClientService.onDatagram`** — the same recovery on the service
  branch; the header-only message completes the in-flight future, whose
  `isTruncated()` check routes to the TCP fallback.
- **`DnsClientTruncatedResponseFallbackTest`** (new) — two pins with the
  RAW bind9 shape, self-hosted on loopback (UDP responder answers with
  the 512-byte mid-record-truncated datagram, TCP responder on the same
  port answers in full): the transport returns a header-only TC message,
  and the full client chain ends with the complete 4×255-byte TXT answer
  over TCP. The bounded `accept` (15 s) pins the failure mode found while
  writing this test: a wrong TC bit in the fabricated datagram parked
  the whole worker 47 min on an unbounded `accept` that the `@Timeout`
  watcher cannot interrupt.
- **`DnsCodecTest.testDecodeHeaderRecoversTruncatedResponse`** — codec
  pin: whole-decode throws, header recovery returns id/qr/TC/counts.
- **`DnsClientServiceEndToEndTest.serviceClientFallsBackToTcpOnWireTruncatedResponse`**
  — the same bind9 shape driven through the SERVICE framework
  (manager-driven UDP channel, per-fallback pipeline TCP): pins the
  `DnsClientService.onDatagram` recovery, the sibling of the socket-branch
  pin — the class's pre-existing truncation test runs against lego's own
  server (clean decodable TC shape) and could never exercise it.
- `doc/specs/` (new) — local copies of the 14 implemented specs with
  source URLs + the frozen verified wire facts (truncation contract,
  TCP framing, CNAME chasing, NXDOMAIN/NODATA authority sections, EDNS0).

### Verification
- `:lego-flow-dns:test` 525/525 (55 classes; badge 521 → 525).
- Live against bind9 9.20 (debian:trixie, `docker-compose.infra.yml`
  `dns`, authoritative-only fixture zone on non-standard port 51053):
  `DnsInteropTest` 14/14 — exact record values (A/AAAA/CNAME+chase/MX/TXT/
  SOA/NS/SRV/PTR over a conventional /24 in-addr.arpa zone), NXDOMAIN and
  NODATA with the zone SOA parsed from the authority section, the
  TCP-framed round trip, the TC→TCP fallback (a 1069-byte answer that
  cannot fit in a 512-byte UDP datagram without EDNS — pass IS the
  fallback), and EDNS0 OPT (same answer whole over UDP with a 4096
  buffer). interop-infra group: 28/28 (result XML verified per class).
- Reverse-zone fixture note: the first version of the fixture used a
  zone whose origin WAS the IP name, where a relative owner `1` dot-joins
  to `1.1.2.0.192.in-addr.arpa` (discovered live: the PTR was served at
  the wrong name); the conventional /24 zone (`2.0.192.in-addr.arpa`)
  makes `1 IN PTR` the correct name and exercises real relative-owner
  semantics.

README Tests badge: 521 → 525.

## 2026-12-24: DNSSEC test key-encoding flake (CI 139166789010) — the helpers assumed a fixed-width `BigInteger` encoding

- **Found in CI run 139166789010** (normal test run, part c): `DnssecValidatorEdgeTest.ecdsaSignatureWrongLengthThrows` failed with `ArrayIndexOutOfBoundsException: arraycopy: source index -1 out of bounds for byte[31]` — in the test's OWN `ecDnskeyBytes` helper, never reaching the validator. The tests were flaky BY CONSTRUCTION: `BigInteger.toByteArray()` is a minimum-length big-endian two's-complement form, and a random P-256 coordinate (a 256-bit value) encodes as 33 bytes when its high bit is set (probability 1/2 — a sign byte is prepended), 32 bytes otherwise, and as 31 bytes with probability ~1/512 (values in [2^240, 2^247) — unsigned 31 bytes with a high byte ≤ 0x7F, no sign byte; below 2^240, even shorter). The helper's `arraycopy(x, x.length - 32, ...)` assumed "32 or 33 bytes" and broke on the 31-byte shape. `DnssecValidatorCryptoTest` carried the IDENTICAL latent helper (this run only tripped the Edge test — ~1/512 per coordinate, ~1/256 per test).
- **Fix** — new package-private `DnssecTestKeys.fixed32(BigInteger)`: right-aligns any encoding ≤ 33 bytes into the fixed 32-byte RFC 6605 field (a P-256 coordinate is < 2^256, so its encoding never exceeds 33 bytes — anything longer is a wrong key and throws, per the do-not-hide-issues convention). Both test classes delegate to `DnssecTestKeys.ecDnskeyBytes(pair)`. The same right-aligned shape the file's OWN `derToRs` helper already used for r/s — the coordinate helpers simply had not followed their sibling.
- **Pin (D-55 shape)** — `DnssecTestKeysTest` deterministically pins all three encoding shapes through the real helper (33 bytes: 2^255; 32 bytes: 2^254; 31 bytes: 2^246 — NOT 2^247: its unsigned high byte 0x80 exceeds 0x7F, so `toByteArray` prepends a sign byte and it is a 32-byte encoding; the pin's first version used 2^247 and caught exactly that on its first run).
- **Verification** — `:lego-flow-dns:test` 528/528 green (fresh per-class XML; the dnssec package re-run after the pin was added). Test count 525 → 528; README badge updated.

## 2026-12-25: Docs audit — AGENTS.md run-ID + date removal

- `AGENTS.md` — removed the two CI run-ID citations (136453263455: the one-shot-loop OOM that motivated the deterministic per-connection close; 136735245049: the contested-port test redesign) and the "2026-12-19" date on the REQUIREMENTS pointer: the invariants (budgeted one-shot state + completion close, contested-port test shape, eval deadline as hang detector) are unchanged, and the case history stays in this doc/REQUIREMENTS.md.

## 2026-12-30: Source-comment audit (task #46) — the legacy top-level/`codec`/`channel` set is marked as legacy; the `service` package documented

The top-level `DnsMessage` model + `codec/DnsCodec` (no name compression,
limited record subset) + `channel/DnsChannelHandler` (an echo handler) are
used ONLY by the buffer-pooling benchmark — the production wire path is
`protocol.DnsCodec` (interop-verified against bind9). Both legacy classes now
carry the explicit legacy javadoc naming the production path; the "Simplified
parsing — real implementation would need full DNS parsing" comment is
replaced. AGENTS.md gains the legacy-set row AND the previously-undocumented
`service` package row (`DnsService` DP/DF adapter — the A/B comparison
benchmark runs it). No behavior change.

## 2026-12-30: Task #28 (follow-up) — README demo names converted to source-file links

the dns README's demo list now links each demo to its source file in the demos module (the category-parent README tables from the documentation-arc commit carry the same link format; the count/rot surface is zero — no test counts, no demo-count prose).

## 2026-12-30: doc/specs pin — doc/specs navigation links added (task #48)

doc/specs is pre-existing (the project's canonical spec-pin set, RFC 1034/1035/2181/2782/3403/3596/4033-4035/5155/6698/6891/7858/8484); the README.md Documentation section + doc/COMPLIANCE.md now reference doc/specs (project-wide doc/specs rule, root AGENTS.md).
