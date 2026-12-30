# network / dns — Module-Specific Notes

> **Project-wide conventions**: See [root AGENTS.md](../../AGENTS.md) for requirements documentation, architecture practices, git commit rules, coding conventions, testing practices, JDK 25 features, and dual API design.
>
> This file only covers module-specific details not covered by the root guide.

## Module Purpose

The `dns` module implements the Domain Name System protocol (RFC 1034/1035) with extensions for DNSSEC (RFC 4033-4035), DNS-over-HTTPS (RFC 8484), and DNS-over-TLS (RFC 7858). It provides a complete DNS stack: wire-format codec, authoritative server, recursive and stub resolvers, a high-level lookup client, and four transport implementations (UDP, TCP, DoH, DoT).

## Key Interfaces

- `DnsCodec` — binary codec for DNS messages: encode/decode with name compression (0xC0 pointers)
- `DnsMessage` — immutable message with header, questions, answer/authority/additional sections; builder pattern
- `DnsServer` — UDP+TCP server using virtual threads, delegates to `DnsHandler`
- `DnsHandler` — functional interface for query handling
- `AuthoritativeZone` — zone with SOA, record storage indexed by name+type, wildcard lookup, CNAME chasing
- `ZoneFile` — BIND-format zone file parser ($ORIGIN, $TTL, multi-line parentheses)
- `DnsClient` — UDP-first client with TCP fallback on truncation; sync + async
- `DnsClientService` — DP/DF/service branch client: manager-driven bound UDP channel + TC→TCP fallback over `PipelineByteTransport`; the one-shot TCP exchange retries up to 3 attempts on any pre-response failure (idempotent DNS read — a bare EOF, a truncation, or a read/connect timeout produced nothing to re-deliver)
- `DnsServerService` — DP/DF/service branch server: manager-driven bound UDP + accept path, per-connection `PipelineByteTransport` into the shared `DnsServer` core; the one-shot TCP read/flush budget rides the 90 s scale (it must outlast the client's legitimate write-delivery worst case — the D-38 client-outlasts-server rule)
- `DnsLookup` — high-level convenience: resolveA, resolveAAAA, lookupMx, lookupSrv, lookupTxt, reverseLookup
- `DnsResolver` — resolver interface with `StubResolver` (forwarding+caching) and `RecursiveResolver` (iterative from root hints)
- `DnsCache` — TTL-based cache with ConcurrentHashMap, automatic expiry, TTL adjustment on read
- `RData` — sealed interface for typed RDATA; 19 permitted subtypes via pattern matching
- `DnssecValidator` — RRSIG verification (RSA-SHA256, ECDSA-P256-SHA256) and DS digest validation

## Package Breakdown

| Package | Purpose |
|---------|---------|
| `protocol` | Wire format: `DnsMessage`, `DnsHeader` (12-byte record), `DnsName` (case-insensitive, compression-aware), `DnsRecord`, `DnsQuestion`, `DnsCodec` (encode/decode with name compression), `RecordType` (19 types), `RecordClass`, `OpCode`, `ResponseCode`, `DnsFormatException` |
| `rdata` | Typed RDATA: `RData` sealed interface + `ARecord`, `AaaaRecord`, `NsRecord`, `CnameRecord`, `PtrRecord`, `MxRecord`, `SoaRecord`, `TxtRecord`, `SrvRecord`, `NaptrRecord`, `CaaRecord`, `OptRecord` (EDNS0), `DnskeyRecord`, `RrsigRecord`, `DsRecord`, `NsecRecord`, `Nsec3Record`, `Nsec3ParamRecord`, `RawRData` |
| `rdata.dnssec` | DNSSEC utilities: `DnssecValidator` (RRSIG + DS verification), `TypeBitMaps` (NSEC/NSEC3 bitmap encode/decode) |
| `server` | DNS server: `DnsServer` (UDP+TCP dual transport, virtual threads), `DnsServerService`/`DnsServerServiceHandler` (DP/DF/service branch), `DnsHandler` (functional query handler), `AuthoritativeZone` (zone storage, lookup, wildcard, CNAME, NXDOMAIN), `ZoneFile` (BIND zone parser) |
| `resolver` | Resolvers: `DnsResolver` interface, `StubResolver` (forwarding with caching), `RecursiveResolver` (iterative from root hints, referral following), `DnsCache` (TTL-based, thread-safe) |
| `client` | Client: `DnsClient` (UDP-first with TCP fallback, sync+async), `DnsClientService` (DP/DF/service branch), `DnsLookup` (high-level A/AAAA/MX/SRV/TXT/PTR convenience) |
| `transport` | Transport layers: `UdpTransport` (RFC 1035), `TcpTransport` (2-byte length prefix), `DohTransport` (RFC 8484, POST+GET), `DotTransport` (RFC 7858, TLS on port 853) |
| `service` | DP/DF adapter: `DnsService` (own-channel client/server mode, query/response callbacks — the A/B comparison benchmark runs it) + `DnsChannelHandler` |
| (top level) / `codec` / `channel` | Legacy message-level API (`DnsMessage`, limited `DnsCodec` without name compression, echo `DnsChannelHandler`) — benchmark surface only; NOT the production wire path (`protocol.DnsCodec`) |

Demo applications (`DnsServerDemo`, `ZoneManagementDemo`, `DemoDnsAll`) live in the top-level `demos` module (`ssg.legoflow.network.dns.demo`), not in this module.

## DNS-Specific Coding Conventions

### Record Types (19 supported)
- Standard (RFC 1035): A(1), NS(2), CNAME(5), SOA(6), PTR(12), MX(15), TXT(16)
- Extended: AAAA(28), SRV(33), NAPTR(35), OPT(41), CAA(257), ANY(255)
- DNSSEC (RFC 4034/5155): DS(43), RRSIG(46), NSEC(47), DNSKEY(48), NSEC3(50), NSEC3PARAM(51)

### RDATA Sealed Hierarchy
All RDATA types implement the `RData` sealed interface. The codec uses exhaustive `switch` with pattern matching — no default branch needed. Adding a new record type requires:
1. Create a record class implementing `RData`
2. Add it to the `permits` clause in `RData`
3. Add encode/decode cases in `DnsCodec`
4. Add the value to `RecordType` enum

### Message Wire Format
- Header is always 12 bytes: ID(2) + Flags(2) + QDCOUNT(2) + ANCOUNT(2) + NSCOUNT(2) + ARCOUNT(2)
- Names use label-length encoding with optional 0xC0 compression pointers
- Multi-byte integers are big-endian
- UDP limit is 512 bytes (without EDNS0); TCP uses 2-byte length prefix

### Transport Strategy
- `DnsClient` tries UDP first, falls back to TCP if response has TC (truncation) flag
- `DohTransport` supports both POST (binary body) and GET (base64url query param)
- `DotTransport` uses TLS over port 853 with same 2-byte length prefix as TCP
- **Both branches, one core** — socket branch (`DnsClient`+`DnsServer`) and
  service branch (`DnsClientService`+`DnsServerService`) answer from the
  same `DnsServer` core; keep-both decision with measurements in
  `doc/plans/enforce_dpdf/WIP.md` (D-14). Never re-introduce a
  protocol-core fork per branch — only the byte source/sink may differ.
- **Bounded UDP round trip** — `UdpTransport` is non-blocking with a
  `Selector.select(remaining)` receive loop bounded by a deadline; do not
  "simplify" it to a blocking `receive` + `SO_TIMEOUT` — on JDK 25 /
  Darwin 25.6 blocking-mode UDP receive ignores `SO_TIMEOUT` (WIP.md D-13a).
- **Family-matched UDP channels** — client UDP channels open with the
  protocol family of the resolved target (`UdpTransport`, `DnsClientService`,
  legacy `DnsService`). A dual-stack wildcard socket carrying single-stack
  loopback traffic loses response datagrams on that platform (WIP.md D-13b).
- **Truncated datagrams are recovered from the header, never dropped** —
  bind9 truncates a >512-byte UDP response MID-RECORD (RFC 1035 §4.2.2):
  the tail is undecodable as a whole message, but the 12-byte header is
  intact and carries TC. Both client branches recover it
  (`DnsCodec.decodeHeader` in `UdpTransport.send` and
  `DnsClientService.onDatagram`) and deliver a header-only message so the
  TCP fallback fires. Dropping the datagram instead makes the query time
  out — the pre-bind9-interop shape, which only ever saw lego's own
  server's clean zero-record TC response (decodable, so the bug stayed
  hidden behind round-trip tests). Pinned by
  `DnsClientTruncatedResponseFallbackTest` (raw bind9 shape) and live by
  `DnsInteropTest.testTruncatedUdpResponseFallsBackToTcp`.
- **One-shot TCP rides the 90 s scale + bounded retries**: a
  whole-machine stall can starve the client's query write past the server
  read deadline (a bare EOF mid-exchange), and a queued response can be
  discarded by the flush-before-close. The service-branch server's
  per-connection read/flush budget is 90 s (D-38/D-39, the db/mail
  precedent — a client-side detector must outlast the server's legitimate
  per-exchange worst case, here the client's write delivery), and the
  client retries the one-shot exchange up to 3 attempts — a DNS query is a
  pure read, and an exchange that failed before a full response consumed
  nothing the server could double-answer.
- **One-shot per-connection state is budgeted**: the per-connection ring
  starts at 4 KB on BOTH sides (`DnsServerServiceHandler.TCP_RING_INITIAL`,
  `DnsClientService.TCP_FALLBACK_RING_INITIAL` — a ~60 B query, the ring
  grows on demand for a large response), and the server handler closes the
  accepted socket deterministically at exchange COMPLETION (the
  `onConnect` finally, after the flush — the kernel orders the FIN after
  the response data; `onDisconnect`/`onError` keep the backstop close) —
  waiting for the client's FIN + the manager's EOF dispatch held each
  connection's state open for the whole stall window, and that backlog is
  what killed the 1 g CI worker on the one-shot loop;
  the one-shot server owns that socket's lifecycle. The
  `DnsOneShotTcpConnectRaceTest` loop count (500 exchanges) is a
  machine-load parameter sized to the D-16 pin's demonstrated strength
  (~1 %/exchange pre-fix failure rate), never to machine load — if the
  loop's churn matters in a CI failure, resize the count first
  (`doc/REQUIREMENTS.md`).

### Zone Handling
- `AuthoritativeZone` stores records in `ConcurrentHashMap<DnsName, Map<RecordType, List<DnsRecord>>>`
- Lookup order: exact match -> wildcard match (*.parent) -> CNAME check -> NXDOMAIN
- `ZoneFile` parser handles $ORIGIN, $TTL directives, multi-line SOA with parentheses, and @ shorthand

### DNSSEC Validation
- `DnssecValidator.verify()` checks RRSIG temporal validity, key tag, algorithm match, then cryptographic signature
- Supports algorithm 8 (RSA/SHA-256) and 13 (ECDSA-P256-SHA256)
- `DnssecValidator.verifyDs()` validates DS digests (SHA-1 type 1, SHA-256 type 2)
- ECDSA signatures are converted from raw r||s format to DER for JCA verification

## Testing Practices

- Unit tests for domain name parsing: case insensitivity, subdomain checks, wildcard matching, wire length, edge cases (root, long labels, empty labels)
- Unit tests for record type enum: value round-trip, unknown type handling
- All tests use JUnit 5 with AssertJ
- Parameterized tests for round-trip parsing and enum coverage
- **Bounded DNS round-trips** — `UdpTransport.send` receives in a loop
  until the query deadline (selector-driven, non-blocking — see Transport
  Strategy) and matches the response by transaction ID (RFC 1035 §4.1); a
  load-delayed datagram must not cost the whole budget in one blocked
  receive, and a stray datagram is never accepted as the answer.
  `DnsServer` answers SERVFAIL instead of going silent when query handling
  fails.
- **`DnsServer.start()` bind-pair retry (D-31)** — the UDP bind allocates
  an ephemeral port, then the TCP bind to that port is not atomic: under
  parallel load another socket can take the port in the gap. `start()`
  retries the whole pair up to 5 times with a fresh kernel-assigned port
  and a growing backoff between attempts (100/250/500/1000 ms — `bindBackoff`;
  the contention window outlives an immediate re-bind, so the backoff must
  beat it), and the service branch's `DnsServerService.doConnect()` retry
  loop carries the same schedule (the method is package-shared); the
  vthreads start only after BOTH binds succeeded, and a final failure rolls
  back the state (running flag + executor) so `start()` can be retried.
  The contested-port TEST must never assume a freed port stays available:
  a released ephemeral port is a re-allocation target for any concurrent
  port-0 bind (TCP and UDP are separate namespaces — a sibling listener can
  hold the numeric port while the test's UDP blocker held it), and no retry
  backoff outwaits a holder that keeps the port
  — pin the rollback with a second CONTESTED start, and the positive start
  on a fresh port-0 instance (mechanism + the redesign in this module's
  `doc/REQUIREMENTS.md`).
- **Eval deadline is a hang detector** — `TransportEvaluationTest`'s
  per-query `QUERY_DEADLINE` is 60 s, not a rate limit: whole-JVM stalls
  under loaded CI runners can exceed 30 s, while the class-level
  `@Timeout(300)` still catches a genuinely hung exchange. Never "tighten"
  it back toward the round-trip latency.
- **A/B transport evaluation** — `TransportEvaluationTest` (tag
  `transport-eval`) runs the identical workload through both branches and
  emits greppable `EVAL dns <branch> <metric> <value> <unit>` lines; it
  asserts correctness + sanity only, never an A/B ordering — the numbers in
  `doc/plans/enforce_dpdf/WIP.md` are the decision evidence.
- **D-41 contract suites** — the wire-contract pins, all against
  self-started loopback servers or hand-rolled spec data:
  `DnsCodecWireRoundTripTest` (DNSKEY/RRSIG/DS/NSEC/NSEC3/NSEC3PARAM/
  CAA/NAPTR/OPT/ANY round-trips, canonical lowercase encoding, pointer +
  truncation guards), `DnssecValidatorCryptoTest` (verification
  against signatures the test HAND-ROLLS per RFC 4035 §6.2, independent
  of the validator's construction), `DnssecValidatorEdgeTest`,
  `RecursiveResolverWireTest`, `DnsLookupE2ETest`,
  `ZoneFileParseContentTest` (parsed zone content; well-formed SOA
  lines must be accepted), `AuthoritativeZoneEdgeTest`,
  `RDataEqualityTest`, `DnsServerRobustnessTest` (contested-port
  rollback, SERVFAIL paths, TC→TCP fallback), `UdpTransportStrayDatagramTest`.
