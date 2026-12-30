# network / snmp — Module-Specific Notes

> **Project-wide conventions**: See [root AGENTS.md](../../AGENTS.md) for requirements documentation, architecture practices, git commit rules, coding conventions, testing practices, JDK 25 features, and dual API design.
>
> This file only covers module-specific details not covered by the root guide.

## Module Purpose

The `snmp` module implements SNMPv3 (Simple Network Management Protocol version 3) per RFC 3411-3418. It provides agent (server) and manager (client) implementations with USM security and VACM access control, built on the shared `network/common` BER/ASN.1 codec, the `service` module for lifecycle management, and `blocks` for data processing primitives.

## Key Interfaces

- `SnmpRequestProcessor` -- transport-agnostic agent core: `processRequest(SnmpPdu)` (GET/GETNEXT/GETBULK/SET/INFORM), `buildResponse` (envelope echo + engineId), `buildTrapV2`/`buildInform`, LongAdder stats -- shared by both transport branches
- `SnmpMessageExchange` -- static manager core: `buildRequest` (scoped PDU + security params) and `decodeResponse` (Response validation) -- shared by both transport branches
- `SnmpAgent` -- agent (server), direct-socket branch: UDP listener, MIB tree, trap/inform sender (delegates to `SnmpRequestProcessor`)
- `SnmpManager` -- manager (client), direct-socket branch: GET/GETNEXT/GETBULK/SET, trap/inform listener, retransmission (builds/decodes via `SnmpMessageExchange`)
- `SnmpAgentService` -- DP/DF/service branch agent: owner-bound `UdpDataChannel`, answers datagrams through the manager's processing pool
- `SnmpManagerService` -- DP/DF/service branch manager: family-matched wildcard-ephemeral `UdpDataChannel`, in-flight map msgId -> future, trap listener on the auxiliary channel slot
- `SnmpCodec` -- stateless BER codec for SNMPv3 messages, PDUs, VarBinds, USM security parameters
- `SnmpPdu` -- sealed interface with 8 PDU types: GetRequest, GetNextRequest, Response, SetRequest, GetBulkRequest, InformRequest, TrapV2, Report
- `SnmpValue` -- sealed interface with 13 SMIv2 value types: Integer32, Counter32, Counter64, Gauge32, TimeTicks, OctetString, Oid, IpAddress, Opaque, Null, NoSuchObject, NoSuchInstance, EndOfMibView
- `MibTree` -- thread-safe in-memory MIB tree using ConcurrentSkipListMap for sorted OID storage
- `UsmEngine` -- USM security engine: HMAC-MD5-96/HMAC-SHA-96 auth, DES-CBC/AES-128-CFB privacy
- `VacmAccessControl` -- view-based access control with security-to-group, access table, view tree family

## Package Breakdown

| Package | Purpose |
|---------|---------|
| `protocol` | Message format: SnmpMessage (v3 wrapper), ScopedPdu, SnmpPdu (8 types), VarBind/VarBindList, SnmpValue (13 types), SnmpCodec (BER), SecurityLevel, UsmSecurityParameters, SnmpOids (well-known OIDs) |
| `security` | USM and VACM: UsmEngine (auth+priv), UsmUser (credentials), UsmKeyUtils (password-to-key, key localization), AuthProtocol (HMAC-MD5-96, HMAC-SHA-96), PrivProtocol (DES-CBC, AES-128-CFB), VacmAccessControl (RFC 3415) |
| `server` | Agent core: SnmpRequestProcessor (transport-agnostic request processing, response/notification building), MibTree (sorted OID-value store with GETNEXT/GETBULK/subtree support), SnmpAgent (direct-socket branch) |
| `server.service` | DP/DF/service branch: SnmpAgentService, SnmpAgentChannelHandler |
| `client` | Manager core: SnmpMessageExchange (request building + response decoding), SnmpManager (direct-socket branch, retransmission with timeout, trap/inform listener) |
| `client.service` | DP/DF/service branch: SnmpManagerService, SnmpManagerServiceHandler |

## SNMP-Specific Coding Conventions

### PDU Types (all 8 SNMPv3 PDU types)
- GetRequest (tag 0), GetNextRequest (tag 1), Response (tag 2), SetRequest (tag 3)
- GetBulkRequest (tag 5), InformRequest (tag 6), TrapV2 (tag 7), Report (tag 8 — RFC 3416; the agent's discovery/security-rejection carrier)
- Sealed interface `SnmpPdu` enables exhaustive pattern matching in `switch` expressions

### SMIv2 Data Types (sealed `SnmpValue`)
- Primitives: Integer32, Counter32, Counter64, Gauge32, TimeTicks
- Strings: OctetString (byte[]), Oid (ObjectIdentifier), IpAddress (4 bytes), Opaque
- Special: Null, NoSuchObject, NoSuchInstance, EndOfMibView

### Security Levels (RFC 3411)
- `NO_AUTH_NO_PRIV` (0x00): no authentication, no encryption
- `AUTH_NO_PRIV` (0x01): HMAC authentication only
- `AUTH_PRIV` (0x03): HMAC authentication + cipher encryption
- Privacy without authentication (0x02) is invalid per spec

### USM Key Derivation (RFC 3414 Section A.2)
- Password-to-key: cyclic 1 MB expansion then hash (MD5 or SHA-1)
- Key localization: Hash(masterKey + engineID + masterKey)
- Privacy key derived same way, truncated to cipher key length

### BER Encoding
- Uses shared `ssg.legoflow.network.common` BER/ASN.1 codec
- Application-tagged values (Counter32, Gauge32, etc.) mapped through context-specific tags
- PDU types encoded as implicit constructed context-specific tags; the PDU is a
  context-tagged SEQUENCE whose content is the DIRECT field TLVs (RFC 1901 §3.3) —
  never an inner SEQUENCE (net-snmp silently drops the wrapped form)
- **v3 msgData is the RFC 3412 ScopedPduData CHOICE** — with privacy the field is
  the bare ciphertext OCTET STRING (the whole ScopedPdu encrypted), without
  privacy the ScopedPdu SEQUENCE; encode and decode must both handle both arms
  (net-snmp silently discards a ciphertext wrapped in a ScopedPdu SEQUENCE, and
  a SEQUENCE-only decoder drops every encrypted response)
- USM privacy IV = authoritative boots(4)||time(4)||salt(8) from the message's own
  USM fields (RFC 3826); AES is CFB128 (usmAesCfb128Protocol) — JCA's default
  `AES/CFB` is CFB8 and produces same-length different bytes
- The REPORT PDU (tag 8, RFC 3416) carries the agent's discovery (RFC 3414 §4)
  and security-rejection evidence; its varbind values are Counter32 in net-snmp

### MIB Tree
- ConcurrentSkipListMap for lock-free sorted OID storage
- Supports exact get, lexicographic getNext (higherEntry), getCeiling, subtree queries
- ObjectIdentifier implements Comparable for natural OID ordering

### Transport Branches (D-22: keep both)
- **One core, two byte paths** -- socket branch (`SnmpAgent` + `SnmpManager`)
  and service branch (`SnmpAgentService` + `SnmpManagerService`) run the same
  `SnmpRequestProcessor` / `SnmpMessageExchange` / `SnmpCodec` logic; only the
  byte source/sink differs. Never re-introduce a protocol-core fork per
  branch.
- **Why both survive** -- synchronous UDP request/response: the socket
  branch has zero thread hops (blocking `receive` with `SO_TIMEOUT` on the
  manager side, per-datagram virtual thread on the agent side) and sustained
  ~2.2x (manager) / ~1.5x (agent) throughput over the service branch in
  every run of every metric (WIP.md D-22 + snmp measurement table). The
  service branch is the unified default (manager-driven lifecycle, bounded
  failure, capability parity); the socket branch is the measured
  high-rate alternative.
- **Bounded service-branch round trip** -- `SnmpManagerService` parks on
  `future.get(timeoutMs)`, woken by the processing-pool `onDatagram`
  dispatch (D-9). Do not "simplify" it to a blocking
  `receiveDatagram()` + `SO_TIMEOUT`: on JDK 25 / Darwin 25.6
  blocking-mode NIO UDP receive ignores `SO_TIMEOUT` (WIP.md D-13a). The
  socket branch's classic `DatagramSocket.setSoTimeout` is unaffected.
- **Family-matched UDP channels** (D-13b) -- `SnmpManagerService` opens
  its `UdpDataChannel` in the family of the resolved target
  (`INET6` for Inet6 targets, else `INET`).
- **Trap listener = auxiliary channel slot** -- `SnmpManagerService`
  registers the trap `UdpDataChannel` with `registerAuxiliaryChannel`;
  `SnmpManagerServiceHandler` routes `onDatagram` by channel identity
  (`service.isTrapChannel(channel)`); teardown unregisters the auxiliary
  BEFORE the primary (the primary unregister removes the shared pipeline
  entry).
- **Stray datagrams are never accepted** -- the service manager completes
  the in-flight future only on a `msgId` match, mirroring the socket
  branch's ID-match discipline; undecodable datagrams are dropped (parity).

## Testing Practices

- Unit tests for BER codec: encode -> decode round-trip for all 8 PDU types and all value types, PLUS golden vectors from captured reference bytes (net-snmp) for the wire formats a round trip cannot prove: the v2c PDU direct-TLV layout, the v3 ScopedPduData CHOICE (ciphertext vs SEQUENCE arms), the REPORT PDU, the CFB128 ciphertext, and the RFC 3414 A.2 key derivation
- USM tests: HMAC-MD5-96 and HMAC-SHA-96 digest computation and verification, tamper detection
- Encryption tests: DES-CBC and AES-128-CFB encrypt/decrypt round-trips
- Key derivation tests: password-to-key determinism, engine ID differentiation, key localization
- VACM tests: security-to-group mapping, access table lookups, view inclusion/exclusion with masks
- MibTree tests: get, getNext, getCeiling, subtree, put, remove, clear, boundary conditions
- Agent tests: processRequest for GET/GETNEXT/GETBULK/SET/INFORM, noSuchObject, endOfMibView
- L2 core tests: `SnmpRequestProcessorTest` -- transport-agnostic core incl. the byte-level loop both branches run (request bytes -> decode -> process -> wrap -> encode -> decode through `SnmpCodec`)
- Integration tests: SnmpManager + SnmpAgent over loopback UDP (GET, GETNEXT, GETBULK, SET)
- Service-branch E2E: `SnmpServiceBranchE2ETest` -- service manager <-> service agent over loopback UDP, full operation surface, trap delivery to the auxiliary listener channel, bounded failure on a non-responding agent
- Transport evaluation: `TransportEvaluationTest` (tag `transport-eval`) -- A/B evidence harness for the keep-both decision (WIP.md D-22), rerunnable
- All tests use loopback transport (no external SNMP agent required)
