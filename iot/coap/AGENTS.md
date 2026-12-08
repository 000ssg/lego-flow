# iot / coap — Module-Specific Notes

> **Project-wide conventions**: See [root AGENTS.md](../../AGENTS.md) for requirements documentation, architecture practices, git commit rules, coding conventions, testing practices, JDK 25 features, and dual API design.
>
> This file only covers module-specific details not covered by the root guide.


## Module Purpose

The `coap` module implements CoAP (RFC 7252) and its key extensions for constrained RESTful communication. It provides server and client implementations, built on the `service` module for UDP transport and `blocks` for data processing primitives.

## Key Interfaces

- `CoapServer` — resource server with URI routing, deduplication, observe registration, separate responses, multicast; the `CoapDatagramSink` seam (`setResponseSink`) makes it branch-agnostic — the socket branch uses its own channel, the service branch reuses the core UNSTARTED with a manager-driven `UdpDataChannel` sink
- `CoapClient` — request client with GET/PUT/POST/DELETE, observe, blockwise; the sink seam (`CoapClient(config, sink)`) + public `onDatagram(ByteBuffer)` make it branch-agnostic — response correlation, CON retransmit, and observe dispatch are the shared core both branches call
- `CoapMessage` — message model with type (CON/NON/ACK/RST), code, options, payload
- `CoapResource` — resource handler with content format negotiation
- `ObserveRegistry` — RFC 7641 observer registry and notification delivery (with Observe sequence numbers + token)
- `BlockOption` / `BlockTransfer` — RFC 7959 Block1/Block2 encoding, SZX negotiation, assembly
- `CoapClientService` / `CoapServerService` — the DP/DF/service-branch client and server on the manager-driven `UdpDataChannel` (the module default per D-30)

## Package Breakdown

| Package | Purpose |
|---------|---------|
| `protocol` | Message model: CoapMessage, CoapType (CON, NON, ACK, RST), CoapCode (methods + response codes), CoapVersion, CoapOption, CoapOptionRegistry, ContentFormat |
| `codec` | CoapCodec (message encode/decode), CoapOptionCodec (delta encoding) |
| `server` | CoAP server: resource registry, request dispatch, deduplication, separate responses, multicast support |
| `client` | CoAP client: request construction, response handling, observe subscription management |
| `resource` | Resource abstraction: URI path matching, CoapExchange, content format negotiation, WellKnownCoreResource, LinkFormatParser |
| `observe` | Observe engine (RFC 7641): ObserveRegistry, ObserveRelation (sequence numbers, notification delivery) |
| `block` | Blockwise transfer (RFC 7959): BlockOption (SZX/M encoding), BlockTransfer (assembly) |
| `discovery` | Resource discovery: multicast probe (non-blocking + selector), CoRE Link Format (RFC 6690) entries |
| `transport` | `CoapDatagramSink` — the branch seam (`send(ByteBuffer, SocketAddress)`) |
| `client.service` | Service-branch client: `CoapClientService` + `CoapClientChannelHandler` |
| `server.service` | Service-branch server: `CoapServerService` + `CoapServerChannelHandler` |

## CoAP-Specific Coding Conventions

### Message Types
- **CON** (Confirmable): reliable, requires ACK
- **NON** (Non-confirmable): unreliable, no ACK needed
- **ACK** (Acknowledgement): confirms CON receipt, may carry piggybacked response
- **RST** (Reset): indicates inability to process message

### Response Codes (class.detail format)
- **2.xx Success**: 2.01 Created, 2.02 Deleted, 2.03 Valid, 2.04 Changed, 2.05 Content
- **4.xx Client Error**: 4.00 Bad Request, 4.01 Unauthorized, 4.04 Not Found, 4.05 Method Not Allowed
- **5.xx Server Error**: 5.00 Internal Server Error, 5.03 Service Unavailable

### Options
- Uri-Host (3), Uri-Port (7), Uri-Path (11), Uri-Query (15)
- Content-Format (12), Accept (17)
- Max-Age (14), ETag (4), If-Match (1), If-None-Match (5)
- Observe (6), Block1 (27), Block2 (23), Size1 (60), Size2 (28)

### Content Formats
- text/plain (0), application/link-format (40), application/xml (41)
- application/octet-stream (42), application/json (50), application/cbor (60)

### Transport Branches (D-30: service prevails, keep the socket alternative)
- **One core, two datagram paths**: `CoapClient` (client) and `CoapServer` (server) are branch-agnostic at the MESSAGE level; the socket branch feeds them its own `DatagramChannel` (a dedicated receive vthread per direction), the service branch feeds them the manager-driven `UdpDataChannel` (`onDatagram` dispatch + `sendTo` sink). Never duplicate protocol logic per branch (D-14 no-core-fork).
- **The seam is the `CoapDatagramSink`** — `send(ByteBuffer, SocketAddress)`. `CoapServer.setResponseSink` redirects replies, observe notifications, and separate-response flushes; `CoapClient(config, sink)` + `CoapClient.onDatagram(ByteBuffer)` are the client-side pair. The service branch reuses the `CoapServer` core UNSTARTED (no self-owned channel/recv vthread — `startDedupMaintenance()` in place of `start()`'s channel open).
- **Why both**: the A/B evaluation (`TransportEvaluationTest`, tag `transport-eval`) measured the client A/B TIED (17462 vs 17533 GETs/s at the median; p50 tied; p99 0.08 vs 0.13 ms) and the server A/B ≈1.04× at the median (24529 vs 23552 GETs/s) with the socket branch's two hottest post-warmup runs 18–20% ahead while still ramping — the keep-both threshold (>10% sustained in every run of every metric) is NOT met, so the service branch PREVAILS as the module default and the socket branch is KEPT on the owner's measured-lead judgment for high-rate server deployments.
- **Bounded failure in both branches**: the client request path is `pending-future get(ackTimeout)` + CON retransmit with exponential backoff — a silent server fails the request after the retransmit budget, it never hangs (the E2E asserts < 5 s at `ackTimeout(200).maxRetransmit(1)`).
- **Family-matched client channels (D-13b)**: a dual-stack wildcard socket carrying single-stack loopback traffic loses response datagrams on JDK 25 / Darwin 25.6 — `CoapClientService` opens its channel in the family of the resolved target.
- **Observe push race (E2E)**: a server-side notify before the client's registration datagram reaches the registry is LOST — the E2E waits for `observeRegistry().size() >= 1` before pushing (the IMAP E2E's lost-notify-before-registration guard).
- **State machine is strict**: a second `disconnect()` is an invalid STOPPED → STOPPED transition (`StateTransitionException`) — the same contract the smtp/imap service branches share; rig teardowns swallow it.
- **CoapDiscovery**: the multicast probe is a one-shot utility, not a long-lived transport — non-blocking channel + selector with the deadline as the select bound (blocking-mode UDP + SO_TIMEOUT is fiction on JDK 25 / Darwin 25.6, D-13a).

## Testing Practices

- Unit tests for message codec: encode -> decode round-trip for all message types
- Option processing tests: critical vs elective, proxy-unsafe vs safe-to-forward
- Observe tests: registration, notification ordering, max-age expiry, deregistration
- Blockwise transfer tests: Block1/Block2 assembly with various block sizes
- Discovery tests: CoRE Link Format generation and parsing
- Service-branch unit suites: `CoapClientServiceTest` / `CoapServerServiceTest` (builder, pre-connect state, RFC 7252 defaults; bounded-failure covered by the E2E rig)
- L3 E2E: `CoapServiceBranchE2ETest` — service client ↔ service server over loopback UDP (GET/PUT round trips with verified payloads, 4.04, the RFC 7641 observe push path with verified payload + deregistration, concurrent clients, bounded no-response failure, disconnect state + the strict double-disconnect contract); manager rig torn down with clients BEFORE the rig
- A/B transport evaluation: `TransportEvaluationTest` (tag `transport-eval`) — evidence for D-30, asserts correctness/sanity only, never an A/B ordering
- All tests use loopback UDP (no external CoAP server required)
- Test count: 228 (23 files)
