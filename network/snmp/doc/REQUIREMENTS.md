# SNMP Module -- Requirements

## Timeline Overview

- **Module Added**: June 2026
- **Tests**: 113
- **Dependencies**: blocks (DP/DF), service (lifecycle), network-common (BER/ASN.1 codec)
- **Standards**: SNMPv3 (RFC 3411-3418)

---

## Requirements

### BER Codec (SnmpCodec)
1. Encode and decode SNMPv3 message wrapper: version, header data (msgID, msgMaxSize, msgFlags, msgSecurityModel), security parameters, scoped PDU
2. Encode and decode all 7 PDU types as context-specific implicit constructed BER tags
3. Encode and decode VarBindList as SEQUENCE of SEQUENCE(OID, value) pairs
4. Encode and decode all 12 SMIv2 value types: Integer32, Counter32, Counter64, Gauge32, TimeTicks, OctetString, OID, IpAddress, Opaque, Null, NoSuchObject, NoSuchInstance, EndOfMibView
5. Encode and decode USM security parameters: engineID, engineBoots, engineTime, userName, authParams, privParams
6. Application-tagged values (Counter32, Gauge32, TimeTicks, IpAddress, Opaque, Counter64) encoded as context-specific primitive tags with tag numbers 0-6
7. Exception values (NoSuchObject, NoSuchInstance, EndOfMibView) distinguished by empty payload at context-specific tags 0-2
8. Validate packet structure and reject malformed data with SnmpCodecException
9. Stateless codec -- all static methods, thread-safe

### SMIv2 Data Types (SnmpValue)
1. Integer32: 32-bit signed integer
2. Counter32: 32-bit unsigned counter (0 to 2^32-1), wraps
3. Counter64: 64-bit unsigned counter
4. Gauge32: 32-bit unsigned gauge (0 to 2^32-1), latches
5. TimeTicks: hundredths of a second since epoch (unsigned 32-bit)
6. OctetString: arbitrary byte array with UTF-8 convenience methods
7. Oid: ASN.1 OBJECT IDENTIFIER value
8. IpAddress: exactly 4 bytes (IPv4)
9. Opaque: arbitrary ASN.1 encoded data
10. Null: for GET request variable bindings
11. NoSuchObject, NoSuchInstance, EndOfMibView: exception values in responses
12. Sealed interface hierarchy for exhaustive pattern matching
13. Defensive copies for all byte array fields
14. Validation on construction (range checks for Counter32, Gauge32, TimeTicks; length check for IpAddress)

### Well-Known OIDs (SnmpOids)
1. MIB-2 root hierarchy: INTERNET, MGMT, MIB_2, ENTERPRISES
2. System group: SYS_DESCR, SYS_OBJECT_ID, SYS_UP_TIME, SYS_CONTACT, SYS_NAME, SYS_LOCATION, SYS_SERVICES
3. Interface group: INTERFACES, IF_NUMBER
4. Trap OIDs: SNMP_TRAP_OID, COLD_START, WARM_START, LINK_DOWN, LINK_UP, AUTH_FAILURE
5. USM statistics: USM_STATS and 6 counter OIDs

### Security Level (SecurityLevel)
1. NO_AUTH_NO_PRIV (0x00): no authentication, no privacy
2. AUTH_NO_PRIV (0x01): authentication only
3. AUTH_PRIV (0x03): authentication and privacy
4. Reject invalid combination 0x02 (privacy without authentication)
5. Derive from and convert to msgFlags bits 0-1

### USM Security Engine (UsmEngine)
1. Engine ID management with defensive copying
2. Engine boots counter and engine time tracking
3. User table with concurrent add/get/remove operations
4. HMAC-MD5-96 authentication: compute and verify 12-byte truncated HMAC-MD5 digest
5. HMAC-SHA-96 authentication: compute and verify 12-byte truncated HMAC-SHA-1 digest
6. DES-CBC encryption: 8-byte DES key from first half of privKey, pre-IV from second half, IV = pre-IV XOR salt, pad to 8-byte boundary
7. AES-128-CFB encryption: 16-byte AES key, IV = boots(4) + time(4) + salt(8), no padding
8. Monotonic salt counter for encryption IV uniqueness
9. Thread-safe via ConcurrentHashMap and AtomicInteger

### USM Key Derivation (UsmKeyUtils)
1. Password-to-key (RFC 3414 A.2.1): cyclic expansion of password to 1 MB, then hash
2. Key localization (RFC 3414 A.2.2): Hash(masterKey + engineID + masterKey)
3. Combined deriveLocalizedKey convenience method
4. Privacy key derivation with truncation to cipher key length
5. Stateless, thread-safe

### VACM Access Control (VacmAccessControl)
1. Security-to-group table: map (securityModel, securityName) to groupName
2. Access table: map (groupName, contextPrefix, securityModel, securityLevel) to read/write/notify view names
3. View tree family table: OID subtree entries with inclusion/exclusion and bit masks
4. isInView: check OID against named view with subtree mask matching
5. isAccessAllowed: end-to-end check combining all three tables
6. Context prefix matching with empty-prefix fallback
7. Thread-safe via ConcurrentHashMap and CopyOnWriteArrayList

### MIB Tree (MibTree)
1. Sorted in-memory OID-value store using ConcurrentSkipListMap
2. Exact get by OID
3. Lexicographic getNext (higherEntry) for GETNEXT operations
4. getCeiling (ceilingEntry) for inclusive lookups
5. Subtree queries via tailMap with prefix match
6. Put (create/update), remove, contains, size, isEmpty, clear
7. Unmodifiable entries() view
8. Lock-free concurrent access

### Agent (SnmpAgent)
1. UDP DatagramSocket listener on configurable port (default 161)
2. Virtual thread accept loop and per-request handler threads
3. Process GetRequest: lookup each OID in MibTree, return NoSuchObject for missing
4. Process GetNextRequest: lexicographic next for each OID, return EndOfMibView at end
5. Process GetBulkRequest: non-repeaters (like GETNEXT) then repeater loop up to maxRepetitions
6. Process SetRequest: two-phase validate-then-apply, reject Null values as notWritable
7. Process InformRequest: acknowledge with matching Response
8. Send TrapV2: build trap PDU with sysUpTime.0 and snmpTrapOID.0, send via UDP
9. Send InformRequest: build inform PDU with reportable flag
10. AutoCloseable with socket cleanup

### Manager (SnmpManager)
1. UDP DatagramSocket client targeting configurable host:port
2. GET, GETNEXT, GETBULK, SET, INFORM operations
3. Retransmission with configurable timeout (default 5000 ms) and retries (default 2)
4. Atomic request ID and message ID counters
5. USM user and security level configuration
6. Remote engine ID/boots/time tracking (for engine discovery)
7. Trap/inform listener on virtual thread with Consumer callback
8. AutoCloseable with socket and listener cleanup

## 2026-12-07: enforce_dpdf Phase 6 — service branch built, A/B evaluation, decision D-22 (keep both)

### Context
The pre-phase "service branch" was one agent-side stub:
`SnmpAgentService.doConnect` started the socket `SnmpAgent` on port 0 with a
fake trap callback, and no client service existed (manager socket-only).
The service-module UDP infrastructure was already in place
(`UdpDataChannel`, `DatagramHandler` D-9 dispatch, DNS service branch as
the working template, D-14), so the phase extracted the protocol core,
built both service classes, and measured the branches against each other.

### Change
- **Extraction** — `SnmpRequestProcessor` (transport-agnostic agent core:
  `processRequest` switch over the sealed `SnmpPdu`, two-phase SET,
  GetBulk walk, envelope-echoing `buildResponse`, `buildTrapV2`/
  `buildInform`, LongAdder stats) and `SnmpMessageExchange` (static
  `buildRequest` + `decodeResponse` validation) are the shared cores; the
  socket `SnmpAgent`/`SnmpManager` now delegate to them — public API
  unchanged.
- **Service branch (real, not stubs)** — `SnmpAgentService` (owner-bound
  `UdpDataChannel`; `SnmpAgentChannelHandler` answers each datagram on the
  processing pool with per-datagram error isolation, parity with the socket
  branch) and `SnmpManagerService` (family-matched wildcard-ephemeral
  `UdpDataChannel` — D-13b; in-flight map msgId → future; stray datagrams
  never accepted; `timeoutMs`/`retries` budget; trap listener on the
  auxiliary channel slot with channel-identity routing and auxiliary-before
  primary teardown; `community` kept as a documented no-op parity option —
  vestigial in the socket factory too). Capability parity: USM
  user/security-level/remote-engine state, bounded failure
  (`IOException` after the retry budget, no unbounded wait).
- **L2 layer** — `SnmpRequestProcessorTest` (14 tests) covers the
  transport-agnostic core including the byte-level loop both branches run
  (request bytes → decode → process → wrap → encode → decode). A D-5
  four-queue in-memory pair was deliberately skipped: the service-branch
  datapath is the manager-driven `UdpDataChannel` (covered by the L3 E2E
  rig), and a queue pair nothing consumes would repeat the pre-Phase-5
  `InMemoryLdapTransport` mistake.
- **Decision D-22: keep both** — the socket branch sustained >10% better in
  BOTH directions, in every run of every metric (2026-12-07, loopback, 5
  runs of 400 exchanges, identical peer per direction): manager A/B socket
  15138.61 vs service 6843.18 exchanges/s (≈2.2×, run ranges
  non-overlapping; p50 0.06–0.07 vs 0.11–0.27 ms; p99 0.12–0.16 vs
  0.19–0.73 ms); agent A/B socket 20529.10 vs service 14046.32 (≈1.5×;
  p50 0.04–0.05 vs 0.06–0.08 ms; p99 0.07–0.12 vs 0.11–0.18 ms); resource
  deltas ≈ 0. Cross-run stable across three full runs the same day
  (ratios 1.2–2.3×). Why: synchronous UDP request/response — zero thread
  hops on the socket branch vs selector → processing-pool fireDatagram →
  parked-caller wake per exchange on the service branch, plus a longer
  JIT-warm path. Same shape as D-14 (dns). The service branch is the
  unified default; the socket branch is the measured high-rate
  alternative. The eval harness is KEPT in the suite as
  `TransportEvaluationTest` (tag `transport-eval`) per the D-20
  keep-both precedent — rerunnable evidence.

### Verification
- 325/325 green (27 test files; was 113 / 23 files pre-phase)
- `SnmpServiceBranchE2ETest` 8/8: full operation surface (GET/GETNEXT/
  GETBULK/SET) over loopback UDP, trap delivery to the auxiliary listener
  channel, agent statistics through the branch, bounded failure on a
  non-responding agent (<5 s, `IOException`, no hang)
- `SnmpRequestProcessorTest` 14/14 incl. envelope echo and the byte-level
  codec loop; `SnmpAgentServiceTest` 8/8, `SnmpManagerServiceTest` 8/8
- Full `./gradlew test` graph + `mvn install -pl '!benchmarks'` verified

See WIP.md Phase 6, D-22, and the snmp measurement table.

---

## 2026-12-08: enforce_dpdf CI fix (WIP.md D-31) — load-tolerant eval exchange timeout

### Context
CI run 129734488109: `TransportEvaluationTest.evalServiceManager`
failed on ubuntu — one exchange exhausted the 3 s timeout under the
full-graph parallel CI load (whole-JVM stalls of >5 s broke budgets
sized for a healthy loopback).

### Change
- `TransportEvaluationTest` — the per-exchange timeout 3 s → 30 s
  (`EXCHANGE_TIMEOUT_MS`, all four manager/agent constructions): a
  budget is a hang detector, not a rate limiter (the measured
  latency is the actual elapsed time; retries=0 unchanged —
  retransmissions would pollute the latency samples); the
  class-level `@Timeout(300)` still catches a genuinely hung
  exchange.

### Verification
- snmp module suite 325/325 green; `TransportEvaluationTest` rerun in
  the D-31 forced-rerun shake-out (0 failures)

See WIP.md D-31.

---

## Document Maintenance

- This document is append-only for commit sections
- Requirements updated with each feature addition

## 2026-12-17: Documentation re-scope (root AGENTS.md "Documentation Scoping")

- `AGENTS.md` — volatile per-commit info removed (test count); the count lives in the `README.md` Tests badge, run history in this document.

## 2026-12-23: SNMP v2c/v3 wire conformance + net-snmp interop (interop-infra)

The SNMP module was declared implemented with loopback round-trip tests, but five
wire-format defects against the specifications (and the net-snmp reference) went
undetected because round-trips in the same codebase cannot catch a shared wrong
assumption. All five were proven against spec text + net-snmp 5.9.4 source + live
captures before fixing (Protocol Fix Discipline evidence gate); each is pinned with
golden vectors from reference bytes so the non-conformance cannot regress silently.

### Changes
- `SnmpCodec.encodePdu` — the PDU is a context-tagged SEQUENCE whose content is the
  DIRECT concatenation of field TLVs (RFC 1901 §3.3); an extra inner SEQUENCE made
  net-snmp silently drop v2c/v3 PDUs. Golden: a 43 B v2c GET byte-identical to a
  captured net-snmp client request, and the 150 B agent reply (decode).
- `SnmpCodec.decodeMessage` — the 3-element v1/v2c message (version, community,
  data) was rejected by a dead guard (`size < 4` before the `size == 3` branch);
  every v2c round trip failed at decode.
- **RFC 3412 §4.3 ScopedPduData CHOICE** — with privacy, the v3 msgData field is the
  bare ciphertext OCTET STRING (the encryptedPDU arm — the whole ScopedPdu
  encrypted); the unencrypted arm is the ScopedPdu SEQUENCE. lego encoded the
  ciphertext inside a ScopedPdu SEQUENCE (net-snmp silently discarded the request)
  and decoded only the SEQUENCE arm (every net-snmp encrypted response failed
  `asSequence`; the service manager's `onDatagram` swallowed the exception and the
  exchange timed out). encodeMessage emits both arms; decodeMessage accepts both.
  Pinned by the 160 B golden encrypted authPriv RESPONSE (decodes to a valid
  Response with the derived keys).
- `UsmEngine` — `AES/CFB` → `AES/CFB128/NoPadding`: RFC 3826's usmAesCfb128Protocol
  (OID 1.3.6.1.6.3.10.1.2.4) is CFB128; JCA's default `AES/CFB` is CFB8 — same
  ciphertext length, different bytes; the cross-decrypt is garbage that net-snmp
  silently discards. Pinned with a NIST-style CFB128 vector.
- `SnmpPdu.Report` (RFC 3416 tag [8]) + codec encode/decode + `SnmpReportException`
  (the six usmStats counter reasons) + `SnmpMessageExchange.decodeSecureResponse`
  report branch — net-snmp answers the RFC 3414 §4 discovery probe (unknown engine
  ID) and security rejections with REPORT PDUs, not Responses. The varbind value is
  Counter32 (per net-snmp `snmpv3_make_report`), not Opaque. Golden vectors for the
  live-captured discovery (usmStatsUnknownEngineIDs) and wrong-digest
  (usmStatsWrongDigests) reports.
- `UsmKeyUtils` — golden pin of the RFC 3414 A.2 derivation (cyclic 1,048,576-byte
  password expansion → SHA-1 master key → SHA-1(master||engineID||master) localized
  key): values computed with an independent implementation and proven live (the
  agent verified a request HMAC signed with the derived auth key; the manager
  verified the agent's response HMAC with the same derivation).
- v2c absent-OID semantics — RFC 1901 §4.1.2: a GET of an unknown object answers
  noError with a noSuchObject VALUE (errorStatus 2 is the v1/SET channel); the
  interop test asserts the v2c shape.

### Verification
- `:lego-flow-snmp:test` 341/341 (golden vectors: v2c request/response, v3 encrypted
  response, both report shapes, CFB128 ciphertext, A.2 keys)
- `SnmpInteropTest` 5/5 live against the net-snmp 5.9.4 agent (v2c 3 + v3 2);
  agent-side proof via usmStats counter deltas and wire captures
- `interop-infra` group per the verification protocol: 14 tests, 0 failures,
  per-class result XML reconciled (WIP.md §8.16)

### Specs
- Local copies with source URLs: `doc/specs/` (RFC 1901, 1902, 1905, 3412, 3414,
  3416, 3417, 3826).

## 2026-12-30: doc/specs pin — spec pin completed (RFC 3411/3413/3415) (task #48)

doc/specs: RFC 3411 (architecture), RFC 3413 (applications), RFC 3415 (VACM) added to the existing v3 framework pins; the RFC 3417 row relabeled to its actual title (Transport Mappings). README.md Documentation section + doc/COMPLIANCE.md now reference doc/specs (project-wide doc/specs rule, root AGENTS.md).
