# XMPP Module — Requirements

## Timeline Overview

- **Module Added**: May 2026
- **Tests**: 162
- **Dependencies**: blocks (DP/DF), service (TCP transport)
- **Standards**: XMPP Core (RFC 6120), XMPP IM (RFC 6121), XEP-0045, XEP-0060, XEP-0198, XEP-0323, XEP-0325, XEP-0347

---

## Requirements

### XML Stream (RFC 6120)
1. Establish XML stream with `<stream:stream>` opening tag and namespace declarations
2. Negotiate stream features: TLS (STARTTLS), SASL authentication, resource binding
3. Perform stream restart after TLS and SASL negotiation
4. Handle stream errors with defined error conditions (e.g., host-unknown, not-authorized)
5. Close stream gracefully with `</stream:stream>` closing tag
6. Parse incremental XML (streaming SAX/StAX) for stanza boundaries

### Authentication (SASL)
1. Support SASL PLAIN mechanism for simple username/password authentication
2. Support SASL SCRAM-SHA-1 mechanism with challenge/response and server verification
3. Support SASL SCRAM-SHA-256 for stronger hashing
4. Negotiate mechanism selection based on server-advertised mechanisms
5. Handle authentication success and failure stanzas
6. Perform TLS negotiation (STARTTLS) before SASL when required by server

### Stanza Processing
1. Route `<message>` stanzas by type: chat, groupchat, headline, normal, error
2. Route `<presence>` stanzas by type: available, unavailable, subscribe, subscribed, unsubscribe, unsubscribed, probe, error
3. Route `<iq>` stanzas by type: get, set, result, error; enforce mandatory id attribute
4. Match iq result/error to pending requests by id
5. Generate error stanzas for unhandled iq requests
6. Support stanza extension elements via registered namespace handlers

### Roster Management (RFC 6121)
1. Retrieve roster on login via `<iq type="get"><query xmlns="jabber:iq:roster"/>`
2. Add contacts with `<iq type="set">` containing roster item
3. Remove contacts by setting subscription to "remove"
4. Track subscription states per contact: none, to, from, both
5. Handle roster push notifications from server
6. Organize contacts into named groups

### Presence (RFC 6121)
1. Send initial presence on login to signal availability
2. Support show values: chat, away, xa, dnd (and default available)
3. Support status text and priority for resource selection
4. Handle directed presence to specific JIDs
5. Process presence probes from contacts with "from" subscription
6. Track contact availability based on received presence stanzas

### Multi-User Chat (XEP-0045)
1. Discover available rooms via service discovery
2. Join rooms with nick, receive room history and occupant list
3. Send and receive room messages (groupchat type)
4. Leave rooms with optional status message
5. Create and configure rooms (room name, description, access)
6. Manage occupant roles (moderator, participant, visitor) and affiliations (owner, admin, member, outcast)

### Publish-Subscribe (XEP-0060)
1. Create and delete pubsub nodes with configuration
2. Publish items to nodes with optional item IDs
3. Subscribe and unsubscribe to nodes
4. Receive event notifications for published/retracted items
5. Retrieve items from node (last published, specific item IDs)
6. Support node access models: open, presence, roster, authorize, whitelist

### IoT Sensor Data (XEP-0323)
1. Request momentary sensor data from a device via `<iq type="get">`
2. Receive sensor data response with typed fields (numeric, string, boolean, dateTime, enum)
3. Include field metadata: name, value, unit, data type, writable flag
4. Support historical data requests with time range
5. Subscribe to periodic sensor data updates
6. Handle `<accepted>`, `<started>`, `<fields>`, `<done>` sequence for async reads

### IoT Control (XEP-0325)
1. Send control commands via `<iq type="set">` with parameter name/value pairs
2. Support typed parameters: boolean, int, long, double, string, dateTime
3. Receive control response with success/failure status
4. Handle form-based control for complex parameter sets
5. Validate parameter types and ranges on the device side

### IoT Discovery (XEP-0347)
1. Register IoT things with registry (JID, node ID, source ID, tags)
2. Search for things by tag values and metadata
3. Claim discovered things for provisioning
4. Handle friendship requests between things
5. Support thing disownment and unregistration

### Stream Management (XEP-0198)
1. Enable stream management after authentication via `<enable>`
2. Track outgoing stanza count (sequence number)
3. Request acknowledgement via `<r/>` and respond with `<a h="N"/>`
4. Queue unacknowledged stanzas for potential retransmission
5. Resume session after disconnect using `<resume>` with previous stream ID
6. Redeliver unacknowledged stanzas on successful resumption

### Demo Applications
1. SimpleClientDemo: connect, authenticate, send/receive messages
2. PresenceDemo: presence management with roster and status updates
3. MultiUserChatDemo: create/join rooms, send room messages, manage occupants
4. IoTSensorDemo: register sensor, publish data, respond to read requests
5. IoTControlDemo: register actuator, handle control commands, confirm actions

---

## Commit: `TBD` - Stream-Oriented ByteBuffer Codec (2026-07-06)

### Original Request
> "check all protocol implementations for correct handling of data split over multiple data buffers"

### Reformulated Requirements
1. XmppCodec must correctly handle XML stanzas split across multiple TCP reads (ByteBuffer stream semantics)
2. Buffer cleanup after successful stanza extraction must use precise position tracking, not fragile string search

### Final Design Decisions
- Fixed buffer cleanup in XmppCodec to use `Matcher.end()` position tracking instead of fragile `lastIndexOf("</message>")` approach
- Added `hasBufferedData()` to check whether the codec holds incomplete stanza data
- Position-based tracking is more robust: it works correctly for all stanza types (not just `</message>`), handles edge cases with nested elements, and does not break when stanza content contains substrings like `</message>`

### Implementation Details
- Modified `XmppCodec.java`: replaced `lastIndexOf("</message>")` buffer cleanup with `Matcher.end()` position tracking, added `hasBufferedData()`

### Test Coverage
- No new tests added (total: 267)

### Cost Estimate
| Metric | Value |
|--------|-------|
| Background agents | 1 (XMPP/RTSP/SIP codec fix) |
| Agent tokens | ~53K |
| Agent tool calls | ~29 |
| Agent wall time | ~3 min |
| Files created/modified | 1 (XmppCodec) |
| Lines added/removed | +30 / -21 |
| Tests added | 0 (total: 267) |

---

## Commit: `TBD` - DemoXmppAll Comprehensive Demo (2026-07-07)

### Original Request
> "Create DemoAll classes for messaging/xmpp module following the pattern from messaging/mqtt. DemoXmppAll.java in src/main/java demo package, DemoXmppAllTest.java in src/test/java demo package. Cover all major features: messaging, presence, roster, IoT sensor, IoT control, IoT discovery, smart home, pubsub."

### Reformulated Requirements
1. Create `DemoXmppAll` with `USE_EXTERNAL` flag, `Results` record, `runAll()`, individual demo methods
2. Cover 8 features: messaging, presence, roster, IoT sensor, IoT control, IoT discovery, smart home, pubsub
3. Reuse existing demos: SimpleChatDemo, PresenceDemo, RosterDemo, IoTSensorDemo, IoTControlDemo, IoTDiscoveryDemo, SmartHomeDemo
4. PubSub demo creates XmppClient directly with node creation, subscription, and item publishing
5. Create `DemoXmppAllTest` with AssertJ assertions on each Results field
6. Javadoc on all public classes/methods with @since 0.1.0

### Final Design Decisions
- Reuse existing demo classes for all features except PubSub
- PubSub demo uses XmppClient directly with PubSubManager for node/subscription/publish operations
- In-memory transport used by default; `USE_EXTERNAL` flag for real XMPP server testing

### Implementation Details
- `messaging/xmpp/src/main/java/ssg/legoflow/xmpp/demo/DemoXmppAll.java` — 8 demo methods covering all XMPP features
- `messaging/xmpp/src/test/java/ssg/legoflow/xmpp/demo/DemoXmppAllTest.java` — single test verifying all Results fields

### Test Coverage
- 1 new test added (DemoXmppAllTest.testAllFeatures)
- Total: 268 tests passing

### Cost Estimate
| Metric | Value |
|--------|-------|
| Background agents | 0 |
| Agent tokens | ~50K |
| Agent tool calls | ~30 |
| Agent wall time | ~15 min |
| Files created/modified | 4 |
| Lines added/removed | +360 / -0 |
| Tests added | 1 (total: 268) |

---

## Commit: `TBD` - Phase 3: Headless core, XmppTransport SPI, service-layer I/O (compliance migration) (2026-09-21)

### Original Request
Migrate the XMPP module to the framework's headless architecture (matching the NATS/MQTT Phase 2 pattern): remove raw sockets from the protocol core, introduce a byte-level transport SPI, and move real TCP ownership to the service layer.

### Reformulated Requirements
1. Protocol core must be socket-free — no `SocketChannel`/`Selector` in `XmppClient`, `XmppServer`, `XmppCodec`, `XmppStream`
2. Byte-level `XmppTransport` SPI: `onRead(ByteBuffer)/receive()/send(ByteBuffer)/close()` plus `onWrite` registration
3. `InMemoryXmppTransport` for tests/demos (paired queues, deterministic); `PipelineXmppTransport` for production (selector-thread driven, `DataChannel`-backed)
4. `XmppClient` must accept an injected transport and run a virtual-thread read loop; the legacy no-arg client stays for in-memory use; the stream stanza-listener registration that was never wired must be fixed
5. `XmppServer` must drop `ServerSocket` and accept per-connection transports via `handleConnection(XmppTransport)`, driving a non-blocking read loop
6. Service layer (`XmppClientService`/`XmppServerService` + channel handlers) is the only code that owns real channels, driven by `SelectableChannelManager`
7. Codec reassembly must be verified at transport level (partial reads requeued, split stanzas reassembled)

### Final Design Decisions
- **Transport SPI:** `ssg.legoflow.xmpp.transport` — `XmppTransport`, `InMemoryXmppTransport`, `PipelineXmppTransport`
- **Client:** `new XmppClient(transport)` wires protocol to transport; read loop on a virtual thread feeds bytes into `XmppCodec` + `XmppStream`; outbound stream/stanza bytes flushed through the transport after every send; `XmppStream` outbound queue made concurrent (`ConcurrentLinkedQueue`) since it is now written by the sender thread and drained by the read loop
- **Server:** `handleConnection(XmppTransport)` runs a per-connection non-blocking read loop (virtual thread) that decodes stanzas and broadcasts them to registered handlers; no socket opened in the core
- **Service layer:** mirrors `NatsService`/`NatsServerService` — `SelectableChannelManager` owns channels, `PipelineXmppTransport` bridges them to the core; DP/DF `consume` routing to stanza callbacks

### Implementation Details
- `messaging/xmpp/src/main/java/ssg/legoflow/xmpp/transport/` — `XmppTransport`, `InMemoryXmppTransport`, `PipelineXmppTransport`
- `messaging/xmpp/src/main/java/ssg/legoflow/xmpp/server/XmppServer.java` — stripped all `java.net` sockets; added `handleConnection(XmppTransport)` + per-connection read loop
- `messaging/xmpp/src/main/java/ssg/legoflow/xmpp/client/XmppClient.java` — added `XmppClient(XmppTransport)` ctor, read loop, `flushOutbound()`, `getTransport()`; fixed the stream stanza-listener registration
- `messaging/xmpp/src/main/java/ssg/legoflow/xmpp/stream/XmppStream.java` — concurrent outbound queue
- `messaging/xmpp/src/main/java/ssg/legoflow/xmpp/{client,server}/service/` — `XmppClientService`/`XmppClientChannelHandler`/`XmppServerService`/`XmppServerChannelHandler`

### Test Coverage
| Test Class | Coverage |
|-----------|----------|
| `XmppTransportTest` | SPI round-trip, partial-read requeue (reassembly), close semantics, pipeline transport |
| `XmppServerTest` | headless server, `handleConnection`, connection lifecycle |
| `XmppServiceIntegrationTest` | real TCP round-trip via `SelectableChannelManager` |
| `XmppClientServiceTest` / `XmppServerServiceTest` | DP/DF compliance, consume routing, builder, `XmppResult` |
- Full module suite: **283 tests green** (was 268)
- JaCoCo instruction coverage: **81.7%** (≥80% gate)
- Demos + interop compile clean; demo suite 30/30 green (legacy in-memory API preserved)

### Cost Estimate
| Metric | Value |
|--------|-------|
| Background agents | 1 (stopped; work resumed directly in compact increments) |
| Agent tokens | ~60K |
| Agent tool calls | ~45 |
| Agent wall time | ~45 min |
| Files created/modified | ~15 |
| Tests added | 25 (total: 283) |

---

## Document Maintenance

- This document is append-only for commit sections
- Requirements updated with each feature addition

## 2026-12-17: Documentation re-scope (root AGENTS.md "Documentation Scoping")

- `AGENTS.md` — volatile per-commit info removed (test count); the count lives in the `README.md` Tests badge, run history in this document.

## 2026-12-19: Deterministic branch-coverage lift — 82.09% → 85.11%

Part of the coverage-variance effort (CI 135790202944 gate failure on run-to-run
measurement variance): lift every module ≤ 82.2% above 82% with ≥ 0.5% headroom,
by DETERMINISTIC tests only — six new methods in TWO new test classes (both
production classes had ZERO existing coverage, which justifies new classes).

- `core/StanzaErrorTest` (4 tests, new) — the RFC 6120 `StanzaError` record and
  its `ErrorType`/`ErrorCondition` enums were never exercised: toXml with and
  without text, and a full `ErrorType × ErrorCondition` sweep that executes
  every enum constant and pins the `conditionToElement` naming (lowercase,
  `_` → `-`).
- `iot/sensor/SensorDataRequestTest` (4 tests, new) — the XEP-0323
  `SensorDataRequest` record had no tests: toXml with all optional fields
  (historical/from/to/field list) and the bare self-closing form, the
  null→empty and defensive-copy `fieldNames` arms, and the null from/nodeId
  validation.

**Result**: 292 tests (was 284), 0 failures; line coverage 82.09% → 85.11%
(1863/2189) on a single local run — deterministic, no variance surface.

README Tests badge: 284 → 292.

## 2026-12-22: interops-ext — XmppServiceIntegrationTest.testMultipleClients: unique client names, removed the error-swallowing retry (CI 138096960490, part c)

### Background
CI run 138096960490 failed `:lego-flow-xmpp:test` on `testMultipleClients` with the misleading signature `StateTransitionException: Invalid state transition: CONNECTING → CONNECTING`. The real error (swallowed by the test's `catch (RuntimeException)` "retry once" block): the `XmppClientService` builder's DEFAULT name is "xmpp-client", all three clients shared it, and the second `connect()`'s channel registration was rejected by the 2026-12-22 SelectableChannelManager collision guard (service/doc/REQUIREMENTS.md — same-name concurrent services cross-wire their event pipelines; the kafka-txn-hang fix). The retry then re-entered `connect()` while the service was already CONNECTING, producing the state-transition error instead of the true cause.

### Changes
- **`XmppServiceIntegrationTest.testMultipleClients`** — each client gets `.name("xmpp-client-" + i)` (the other branch E2E tests — mysql/redis/pg/imap/smtp/coap/modbus/telnet/snmp — already follow the `e2e-<protocol>-*` unique-name convention); the `catch (RuntimeException)` retry is REMOVED — re-entering `connect()` in CONNECTING state can never succeed, it only masks the real error; a failed connect now fails the test with its true cause. The small inter-connect delays (race avoidance) are kept.

### Verification
- `:lego-flow-xmpp:test` — XmppServiceIntegrationTest 3/3 (result XML), full `./gradlew test` green (249 tasks).

## 2026-12-25: stub sweep — the SASL exchange is a STUB (marked), the remote IoT paths are STUBs (marked), docs corrected

### Findings (the 2026-12-25 stub/pseudo-implementation sweep)
`SaslAuthenticator.authenticate*` returned `completedFuture(true)` WITHOUT sending an `<auth>` element or awaiting `<success>`/`<failure>` — `XmppClient.login()` then marked the stream authenticated/bound/active on that simulation; `processChallenge` returned a fabricated "response-step-N" placeholder, not a real SCRAM (RFC 5802/7677) response. `SensorManager.requestSensorData` returned a fabricated empty `SensorData` for unregistered (remote) nodes and `ControlManager.sendControl` returned a simulated `true` — no XEP-0323/0325 IQ sent. The interop (`XmppInteropTest`, 5 tests) exercises connect/message/close only — it never logs in, so the interop pass did not validate authentication.

### Changes
- **STUB markers** (explicit, never implicit): `SaslAuthenticator` class + the four `authenticate*` methods + `processChallenge` javadoc (what is REAL — the RFC 6120 §7.2 PLAIN encoding + `<auth>` element generation; what is NOT — the exchange); `XmppClient.login()` javadoc (rides on the stub); `SensorManager`/`ControlManager` remote-path javadocs.
- **Stub-pinning tests renamed** (the http-proxy precedent — a test must not launder a stub): `testPlainAuthentication` → `testPlainAuthenticationStubSimulatesSuccess`, `testScramAuthentication` → `testScramAuthenticationStubSimulatesSuccess`, `testAnonymousAuthentication` → `testAnonymousAuthenticationStubSimulatesSuccess`, `testProcessChallenge` → `testProcessChallengeStubReturnsPlaceholder` (+ pins the placeholder shape), `testRequestSensorDataRemote` → `testRequestSensorDataRemoteStubReturnsSimulatedEmptyData`, `testSendControlRemote` → `testSendControlRemoteStubSimulatesSuccess`. `testGeneratePlainAuth`/`testGenerateAuthXml` pin the REAL parts and are unchanged.
- **Docs**: README features bullets (core auth + the two IoT extensions) carry the STUB caveat; COMPLIANCE.md §6.1 rows corrected (PLAIN ⚠️ Partial, SCRAM-SHA-1/256 ❌ Not implemented, mechanism row ⚠️ Partial) + the Limitations entry rewritten.

### Follow-up
Real SASL is a dedicated task (send `<auth>` over the transport seam, await `<success>`, then the bind IQ; SCRAM-SHA-256; server-side responses; replace the stub pins with real-path tests — self-started server or the prosody interop login). 9 demos call `login().join()` and ride on the simulation until then.

### Verification
- `:lego-flow-xmpp:test` — 292/292 (fresh XML; renamed tests + the new placeholder-shape assertion).

## 2026-12-30: Task #28 (follow-up) — README demo names converted to source-file links

the xmpp README's demo list now links each demo to its source file in the demos module (the category-parent README tables from the documentation-arc commit carry the same link format; the count/rot surface is zero — no test counts, no demo-count prose).

## 2026-12-30: doc/specs pin — reference specs pinned locally (task #48)

doc/specs: RFC 6120/6121/6122 (XMPP core + JIDs) + XEP-0323/0325/0347 (the IoT extensions the module implements) local copies. doc/specs/README.md documents the content with source URLs. README.md Documentation section + doc/COMPLIANCE.md now reference doc/specs (project-wide doc/specs rule, root AGENTS.md).
