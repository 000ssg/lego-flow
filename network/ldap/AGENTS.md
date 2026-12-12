# network / ldap — Module-Specific Notes

> **Project-wide conventions**: See [root AGENTS.md](../../AGENTS.md) for requirements documentation, architecture practices, git commit rules, coding conventions, testing practices, JDK 25 features, and dual API design.
>
> This file only covers module-specific details not covered by the root guide.


## Module Purpose

The `ldap` module implements LDAP v3 (RFC 4511) from scratch. It provides BER codec for all protocol operations, DN parsing (RFC 4514), search filter parsing (RFC 4515), a stream-based client core, and the service-branch client/server with pluggable directory backend. The module runs on the service channel pipeline only (D-21, enforce_dpdf Phase 5 — the direct-socket branch was A/B-evaluated and removed; `doc/plans/enforce_dpdf/WIP.md`).

## Key Interfaces

- `LdapCodec` — dual-mode BER codec: static methods for one-shot encode/decode, instance methods for stream-oriented ByteBuffer accumulation
- `LdapProtocolOp` — sealed interface with 17 operation records (Bind, Search, Modify, Add, Delete, etc.)
- `LdapMessage` — top-level message: messageId + protocolOp + controls
- `DnParser` / `DistinguishedName` — RFC 4514 DN parsing
- `FilterParser` / `SearchFilter` — RFC 4515 search filter parsing
- `LdapClient` — stream-based client core (`fromStreams`), with bind, search, modify, add, delete, compare, extended
- `LdapClientService` — service-branch client on the manager pipeline (bounded connect timeout, read timeout)
- `LdapService` — service-branch server on the manager's selector (pluggable `DirectoryBackend`)
- `LdapRequestDispatcher` — transport-agnostic server core shared by the service handler
- `PipelineLdapTransport` — BER-accumulator transport (ring outbound-only; inbound feeds the codec accumulator directly)

## Package Breakdown

| Package | Purpose |
|---------|---------|
| `codec` | BER encoder/decoder for LDAP messages, filter BER codec |
| `protocol` | All 17 operation records, LdapMessage, LdapResult, result codes, attributes |
| `dn` | Distinguished name parsing per RFC 4514 |
| `filter` | Search filter sealed hierarchy and parser per RFC 4515 |
| `control` | LDAP controls (paged results, sort) |
| `client` | LdapClient stream-based core |
| `server` | LdapRequestDispatcher, directory backend interface, in-memory backend |
| `service` | LdapClientService / LdapService + channel handlers |
| `transport` | LdapTransport SPI, PipelineLdapTransport, InMemoryLdapTransport (D-5 four-queue pair) |

## Stream-Oriented LdapCodec

`LdapCodec` supports two usage modes:
- **Static methods** (`encode`, `decode`, `tryDecode`, `encodeToBytes`) — stateless, thread-safe, for complete messages
- **Instance methods** (`decodeStream`, `hasBufferedData`) — stateful stream-oriented decoding with internal `ByteBuffer` accumulator

The instance API handles TCP stream reassembly for BER-encoded messages. Unlike text-based protocols, LDAP uses BER TLV framing where the Length field determines message boundaries. `decodeStream` returns a `List<LdapMessage>` because multiple messages may arrive in a single read. An empty list means more data is needed.

This follows the same accumulator pattern as `Http2FrameCodec`, `RtspCodec`, and `SipCodec`. The channel handler passes each read chunk to `decodeStream`; the codec handles BER boundary detection and reassembly. An instance is **not** thread-safe and should be owned by a single pipeline/connection.

## LDAP-Specific Conventions

### BER Encoding
All LDAP messages use APPLICATION-tagged BER structures as defined in the RFC 4511 ASN.1 schema. The codec depends on `network-common` for BER/ASN.1 primitives.

### Sealed Hierarchies
`LdapProtocolOp` is a sealed interface with 17 record implementations. `SearchFilter` is a sealed hierarchy of filter types.

## Testing Practices

- Codec tests: BER encode/decode round-trips for all 17 operations, tryDecode for partial data
- DN tests: parsing, formatting, RFC 4514 escaping edge cases
- Filter tests: all filter types, nested expressions, RFC 4515 syntax
- Protocol tests: LdapMessage construction, result codes
- Client-server integration: `LdapServiceBranchE2ETest` — service client ↔ service server over loopback, full operation surface + negative results + bounded connect failure
- Transport L2: `InMemoryLdapTransportTest` — the real four-queue pair (D-5), incl. multi-chunk ordering regression
- Filter BER codec round-trips: `LdapFilterCodecRoundTripTest` — all 9 filter types through `LdapFilterCodec` (tags 0-9, optional-component variants) + malformed-input rejection branches
- In-memory backend: `InMemoryDirectoryBackendTest` — full operation surface: bind (anonymous/simple/success/failure), search (all scopes, types-only, size limit, every filter kind, attribute filtering), compare, add/delete negative results, modify (add/merge, delete-all/delete-value, replace/replace-to-empty), modifyDN (with/without newSuperior, root parent), extended (unsupported)
- Message round-trips: `LdapCodecMessageRoundTripTest` — full `LdapCodec.encodeToBytes` → `decode` round-trip for every operation incl. optional-component variants (SASL with/without credentials, extend/intermediate with/without name+value, bind response with/without server SASL creds), message with controls, and the stateful stream API (`decodeStream` byte-by-byte reassembly, multiple messages per feed, `hasBufferedData`, `tryDecode` partial data)
- Test count: 262 (23 test files)

### Equality correctness notes (found by the round-trip suites)

- **`byte[]` record components** — 13 records relied on the record-derived
  equals, which compares `byte[]` by reference: a decoded value never equaled
  an equivalent encoded-then-decoded value, so round-trips (and any
  value-object comparison, e.g. filter matching, message equality) failed.
  Fixed with content-based `equals`/`hashCode` (`Arrays.equals` /
  `Arrays.hashCode`) on: `SearchFilter.EqualityMatch`, `GreaterOrEqual`,
  `LessOrEqual`, `ApproxMatch`, `ExtensibleMatch`, `BindRequest.Sasl`,
  `BindResponse`, `CompareRequest`, `ExtendedRequest`, `ExtendedResponse`,
  `IntermediateResponse`, `LdapAttribute` (List<byte[]>), `LdapControl`.
- **`InMemoryDirectoryBackend.compare` case sensitivity** — compare used
  case-sensitive `Arrays.equals` while the backend's own search equality
  match is case-insensitive (RFC 4517 caseIgnoreMatch is the default for
  string attributes); the two now agree.

## Dependencies
- lego-flow-service (service channel pipeline)
- network-common (shared BER/ASN.1 codec)
- slf4j-api (logging)
