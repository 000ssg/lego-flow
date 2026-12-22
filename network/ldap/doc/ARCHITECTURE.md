# LDAP Module — Architecture

## Module Purpose

Implements LDAP v3 (RFC 4511) from scratch, providing BER codec for all protocol operations, DN parsing, search filter parsing, a stream-based client core, and the service-branch client/server with pluggable directory backend.

## Layer Structure

```mermaid
graph TD
    L1["Service Branch<br/>(LdapClientService, LdapService)"]
    L1b["Transport-Agnostic Core<br/>(LdapClient, LdapRequestDispatcher)"]
    L2["Controls<br/>(PagedResults, Sort)"]
    L3["Protocol<br/>(21 operation records, LdapMessage, LdapResult)"]
    L4["Codec<br/>(LdapCodec BER, LdapFilterCodec)"]
    L5["DN / Filter<br/>(DnParser, FilterParser)"]
    L6["network-common<br/>(BER/ASN.1 primitives)"]

    L1 --> L1b --> L2 --> L3 --> L4 --> L6
    L3 --> L5
```

## Transport Branches

The module runs on the **service channel pipeline only** (decision D-21,
`doc/plans/enforce_dpdf/WIP.md`).

```mermaid
graph LR
    subgraph Client
        TC["TcpDataChannel<br/>(manager pipeline)"] --> PT["PipelineLdapTransport"]
        PT --> SA["ByteTransportStreamAdapter<br/>(service module)"]
        SA --> LC["LdapClient<br/>fromStreams(in, out)"]
    end
    subgraph Server
        SD["ServerDataChannel<br/>(manager selector)"] --> SH["LdapServerServiceHandler"]
        SH --> CT["LdapCodec<br/>accumulator (inbound)"]
        SH --> RD["LdapRequestDispatcher"]
        CT --> RD
        RD --> PT2["PipelineLdapTransport<br/>(ring, outbound)"]
        PT2 --> SD
    end
    LC <-->|"BER TLV over loopback/TCP"| SH
```

Branch properties:

- **Client**: `LdapClientService` opens a non-blocking `SocketChannel`,
  registers a `TcpDataChannel` on the manager pipeline, then exposes the
  stream-based core via `LdapClient.fromStreams`. Bounded connect
  (`connectTimeout`, default 5 s) and read timeout (default 30 s).
- **Server**: `LdapService` binds a non-blocking `ServerSocketChannel`
  onto the manager's selector; `LdapServerServiceHandler` keeps per-client
  state (transport + codec) in a `ConcurrentHashMap` with idempotent
  creation from `onConnect` and first `onRead`.
- **Ring outbound-only**: inbound data feeds the `LdapCodec` accumulator
  directly from `onRead` (the pipeline-codec contract); the transport
  ring carries responses only. Feeding inbound bytes into the ring as
  well would accumulate data nothing consumes.

## Key Abstractions

### LdapCodec
Dual-mode BER encoder/decoder for LDAP v3 messages:
- **Static methods** (`encode`, `decode`, `tryDecode`, `encodeToBytes`) — stateless, one-shot encode/decode. Thread-safe.
- **Instance methods** (`decodeStream`, `hasBufferedData`) — stateful stream-oriented decoding with internal ByteBuffer accumulation. An instance is *not* thread-safe and is intended to be owned by a single pipeline/connection.

### Stream-Oriented Codec Design

The stream-oriented API addresses the mismatch between TCP byte streams and BER-encoded LDAP message boundaries. Unlike text-based protocols (RTSP, SIP) that use `\r\n\r\n` for header framing, LDAP uses BER TLV (Tag-Length-Value) encoding where the Length field determines message boundaries.

```mermaid
graph LR
    TCP["TCP read()"] --> Feed["decodeStream(ByteBuffer)"]
    Feed --> Combine["combineWithAccumulator()"]
    Combine --> Loop{"tryDecode() loop"}
    Loop -- "complete TLV" --> Add["Add to result list"]
    Add --> Loop
    Loop -- "incomplete" --> Save["Save remainder to accumulator"]
    Save --> Return["Return List&lt;LdapMessage&gt;"]
```

Key properties:
- **Internal accumulation**: the codec owns a `ByteBuffer accumulator` that holds partial BER data between reads
- **Batch extraction**: `decodeStream` returns a `List<LdapMessage>` because multiple complete messages may arrive in a single read
- **Reuses tryDecode**: the loop delegates to existing `tryDecode()` which checks BER tag + length before attempting full decode
- **Empty list is normal**: indicates accumulated data does not yet contain a complete TLV
- **Contract with transport**: the channel handler passes each read chunk to `decodeStream`; the codec handles BER boundary detection and reassembly

### LdapClient (stream-based core)
Transport-agnostic client over an `InputStream`/`OutputStream` pair —
the only construction path is `LdapClient.fromStreams`. Operation methods
(bind, search, searchPaged, compare, add, delete, modify, modifyDn,
unbind) send the BER-encoded request and read the response TLV(s).
`close()` closes both streams, which closes the underlying transport.

### LdapRequestDispatcher (server core)
Transport-agnostic request dispatch: `List<LdapMessage> handle(LdapMessage)`
answers each sealed `LdapProtocolOp` against the `DirectoryBackend`
(search fans out one message per entry plus `SearchResultDone`; unknown
operations answer `UNWILLING_TO_PERFORM`). Request controls are echoed
on the response.

### LdapClientService / LdapService
The service-branch lifecycle wrappers (see Transport Branches). The
client registers its channel on the manager pipeline and bridges
pipeline events to `PipelineLdapTransport`; the server registers a
`ServerDataChannel` and installs `LdapServerServiceHandler` on the
channel pipeline. Both expose `createChannelHandler()` for pipeline
inspection and follow the service lifecycle (connect/disconnect,
statistics, dependencies, priority).

### LdapProtocolOp (sealed)
Sealed interface with 21 permitted record implementations covering all LDAP operations:
- Bind (request/response), Unbind
- Search (request, result entry, result done, result reference)
- Modify, Add, Delete, ModifyDN, Compare (request/response each)
- Abandon, Extended (request/response), Intermediate response

### LdapMessage
Top-level message record: `messageId` + `protocolOp` + `controls`.

### DN Parsing
- `DistinguishedName` — ordered list of `Rdn` components
- `DnParser` — RFC 4514 string representation with proper escaping

### Search Filter Parsing
- `SearchFilter` — sealed hierarchy of filter types (and, or, not, equality, substring, comparison, present, approx, extensible)
- `FilterParser` — RFC 4515 string representation parser

### Filter Wire Form (OpenLDAP compatibility)
The filter ENCODER emits the flattened de-facto wire form: assertion
components (attributeDesc, assertionVal) go DIRECTLY inside the filter's
application tag as bare TLVs — no wrapping SEQUENCE — for the AVA filters
([3]/[5]/[6]/[8]), the filter lists ([0]/[1]), and the extensible
components ([9]). This is what the reference client produces (libldap
`ber_printf "t{soN}"`) and what OpenLDAP's server decodes (`get_ava`
`ber_scanf "{mm}"`, `get_mra` `"{t"`, `get_filter_list` element iteration);
the spec-canonical wrapping SEQUENCE made OpenLDAP misparse the filter
("decoding attrs error" + disconnect) or silently skip the wrapped list as
an unknown filter. The decoder accepts BOTH forms (dual-accepting), so
peers sending either layout interoperate. Wire-form regression is pinned
by golden-byte tests in `LdapFilterCodecRoundTripTest` (round-trip tests
alone cannot catch a layout deviation — encode and decode in the same
codebase agree with each other). See `doc/REQUIREMENTS.md` (2026-12-22).

### Directory Backend
- `DirectoryBackend` — interface for pluggable storage
- `InMemoryDirectoryBackend` — ConcurrentHashMap-based implementation for testing

## Package Map

| Package | Contents |
|---|---|
| `codec` | LdapCodec, LdapFilterCodec, LdapCodecException |
| `protocol` | LdapMessage, LdapProtocolOp (sealed), all 21 operation records, LdapResult, LdapResultCode, LdapAttribute, SearchScope, DerefAliases |
| `dn` | DistinguishedName, Rdn, DnParser, DnParseException |
| `filter` | SearchFilter (sealed hierarchy), FilterParser, FilterParseException |
| `control` | LdapControl, PagedResultsControl, SortControl |
| `client` | LdapClient (stream-based core), LdapClientException |
| `server` | LdapRequestDispatcher, DirectoryBackend, InMemoryDirectoryBackend |
| `service` | LdapClientService, LdapService, LdapClientServiceHandler, LdapServerServiceHandler |
| `transport` | LdapTransport SPI, PipelineLdapTransport, InMemoryLdapTransport (D-5 four-queue pair) |

## Thread Safety Model

- **LdapCodec static methods**: stateless, thread-safe
- **LdapCodec instance**: single-owner, not thread-safe (owned by one pipeline/connection)
- **LdapRequestDispatcher**: stateless beyond the `DirectoryBackend`; shared across all client channels
- **LdapServerServiceHandler**: per-client state (transport + codec) in a `ConcurrentHashMap`, created idempotently (D-16)
- **InMemoryDirectoryBackend**: ConcurrentHashMap for thread-safe entry storage

## Dependencies

- `lego-flow-service` — service channel pipeline (service branch)
- `network-common` — shared BER/ASN.1 codec (BerEncoder, BerDecoder, BerTag, BerLength, Asn1* types)
- `slf4j-api` — logging

## Related Documentation

- [Requirements](REQUIREMENTS.md)
- [Root Architecture](../doc/ARCHITECTURE.md) | [Root README](../../README.md)
