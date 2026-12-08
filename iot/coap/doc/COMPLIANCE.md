# CoAP Compliance Report

## Specifications Covered
- RFC 7252 — The Constrained Application Protocol (CoAP)
- RFC 7641 — Observing Resources in the Constrained Application Protocol (CoAP)
- RFC 7959 — Block-Wise Transfers in the Constrained Application Protocol (CoAP)
- RFC 6690 — Constrained RESTful Environments (CoRE) Link Format

## Compliance Matrix

### RFC 7252 — CoAP Core

| Section | Requirement | Status | Verification |
|---------|------------|--------|-------------|
| §3 | Message format (4-byte header: version, type, token length, code, message ID) | ✅ Implemented | `CoapMessage`, `CoapCodec`; `CoapMessageTest`, `CoapCodecTest` |
| §3 | Message types (CON, NON, ACK, RST) | ✅ Implemented | `CoapType` enum with 4 types; `CoapMessageTest` |
| §3 | CoAP version (1) | ✅ Implemented | `CoapVersion`; `CoapCodecTest` |
| §3 | Token (0-8 bytes) | ✅ Implemented | `CoapMessage` with token; `CoapMessageTest` |
| §3.1 | Request/response codes (class.detail encoding) | ✅ Implemented | `CoapCode` with class/detail encoding; `CoapCodeTest` |
| §4.1 | Confirmable messages (CON) requiring ACK | ✅ Implemented | `CoapType.CONFIRMABLE`; `CoapServerTest`, `CoapClientTest` |
| §4.2 | Non-confirmable messages (NON) | ✅ Implemented | `CoapType.NON_CONFIRMABLE`; `CoapClientTest` |
| §4.3 | Acknowledgement messages (ACK, piggybacked response) | ✅ Implemented | `CoapType.ACKNOWLEDGEMENT`; `CoapServerTest` |
| §4.4 | Reset messages (RST) | ✅ Implemented | `CoapType.RESET`; `CoapMessageTest` |
| §4.5 | Message deduplication (by Message ID) | ✅ Implemented | `CoapServer` deduplication cache keyed by source + Message ID (replies re-served from the response cache); `CoapServerTest.testDeduplication` |
| §4.7 | Retransmission with exponential backoff | ✅ Implemented | `CoapClient.waitForConfirmableResponse` (CON retransmit, RT doubles per attempt, bounded by `maxRetransmit`); `CoapServiceBranchE2ETest.testNoResponseFailsBounded` |
| §4.7 | NSTART congestion control | ❌ Not Implemented | No NSTART model in the code (the stub-era claim was phantom); client reliability = retransmission + ACK timeout, server = deduplication — see Known Limitations |
| §5.2 | Request methods | ✅ Implemented | | |
| §5.2 | GET method (0.01) | ✅ Implemented | `CoapCode.GET`; `CoapClientTest.testGet`, `CoapServiceBranchE2ETest.testGetRoundTrip` |
| §5.2 | POST method (0.02) | ✅ Implemented | `CoapCode.POST`; `CoapClientTest.testPost` |
| §5.2 | PUT method (0.03) | ✅ Implemented | `CoapCode.PUT`; `CoapClientTest.testPut`, `CoapServiceBranchE2ETest.testPutGetRoundTrip` |
| §5.2 | DELETE method (0.04) | ✅ Implemented | `CoapCode.DELETE`; `CoapClientTest.testDelete` |
| §5.9 | Response codes — Success (2.xx) | ✅ Implemented | `CoapCode.CREATED/DELETED/VALID/CHANGED/CONTENT/CONTINUE`; `CoapCodeTest` |
| §5.9 | Response codes — Client Error (4.xx) | ✅ Implemented | `CoapCode.BAD_REQUEST/UNAUTHORIZED/NOT_FOUND/METHOD_NOT_ALLOWED` etc.; `CoapCodeTest` |
| §5.9 | Response codes — Server Error (5.xx) | ✅ Implemented | `CoapCode.INTERNAL_SERVER_ERROR/NOT_IMPLEMENTED/BAD_GATEWAY` etc.; `CoapCodeTest` |
| §5.4 | Options processing | ✅ Implemented | `CoapOption`, `CoapOptionRegistry`; `CoapOptionTest`, `CoapOptionCodecTest` |
| §5.4.1 | Critical vs elective options | ✅ Implemented | `CoapOptionRegistry`; `CoapOptionTest` |
| §5.4.2 | Proxy-unsafe vs safe-to-forward options | ✅ Implemented | `CoapOptionRegistry`; `CoapOptionTest` |
| §5.4.5 | Uri-Host option (3) | ✅ Implemented | `CoapOptionRegistry`; `CoapOptionCodecTest` |
| §5.4.6 | Uri-Port option (7) | ✅ Implemented | `CoapOptionRegistry`; `CoapOptionCodecTest` |
| §5.4.4 | Uri-Path option (11) | ✅ Implemented | `CoapOptionRegistry`; `CoapOptionCodecTest` |
| §5.4.7 | Uri-Query option (15) | ✅ Implemented | `CoapOptionRegistry`; `CoapOptionCodecTest` |
| §5.4 | Content-Format option (12) | ✅ Implemented | `ContentFormat`; `ContentFormatTest` |
| §5.4 | Accept option (17) | ✅ Implemented | `CoapOptionRegistry`; `CoapOptionCodecTest` |
| §5.4 | Max-Age option (14) | ✅ Implemented | `CoapOptionRegistry`; `CoapOptionCodecTest` |
| §5.4 | ETag option (4) | ✅ Implemented | `CoapOptionRegistry`; `CoapOptionCodecTest` |
| §5.4 | If-Match option (1) | ✅ Implemented | `CoapOptionRegistry`; `CoapOptionCodecTest` |
| §5.4 | If-None-Match option (5) | ✅ Implemented | `CoapOptionRegistry`; `CoapOptionCodecTest` |
| §5.10 | Content-Format values (text/plain=0, link-format=40, xml=41, octet-stream=42, json=50, cbor=60) | ✅ Implemented | `ContentFormat` with standard formats; `ContentFormatTest` |
| §5.8 | Content negotiation (Accept option) | ✅ Implemented | `CoapResource` with content format negotiation; `CoapResourceTest` |
| §5.4.3 | Option delta encoding | ✅ Implemented | `CoapOptionCodec`; `CoapOptionCodecTest` |
| §7.1 | Separate response (ACK then later response) | ✅ Implemented | `CoapExchange.respondSeparate()`, `CoapServer` queues separate CON response after empty ACK; `CoapServerTest` |
| §7.2 | Proxying (forward-proxy, reverse-proxy) | ❌ Not Implemented | Intentionally skipped — no proxy support planned for this module |
| §8 | Multicast CoAP | ✅ Implemented | `CoapServer.joinMulticastGroup()`, NON enforcement for multicast responses, multicast address detection; `CoapServerTest` |

### RFC 7252 — CoAP Server/Client

| Section | Requirement | Status | Verification |
|---------|------------|--------|-------------|
| §5.7 | Resource handler abstraction | ✅ Implemented | `CoapResource`, `CoapExchange`; `CoapResourceTest` |
| §5.7 | URI path-based routing | ✅ Implemented | `CoapServer` with resource registry; `CoapServerTest` |
| §5.7 | Resource attributes | ✅ Implemented | `ResourceAttributes`; `CoapResourceTest` |
| §5 | Server configuration | ✅ Implemented | `CoapServerConfig`; server tests |
| §5 | Client request construction | ✅ Implemented | `CoapClient`; `CoapClientTest` |
| §5 | Client configuration | ✅ Implemented | `CoapClientConfig`; `CoapClientConfigTest` |
| §5 | Client response handling | ✅ Implemented | `CoapResponse`; `CoapClientTest` |

### RFC 7641 — Observing Resources

| Section | Requirement | Status | Verification |
|---------|------------|--------|-------------|
| §2 | Observe option (option number 6) | ✅ Implemented | Observe option in registry; `ObserveRegistryTest` |
| §3.1 | Register observation (GET with Observe=0) | ✅ Implemented | `ObserveRelation`; `ObserveRelationTest`, `CoapClientTest.testObserve`, `CoapServiceBranchE2ETest.testObservePushNotification` |
| §3.2 | Deregister observation (GET with Observe=1 or RST) | ✅ Implemented | `ObserveRegistry.deregister` (Observe=1 in `CoapServer.handleMessage`; RST); `ObserveRegistryTest`, `CoapServiceBranchE2ETest.testObserveCancelDeregisters` |
| §3.3 | Notification delivery | ✅ Implemented | `ObserveRegistry.notifyObservers` + the server sink; `ObserveRegistryTest`, `CoapServiceBranchE2ETest.testObservePushNotification` |
| §3.4 | Notification ordering (observe sequence number) | ✅ Implemented | `ObserveRelation` sequence numbers added to every notification; `ObserveRegistryTest` |
| §3.5 | Max-Age expiry of observations | ❌ Not Implemented | The Max-Age option is parsed (`CoapOptionCodec`) but observation expiry is not implemented (the stub-era claim was phantom) — see Known Limitations |
| §4.5 | Client observe handler | ✅ Implemented | `CoapObserveHandler`; `CoapClientTest.testObserve`, `CoapServiceBranchE2ETest.testObservePushNotification` |

### RFC 7959 — Block-Wise Transfers

| Section | Requirement | Status | Verification |
|---------|------------|--------|-------------|
| §2.1 | Block2 option (option number 23) — response payload | ✅ Implemented | `BlockOption`; `BlockOptionTest` |
| §2.2 | Block1 option (option number 27) — request payload | ✅ Implemented | `BlockOption`; `BlockOptionTest` |
| §2.3 | Block size negotiation (16 to 1024 bytes) | ✅ Implemented | `BlockOption` with SZX encoding; `BlockOptionTest` |
| §2 | Block number encoding | ✅ Implemented | `BlockOption`; `BlockOptionTest` |
| §2 | More flag (M bit) | ✅ Implemented | `BlockOption`; `BlockOptionTest` |
| §2 | Block assembly | ✅ Implemented | `BlockTransfer`; `BlockTransferTest` |
| §2 | Size1 option (60) — request size indication | ✅ Implemented | `CoapOptionRegistry`; `CoapOptionCodecTest` |
| §2 | Size2 option (28) — response size indication | ✅ Implemented | `CoapOptionRegistry`; `CoapOptionCodecTest` |

### RFC 6690 — CoRE Link Format

| Section | Requirement | Status | Verification |
|---------|------------|--------|-------------|
| §2 | Link format syntax (RFC 5988 relation) | ✅ Implemented | `LinkFormatParser`; `LinkFormatParserTest` |
| §2 | Resource type (rt) attribute | ✅ Implemented | `LinkFormatEntry`; `LinkFormatParserTest` |
| §2 | Interface description (if) attribute | ✅ Implemented | `LinkFormatEntry`; `LinkFormatParserTest` |
| §2 | Content-type (ct) attribute | ✅ Implemented | `LinkFormatEntry`; `LinkFormatParserTest` |
| §2 | Resource size (sz) attribute | ✅ Implemented | `LinkFormatEntry`; `LinkFormatParserTest` |
| §4 | /.well-known/core discovery endpoint | ✅ Implemented | `WellKnownCoreResource`; `WellKnownCoreResourceTest` |
| §4 | Discovery via multicast | ✅ Implemented | `CoapDiscovery` (non-blocking + selector probe), `CoapServer.joinMulticastGroup()`; `CoapDiscoveryTest`, `CoapServerTest` |
| §2 | Link format generation from resource registry | ✅ Implemented | `WellKnownCoreResource`, `CoapDiscovery`; `WellKnownCoreResourceTest` |

## Known Limitations
- **No DTLS support** — CoAP security (CoAPS) over DTLS is not implemented; communication is unencrypted
- **No proxy support** — forward and reverse proxying (RFC 7252 §7.2) intentionally not implemented
- **No OSCORE** — Object Security for Constrained RESTful Environments (RFC 8613) not implemented
- **No CoAP over TCP/TLS** — only UDP transport (RFC 8323 not implemented)
- **No cross-proxy (CoAP-to-HTTP)** — no protocol translation proxy
- **No NSTART congestion control** — the client's reliability is retransmission + ACK timeout and the server's is deduplication; there is no NSTART-based rate model (the stub-era "simplified congestion control" claim was phantom)
- **No observation expiry** — observers are removed on deregistration (Observe=1 / RST) but not on Max-Age expiry
- **No CoAP group communication** — RFC 7390 group requests not implemented
- **Block transfer is tested in isolation** — concurrent block transfers and recovery from lost blocks are simplified
- **FETCH, PATCH, iPATCH methods** — defined in `CoapCode` but not exercised by server routing (RFC 8132)

## Test Coverage Summary
- Total tests: 228 (23 files, module suite 2026-12-08)
- Key unit test classes: `CoapMessageTest`, `CoapCodeTest`, `CoapCodecTest`, `CoapOptionTest`, `CoapOptionCodecTest`, `ContentFormatTest`, `BlockOptionTest`, `BlockTransferTest`, `ObserveRegistryTest`, `ObserveRelationTest`, `LinkFormatParserTest`, `WellKnownCoreResourceTest`, `CoapResourceTest`, `CoapServerTest`, `CoapServerExtendedTest`, `CoapClientTest`, `CoapClientConfigTest`, `CoapDiscoveryTest`
- Service-branch suites: `CoapClientServiceTest`, `CoapServerServiceTest` (L1), `CoapServiceBranchE2ETest` (L3 loopback UDP round trips + observe push + bounded failure), `TransportEvaluationTest` (tag `transport-eval`, the D-30 A/B evidence — asserts correctness/sanity only)
- Sections fully covered: Message format (§3), Message types CON/NON/ACK/RST (§4), Request methods GET/POST/PUT/DELETE (§5.2), Response codes (§5.9), Options processing (§5.4), Content-Format (§5.10), Observe (RFC 7641 — registration/deregistration/notification/ordering; expiry not implemented), Block-wise transfers (RFC 7959), CoRE Link Format (RFC 6690)
- Key areas needing improvement: DTLS security, proxy support, NSTART congestion control, observation expiry, CoAP over TCP, group communication, OSCORE
