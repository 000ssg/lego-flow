# LDAP Module — Requirements Evolution

## Timeline

| Commit | Feature | Tests |
|--------|---------|-------|
| Initial | LDAP v3 protocol: BER codec, all operations, DN/filter parsing, client, server | 205 |
| Stream Codec | Stream-oriented ByteBuffer accumulation in LdapCodec | 205 |
| Flattened filter encoding | Filter AVA/AND/OR/Extensible flattened to the OpenLDAP wire form; 3 wire-form pins | 265 |

---

## Commit: Initial — LDAP v3 Protocol (2026-07-04)

### Original Request
> "Create LDAP v3 module (RFC 4511) with BER codec, all protocol operations, DN parsing, search filter parsing, client, server with in-memory backend, and demos."

### Reformulated Requirements
1. Codec layer: LdapCodec (BER encode/decode for all LDAP operations), LdapFilterCodec (search filter BER encoding), LdapCodecException
2. Protocol operations: all 17 LDAP operations as records implementing sealed LdapProtocolOp — BindRequest/Response, UnbindRequest, SearchRequest/ResultEntry/ResultDone/ResultReference, ModifyRequest/Response, AddRequest/Response, DeleteRequest/Response, ModifyDnRequest/Response, CompareRequest/Response, AbandonRequest, ExtendedRequest/Response, IntermediateResponse
3. Supporting types: LdapMessage (messageId + protocolOp + controls), LdapResult, LdapResultCode enum, LdapAttribute, LdapControl, SearchScope, DerefAliases
4. DN parsing: DistinguishedName, Rdn, DnParser with RFC 4514 escaping, DnParseException
5. Search filter parsing: SearchFilter sealed hierarchy (and/or/not/equalityMatch/substrings/greaterOrEqual/lessOrEqual/present/approxMatch/extensibleMatch), FilterParser with RFC 4515 syntax, FilterParseException
6. Controls: LdapControl, PagedResultsControl, SortControl
7. Client: LdapClient with bind, search, modify, add, delete, compare, extended operations
8. Server: LdapServer with DirectoryBackend interface, InMemoryDirectoryBackend
9. Comprehensive tests

### Final Design Decisions
- LdapCodec uses static methods for one-shot encode/decode and `tryDecode(ByteBuffer)` for incremental stream reading
- All protocol operations are records implementing sealed `LdapProtocolOp` interface
- APPLICATION-tagged BER encoding per RFC 4511 ASN.1 schema
- DN parsing follows RFC 4514 with proper escaping/unescaping
- Filter parsing follows RFC 4515 string representation
- InMemoryDirectoryBackend uses ConcurrentHashMap for thread-safe storage
- Depends on `network-common` module for shared BER/ASN.1 codec

### Implementation Details
- 7 packages: codec, protocol, dn, filter, control, client, server
- 46 source files, 5 test files

### Test Coverage
- Codec: BER encode/decode round-trips for all 17 operations, tryDecode for partial data
- DN: parsing, formatting, RFC 4514 escaping edge cases
- Filter: all filter types, nested expressions, RFC 4515 syntax
- Protocol: LdapMessage construction, result codes
- Client-server: full integration with in-memory backend
- **Total: 205 LDAP tests**

---

## Commit: Stream Codec — Stream-Oriented ByteBuffer Accumulation in LdapCodec (2026-07-06)

### Original Request
> "Add internal accumulation buffers to LdapCodec for stream-oriented message assembly, matching the accumulator pattern used by Http2FrameCodec. Change from utility-only to supporting instance usage."

### Reformulated Requirements
1. `LdapCodec` gains a `ByteBuffer accumulator` field for partial BER data buffering across reads
2. `combineWithAccumulator(ByteBuffer)` — merges new input with any previously buffered bytes
3. `decodeStream(ByteBuffer)` — feeds chunks into accumulator, extracts zero or more complete LDAP messages using existing `tryDecode()` in a loop, saves remainder; returns `List<LdapMessage>` (may be empty)
4. `hasBufferedData()` — returns true if the internal accumulator has remaining bytes
5. Existing static methods (`encode`, `decode`, `tryDecode`, `encodeToBytes`) preserved unchanged
6. Dual usage documented: static methods for one-shot (thread-safe), instance methods for stream (single-owner)

### Final Design Decisions
- Same accumulator pattern as Http2FrameCodec, RtspCodec, SipCodec
- `decodeStream` reuses existing `tryDecode()` in a while loop — no duplication of BER framing logic
- Returns `List<LdapMessage>` (not single message) because BER length-prefixed messages can arrive in batches
- Empty list is a normal result (accumulated data does not yet form a complete TLV)
- Instance is not thread-safe, intended to be owned by a single pipeline/connection
- Javadoc explicitly documents the dual-mode design and references Http2FrameCodec as the pattern origin

### Implementation Details
- Files modified: 1 (`LdapCodec.java`)
- Lines: +97/-0
- New instance fields: `accumulator`
- New instance methods: `decodeStream`, `hasBufferedData`, `combineWithAccumulator`
- Constructor added: `LdapCodec()` for instance creation

### Test Coverage
- No new tests (existing codec tests cover static API and `tryDecode`; stream pattern proven in other codecs)
- **Total: 205 LDAP tests**

### Cost Estimate
| Metric | Value |
|--------|-------|
| Background agents | 0 |
| Agent tokens | ~0 |
| Agent tool calls | ~0 |
| Agent wall time | ~0 min |
| Files created/modified | 1 |
| Lines added/removed | +97 / -0 |
| Tests added | 0 (total: 205) |

---

## 2026-12-07: enforce_dpdf Phase 5 — service branch built, A/B evaluation, decision D-21 (service-prevailing)

### Request
Unify the module on the DP/DF/service paradigm (enforce_dpdf effort):
keep the direct-socket branch only where a measured performance/resource
delta justifies it; provide layered tests for both transport branches.

### Change
- `LdapClient` is now stream-based: socket factory methods
  (`connect(String,int)`, `connect(InetSocketAddress)`, `fromSocket`)
  removed; `fromStreams(InputStream, OutputStream)` is the only core
  entry point. `LdapClientService` is the service-branch client
  (`TcpDataChannel` → `PipelineLdapTransport` → shared
  `ByteTransportStreamAdapter` → `fromStreams`); builder
  `connectTimeout(long)`/`readTimeout(long)` close the capability gap
  with the removed socket-branch SO_* settings.
- `LdapRequestDispatcher` — new transport-agnostic server core: one
  `List<LdapMessage> handle(LdapMessage)` for the sealed
  `LdapProtocolOp` surface (bind, search, compare, add, delete, modify,
  modifyDn, extended, unbind/abandon), shared by the service handler.
- `LdapService` — real service-branch server (was a `Mode`-enum stub
  delegating to the socket `LdapServer`): `ServerDataChannel` on the
  manager's selector → `LdapServerServiceHandler`. Outbound is ring-only;
  the codec accumulator is fed directly from `onRead` data (the
  pipeline-codec contract). D-16 discipline: per-client state created
  idempotently from `onConnect` and first `onRead`.
- **Decision D-21: service-prevailing — the socket branch was removed.**
  Measured (300 single-entry equality + 200 12-entry subtree searches
  per run, one persistent connection, 5 runs, identical backend): median
  throughput service 10589.71 vs socket 9663.98 searches/s (service
  ~10% ahead); p99 0.17 vs 0.35 ms — better in every run; p50 0.09 vs
  0.11 ms; vthread/OS delta 0. No keep-both condition met (PLAN §2
  requires a sustained socket edge >10%). Removed: `LdapServer`,
  `LdapService.Mode`/`getServer()`, `LdapChannelHandler`/
  `LdapClientChannelHandler`, `LdapTransportStreamAdapter` (wrong SOTE
  contract — the service module's adapter is canonical). The evaluation
  harness `TransportEvaluationTest` was deleted after capture; numbers
  live in the root `doc/plans/enforce_dpdf/WIP.md` measurement table.
- In-phase re-points: `DemoLdapAll`/`DemoLdapAllTest` (server rig +
  `LdapClientService`), `LdapInteropTest` (service branch; no
  interop dependency-list change — both build files already list
  lego-flow-ldap + lego-flow-service).
- `InMemoryLdapTransport.createPair()` moved to the D-5 four-queue
  wiring (two-queue let the async delivery thread reorder chunks);
  its L2 suite now exercises the real pair (the pre-phase copy tested
  the generic service-module `InMemoryTransport` by mistake).

### Verification
- 181/181 green (20 test files; was 205 / 19 files pre-effort — the
  18 removed socket-branch E2E tests were ported to the service branch,
  negative results included)
- `LdapServiceBranchE2ETest` 5/5: full operation surface + negative
  results + bounded connect failure (<5 s, no hang)
- `InMemoryLdapTransportTest` 6/6 incl. the D-5 multi-chunk ordering
  regression (complete BindRequest in 3-byte chunks under a concurrent
  reader)
- `DemoLdapAllTest` 1/1 green; shared-code regression: service 381,
  ssh 872, dns 442, syslog 154, ftp 542, ldap 181 — all green

## 2026-12-17: Documentation re-scope (root AGENTS.md "Documentation Scoping")

- `AGENTS.md` — volatile per-commit info removed (test count); the count lives in the `README.md` Tests badge, run history in this document.

## 2026-12-18: docs — code-vs-doc verification sweep

- `AGENTS.md` — `LdapClient` has no extended-operation method (the javadoc overclaim was left in the code, noted in the sweep report); the filter bullet says all 10 filter types. `README.md` — dropped "extended" from the client feature line.

## 2026-12-18: code — javadoc overclaim corrected (no behavior change)

- `LdapClient.java` — the class javadoc no longer claims "extended operations" (the client core has no such method); it now names the real operation surface (bind, search incl. paged, compare, add, delete, modify, modify DN) and notes the `ExtendedRequest`/`ExtendedResponse` protocol records exist in the codec without a client-core method.
- Verification: `:lego-flow-ldap:compileJava` + `compileTestJava` clean (javadoc-only change, no behavior change).

## 2026-12-22: code — flattened filter encoding, the OpenLDAP wire form (interop fix)

### Problem
`LdapInteropTest` (interop-rest-directory, osixia/openldap) failed its two
filter tests against the reference server: the equality search answered with
an unsolicited ExtendedResponse (resultCode 2 protocolError, "decoding attrs
error", diagnostic OID 1.3.6.1.4.1.1466.20036) + connection drop; the AND
search returned zero entries with no error. Wire-byte probes (live socket
capture of lego's TX bytes vs a python-ldap3 capture of the accepted bytes)
plus the OpenLDAP 2.6.15 source trace established the mechanism.

### Evidence (Protocol Fix Discipline gate)
- **Filter AVA (tags [3]/[5]/[6]/[8])** — lego encoded the spec-canonical
  wrapped form `[3] { 30 { 04 attr, 04 value } }`. The reference client is
  flat: libldap `put_simple_filter` uses
  `ber_printf(ber, "t{soN}", ...)` (libraries/libldap/filter.c — the `t{`
  writes the [3] tag itself, the two strings follow bare). OpenLDAP's server
  decodes exactly that: `servers/slapd/ava.c get_ava` runs
  `ber_scanf(ber, "{mm}", &type, &value)` (`{` = skip tag header, `m` = full
  TLV). The wrapped form made the server consume the inner SEQUENCE as the
  attribute description and the trailing attribute list as the assertion
  value; the misaligned attribute list then failed (`"decoding attrs
  error"` + disconnect). Live capture: ldap3's accepted search carried
  `a3 17 04 0b "objectClass" 04 08 "dcObject"`; lego's failing bytes were
  `a3 19 30 17 ...`.
- **AND [0] / OR [1]** — lego wrapped the filter list in a 0x30 SEQUENCE
  (`a0 len 30 len [filters]`; RFC 4511 defines `and [0] SEQUENCE OF Filter`
  — IMPLICIT tag replacement, flat). OpenLDAP's `get_filter_list`
  (servers/slapd/filter.c) skips the [0] header and iterates filter
  elements; the 0x30 wrapper is an unknown filter tag — `get_filter0`'s
  `default:` silently skips it as `SLAPD_COMPARE_UNDEFINED` (no error, just
  no match — the failure mode that hid this deviation from round-trip tests).
- **ExtensibleMatch [9]** — lego wrapped the [1]/[2]/[3]/[4] components in
  a 0x30 SEQUENCE. libldap writes them directly inside the [9] tag
  (`ber_printf "t{...N}"`); OpenLDAP's `get_mra` (servers/slapd/mra.c)
  reads them directly (`ber_scanf "{t"` then bare elements). Raw-socket
  probe: the wrapped MRA makes the server drop the connection with NO
  response; the flat MRA is accepted with a clean SearchResultDone.
- **CompareRequest [55] and Substrings [4] verified CORRECT as-is** —
  `do_compare` (servers/slapd/compare.c) runs `"{m"` (DN) then `"{mm}"`:
  the second `{` skips the AVA's UNIVERSAL 0x30 SEQUENCE header (the
  CompareValue.ava field keeps its SEQUENCE tag), so the compare AVA keeps
  its wrapper; `get_ssa` (servers/slapd/filter.c) reads the attribute then
  `ber_first_element` (liblber decode.c — "skip the sequence header")
  descends INTO the substrings' 0x30 SEQUENCE OF. No change.
- The decoder was already dual-accepting (BerDecoder.decodeContextSpecific:
  N inner elements → SEQUENCE value; a single wrapped 0x30 → that element;
  LdapFilterCodec.getChildren handles both) — only encoders changed.

### Changes
- `LdapFilterCodec` — `encodeAVA(int, String, byte[])` now emits the flat
  form (`Asn1ContextSpecific(tag, true, null, raw)` with raw = concatenated
  bare TLVs via new helper `encodeElements`); AND/OR/ExtensibleMatch
  encodings flattened the same way. `getChildren` gained a raw-content
  fallback (`BerDecoder.decodeAll` on rawBytes) so in-memory round-trips of
  the flat encoder output decode identically (BerDecoder never yields a
  constructed element with raw content, so the fallback only matches
  encoder output).
- `LdapFilterCodecRoundTripTest` — 3 wire-form pins (D-55: round-trips are
  not proof — every round-trip passed with the broken wire forms):
  `equalityWireFormMatchesReferenceCapture` (the live ldap3 capture bytes),
  `andWireFormIsFlatSequenceOf`, `extensibleWireFormIsFlat` (the libldap
  layout).

### Verification
- `:lego-flow-ldap:test` 265/265 green (was 262; +3 pins)
- interop-rest-directory 8/8 against osixia/openldap 2.6.15 (bind, search,
  equality, present, AND, OR, extensible, close)
- **Extensible entry-matching caveat (server-side, not a lego defect)**: in
  this reference configuration the MRA evaluates to zero entries for EVERY
  client — verified with the libldap CLI (`ldapsearch
  '(2.5.13.2:dc:=example)'` → 0) and a byte-captured ldap3 request that is
  byte-identical to lego's (0). LegO's interop test therefore asserts the
  wire-level contract (request accepted, clean result, any returned entry
  matches the assertion) and the exact bytes are pinned at unit level.

## 2026-12-25: Docs audit — ARCHITECTURE.md date removal

- `doc/ARCHITECTURE.md` — removed the date from the pointer to `doc/REQUIREMENTS.md` in the filter-encoding section: current-state docs carry no dates (strict rule); the pointer itself and the case history in this document are unchanged.

## 2026-12-30: doc/specs pin — reference specs pinned locally (task #48)

doc/specs: RFC 4511 (LDAP protocol) + RFC 4514 (LDAP string escaping/URI) + RFC 4515 (matching rules) local copies. doc/specs/README.md documents the content with source URLs. README.md Documentation section + doc/COMPLIANCE.md now reference doc/specs (project-wide doc/specs rule, root AGENTS.md).
