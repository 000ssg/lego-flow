# Demos Module — Requirements Evolution

## Module Timeline Overview

- **Start Date**: 2026-07-28 (Quick Wins commit moved demos from protocol modules)
- **Purpose**: Protocol demonstration and example code, separated from production library sources

---

## Quick Wins Commit — Cleanup Ephemeral Files, Configure Maven Parallelism, Consolidate AGENTS.md

### Original Request
> "Apply improvements from the proposal document including MT-2 (move demo code from main sources to test/demo module)."

### Reformulated Requirements

1. Move all demo packages from protocol modules into a dedicated demos module
2. Exclude demos module from Maven install/deploy lifecycle
3. Update imports in moved files to reflect new package paths
4. Consolidate AGENTS.md files across the project

### Final Design Decisions

- **Single demos module**: `lego-flow-demos` aggregates all demo code from protocol modules
- **Excluded from publish lifecycle**: maven-install-plugin and maven-deploy-plugin configured with `<skip>true</skip>`
- **No test scope**: Demos remain in main sources (not test) because they are reference implementations, not tests

### Implementation Details

- `demos/pom.xml`: Maven module excluded from install/deploy
- Demo classes moved from per-module demo packages into demos module
- Cross-references updated to point to new package structure

### Test Coverage

- **0 unit tests** (demo module — contains reference implementations, not test assertions)

---

## 2026-12-13: UPnP composite demo rewritten on the completed module + legacy demo port/URL fixes

### Request

The standing request: "for upnp composite approach should be demonstrated when
comprehensive set of protocol handlers is configured and used using service
groups" — and (after the stub audit) no hidden "delayed" items, real wire
behavior only.

### Changes

- **`DlnaDiscoveryDemo` rewritten** — the composite now runs the whole
  handler set on the production wire path with the SSDP endpoint driven by
  a single `ServiceGroup` (the `SsdpService(NetworkInterface, ServiceGroup)`
  service branch): the two devices (`MediaServerDevice` +
  `MediaRendererDevice`) start their own `UpnpDeviceHttpServer` hosts
  (description, SCPD, content bytes, SOAP control, GENA event endpoints),
  advertise over the injected group-hosted SSDP, and are discovered by a
  real `ControlPoint` over multicast. The run: SOAP browse (root + Music),
  the DIDL `<res>` URL fetched over the wire and verified against the stored
  payload, `subscribeTransportEvents` (real GENA SUBSCRIBE to the device's
  AVTransport + RenderingControl event endpoints) with wire Play/SetVolume
  arriving back as `PlayStarted`/`VolumeChanged`, then `device.stop()`
  BYE-BYEs and control-point removal. Replaced the earlier WIP rig: the
  hand-rolled TCP HTTP host (with its double-read request bug class and
  TRACE output), the manual SSDP identity registration, and the
  "GENA is client-only" disclaimer (now false — both directions run on the
  wire).
- **Legacy UPnP demos: ephemeral ports + real content URLs** — the devices
  now bind a real host in `start()`, so the fixed 8200/8300 ports collided
  across demo test classes in one JVM (31 BindException failures).
  `SimpleMediaServerDemo`, `SimpleMediaRendererDemo`, `mcc/MediaControlCenterApp`
  (main) and `mcc/MediaControlCenterTest`, `mcc/ContentTreeModelTest`
  (tests) now use `setHttpPort(0)`, and the hand-rolled
  `/content/*` resource URLs (served by nothing) are gone — content items
  use `addContent(item, payload)` and the device assigns the real
  `/media/<id>` URL, so every res URL in a Browse result is served.
- **`DlnaDiscoveryDemoTest`** updated to the new `Results` (content bytes +
  GENA event assertions; the in-process `playbackEventReceived`/`byebyeSent`
  fields replaced by `transportEventReceived`/`volumeEventReceived` over the
  wire).

### Verification

- `:demos:test` 772/0 (the 83 UPnP demo tests included: discovery, browse,
  content bytes, GENA both directions, byebye, and the in-process demos).


## 2026-12-13: CoAP reliability demo — CON retransmission under injected loss

### Summary

New `ssg.legoflow.coap.demo.CoapReliabilityDemo` (+ `CoapReliabilityDemoTest`) covers the
RFC 7252 §4.2 reliable-delivery contract the earlier CoAP demos did not exercise:
client-side CON retransmission with exponential backoff under injected loss, and the
bounded-failure contract (a silent server fails the request after the retransmit budget
instead of hanging).

- Both scenarios run the **service-branch client shape** — `CoapClient(config, sink)`
  + `onDatagram(ByteBuffer)` fed from a receive vthread — so the loss injection wraps the
  `CoapDatagramSink` seam (the same seam the DP/DF branch passes a manager-driven channel
  into), with the datagrams going over a real loopback `DatagramChannel` to an in-house
  `CoapServer` on an ephemeral UDP port (`withPort(0)` + `getPort()`).
- **Scenario 1 (recovery)**: the sink drops the first two datagrams of a GET; the client's
  retransmit loop (initial send + retransmit after each ACK timeout, doubling per attempt)
  delivers the third datagram, the server's piggybacked ACK completes the request, and the
  payload arrives — exactly 3 sent / 2 dropped.
- **Scenario 2 (bounded failure)**: the sink drops every datagram; the request fails with
  `IOException "Request timed out after N retransmissions"` at ~1.4 s (200 ms demo-scale
  ACK timeout, budget 2) — bounded, never a hang.
- Demo-scale budgets (200 ms / 2 retransmits) keep the demo fast; the module E2E pins the
  same contract at the RFC budgets.
- JDK 25 API: `DatagramChannel.receive(ByteBuffer)` returns the peer `SocketAddress`
  (`null` = none), not the byte count — the receive vthread follows the module's own
  `CoapClient.receiveLoop` idiom (`source == null` → continue).

### Verification

- `:demos:test` 773/0 (772 + the new `CoapReliabilityDemoTest`).


## 2026-12-13: RTP/RTCP over real UDP demo — paired ports, jitter-buffer receive path, SR/RR exchange

### Summary

New `ssg.legoflow.media.rtp.demo.RtpUdpDemo` (+ `RtpUdpDemoTest`) wires the
rtp module's transport layer through a real UDP round trip — the earlier
`DemoRtpAll` covered the codecs, jitter buffer, and session state in isolation.

- Two loopback peers, each with an `RtpTransport.bind` on a free EVEN port
  pair (RTP + RTCP = +1 per RFC 3550 §11; port-0 cannot be used because the
  RTCP channel would bind port 1, so a single-port probe + re-roll on
  `BindException` allocates the pair).
- **RTP**: the sender transmits 50 media packets (`RtpPacket.of`, PT 96,
  incrementing seq/timestamp); the peer's `RtpReceiver` vthread decodes,
  runs the SSRC collision check, registers the remote participant in the
  session, inserts into the `JitterBuffer`, and hands accepted packets to
  the consumer — all 50 arrive with undamaged payloads, and the receiving
  session holds a participant for the sender's SSRC.
- **RTCP**: the sender emits an SR (true send counters) on the RTCP channel;
  the receiver answers with an RR whose `ReceptionReport` is built from its
  actual participant statistics (zero cumulative loss on loopback, highest
  sequence = last packet). Each peer runs a decode vthread on its own RTCP
  channel.
- Latches run the D-38 30 s scale; class backstop 120 s.

### Verification

- `RtpUdpDemoTest` green on three consecutive runs (UDP loopback + port
  re-roll checked for flakiness).


## 2026-12-13: XMPP MUC demo — XEP-0045 room join, messages, nick/role/affiliation, leave

### Summary

New `ssg.legoflow.xmpp.demo.MucRoomDemo` (+ `MucRoomDemoTest`) demonstrates the
XEP-0045 Multi-User Chat surface the xmpp module implements in `MucRoomManager`
— the module's own AGENTS.md already listed a MUC demo among the demo
applications, but none existed (the earlier `DemoXmppAll` covers messaging,
presence, roster, the IoT extensions, and PubSub).

- **Join/leave** — `join` registers the local user as the room's local occupant;
  `leave` removes the local occupant (under the changed nick) and un-joins.
- **Inbound occupants** — `handleOccupantJoin` for two simulated occupants
  (bob, carol); the occupant listener sees them.
- **Groupchat messages** — one sent via `sendMessage`, one inbound via
  `handleMessage`; both are delivered to the message listener and recorded in
  the room.
- **Nick/role/affiliation** — `changeNick` (local), `setRole` (carol →
  MODERATOR), `setAffiliation` (bob → MEMBER) — all verified against the room
  state.
- **Join presence** — the generated join presence XML carries the XEP-0045
  namespace and the full `room/nick` JID.

### Verification

- `MucRoomDemoTest` green (two consecutive runs).


## 2026-12-13: WAMP advanced-profile demo — WAMP-CRA auth + CBOR/MessagePack serializers

### Summary

New `ssg.legoflow.wamp.demo.base.WampAdvancedDemo` (+ `WampAdvancedDemoTest`)
covers the WAMP advanced-profile surface the earlier wamp demos (JSON
transport, base roles) did not exercise:

- **WAMP-CRA authentication** (`WampCraAuth`) — the challenge → sign →
  verify exchange: the generated challenge carries the auth identity and
  method, the HMAC-SHA256 signature verifies with the correct secret and
  is rejected with the wrong one.
- **Binary serializers** — the CHALLENGE and AUTHENTICATE wire messages
  round-trip (serialize → deserialize) through BOTH `WampCborSerializer`
  (wamp.2.cbor) and `WampMessagePackSerializer` (wamp.2.msgpack), with the
  type, auth method, challenge, and signature fields verified; the factory's
  subprotocol surface (two binary subprotocols) is asserted.
- Note: the shared binary base class (`WampBinarySerializer`) is
  package-private in the module — the demo drives the two public concrete
  serializers through their public method pairs.

### Verification

- `WampAdvancedDemoTest` green.


## 2026-12-13: TN3270/TN5250 terminal demos — the two mainframe leaves without demos

### Summary

New `TN3270Demo` (+ `TN3270DemoTest`, 3 tests) and `TN5250Demo` (+
`TN5250DemoTest`, 2 tests) in the demos module — every terminals leaf had a
demo except the two mainframe emulators (the VT52 pattern: static
`demonstrate()` + `main()` + a test class asserting the demo behavior).

- **TN3270** (RFC 1576): raw text mode, and the field-structured 3270 data
  stream — a 32-byte keyboard area (PF1) + one field record (length byte +
  2 attribute bytes + field data) parsed by `TN3270DataStreamParser` and
  applied to the screen; the virtual key map (`keyCode`/`keyName`/
  `isFunctionKey`) is demonstrated.
- **TN5250**: text mode with CR/LF cursor motion, and the 5250 field
  attributes (emphasis, blank/full) written onto the `TN5250Screen` model
  with `attrAt` verification.
- `demos/build.gradle.kts` + `demos/pom.xml`: the `lego-flow-tn3270` and
  `lego-flow-tn5250` dependencies were missing (the other eight terminal
  modules were declared) — added to both build files.

### Verification

- `TN3270DemoTest` + `TN5250DemoTest` green; `:demos:test` 781/0.

## 2026-12-13: Multi-protocol composition demos — MQTT↔CoAP bridge + RTSP control / RTP media

### Summary

Two cross-protocol composition demos (plus their tests) demonstrate the
multi-protocol deployment shape the single-protocol demos leave uncovered,
each with benefit/drawback notes in the README:

- `ssg.legoflow.demos.bridge.MqttCoapBridgeDemo` — an MQTT ↔ CoAP bridge in
  both directions: the sensor publishes `23.5` on `sensors/temp` through the
  in-house `MqttBroker` (in-memory transport pairs), the bridge's
  subscription feeds a CoAP resource, and a CoAP client reads it over real
  loopback UDP (read direction); a CoAP PUT `24.1` to `/temperature` is
  published by the bridge onto `sensors/command` and received by an actuator
  client (write direction). Benefit: each protocol stays native on its side —
  no protocol translation on the media path, MQTT QoS/retained semantics
  preserved. Drawback: a second hop and a stateful topic ↔ resource mapping
  that must be maintained.
- `ssg.legoflow.demos.media.RtspRtpMediaDemo` — an RTSP control session
  (real `RtspServer` + `RtspClient`: SDP over DESCRIBE, transport negotiation
  over SETUP, the PLAY/PAUSE/TEARDOWN state machine) drives a real RTP media
  flow (RFC 3550): the "server" side sends 25 RTP packets per PLAY phase on a
  real loopback UDP port pair (even-port probe + re-roll, RTCP on +1) and the
  client's `RtpReceiver` decodes them through the jitter buffer. The RTP
  sequence counter continues across the paused interval — restarting it at 0
  makes the jitter buffer flag every phase-2 packet as a duplicate of the
  still-buffered phase-1 packets. Benefit: the control channel (TCP, session
  state) and the media channel (UDP, no head-of-line blocking) stay separate
  and each module remains reusable alone. Drawback: two transports and two
  negotiated port pairs, plus the demo-side media pump that stands in for a
  real encoder.

The RTSP composite exposed a stub in the protocol module (committed with
`media/rtsp`): `RtspServer.handleDescribe` returned the SDP **model's**
`toString()` instead of serialized SDP on the wire; it now uses media-common's
`SdpWriter`. The same rtpmap gap affected the SDPs served by the demos' RTSP
fixture and the module's test fixture — the writer serializes media
attributes from the attribute list, and the raw `MediaDescription`
constructor does not emit one from the typed `rtpMaps` entry, so those
attribute lists now carry an explicit `rtpmap` entry; the new composite's
media source uses the documented `SessionBuilder`/`MediaBuilder` path
(`MediaBuilder.rtpMap()` emits the attribute automatically).

### Verification

- `:demos:test` 783/0 across 185 test files (781 + `MqttCoapBridgeDemoTest`
  + `RtspRtpMediaDemoTest`); the RTSP demo tests (`StreamingServerDemoTest`,
  `DemoRtspAllTest`) stay green after the fixture SDP change.

## 2026-12-16: DlnaDiscoveryDemoTest environment gates (CI run 134111499609)

### Background
CI run 134111499609 (the first labelled PR run on the windows/macOS agents) failed `DlnaDiscoveryDemoTest` on both platforms for environment reasons, not demo defects: on windows the demo's `SsdpService` construction hit `UnsupportedOperationException: 'SO_REUSEPORT' not supported` (the Windows JDK does not expose the option — the demo runs two or more co-located :1900 services); on macOS the demo's first multicast SEND threw `NoRouteToHostException` (the agent exposed a multicast-capable interface but had no multicast route). The test's existing gate covered only interface presence.

### Changes
- **`DlnaDiscoveryDemoTest`** — the gate now mirrors the upnp module's L3 E2E contract (the `SsdpMulticastEnv` helper's logic, inlined because the demos module cannot reference upnp's test sources): a `SO_REUSEPORT` capability probe (skip where the JDK rejects the option) and a one-datagram multicast-EGRESS probe on the demo's own `findMulticastInterface()` (skip where the :1900 bind or the group send is refused). The interface-presence assumption is unchanged. The production-side resilience for the REUSEPORT option itself is in `iot/upnp` (see below).

### Verification
- `:demos:test --tests "*DlnaDiscoveryDemoTest"` — 1/0 locally (macOS, multicast available — the gates pass and the full composite runs).

- REFERENCES: `iot/upnp/doc/REQUIREMENTS.md` (2026-12-16 entry) — the production SO_REUSEPORT resilience + the `SsdpMulticastEnv` helper this gate mirrors.

## 2026-12-17: Documentation re-scope (root AGENTS.md "Documentation Scoping")

- `AGENTS.md` — volatile per-commit info removed (the CI-run ID in the UPnP composite environment-gate line); run history in this document.

## 2026-12-18: docs — code-vs-doc verification sweep

- `AGENTS.md` — the RTSP composite note: `SdpWriter` lives in `media/common` (`ssg.legoflow.media.common.codec`), not `media/rtsp`.

## 2026-12-22: interops-ext — UdpMulticastService name constructor + unique names in UdpMulticastDemoTest (CI 138096960490, part a)

### Background
CI run 138096960490 failed `:demos:test` on `UdpMulticastDemoTest.testMultipleReceiversInGroup`: the 2026-12-22 SelectableChannelManager collision guard (service/doc/REQUIREMENTS.md, the kafka-txn-hang fix — fail fast instead of silently cross-wiring same-name services' event pipelines) fired, because `UdpMulticastService`'s no-arg constructor hardcodes the descriptor name "udp-multicast" and the test creates two concurrent instances under it. First CI run of the guard — the last local full `./gradlew test` predated the guard commit, so the collision never surfaced locally.

### Changes
- **`UdpMulticastService`** — new `UdpMulticastService(String name)` constructor (the no-arg form delegates with the default name); the javadoc pins the 1:1 name contract: two CONCURRENT instances under one name are a collision the channel manager rejects (same-named services cross-wire their event pipelines).
- **`UdpMulticastDemoTest.testMultipleReceiversInGroup`** — the two receivers now use `"udp-multicast-r1"` / `"udp-multicast-r2"` (the other two tests use single instances — unchanged).

### Verification
- `:demos:test` — UdpMulticastDemoTest 3/3 (result XML), full `./gradlew test` green (249 tasks).

## 2026-12-24: interops-ext — AuthenticatedClientServerDemo (the http add-ons coupled with the http core on real sockets) + the stale RTP collision assertion

### User directive
The http-related functionality (http-proxy, http-auth) is supposed to extend the http core — where the coupling is missing it must be demoed AND interop-tested. The socket-coupling demo below is the demos-module half of that directive (the interop half: interop-tests/doc/REQUIREMENTS.md, 2026-12-24).

### Changes
- **`ssg.legoflow.http.demo.multi.AuthenticatedClientServerDemo`** (new) — lego `HttpClient` (real socket transport) ↔ lego `HttpServerHost` + `AuthMiddleware` + `BasicAuthScheme` (401 + `WWW-Authenticate: Basic` challenge, authenticated 200, wrong-password 401, excluded-path 200), then the same authed origin behind a lego `ForwardProxyServer` with Basic proxy auth (407 + `Proxy-Authenticate` challenge, proxy-passed origin 401, full chain 200 with BOTH credential pairs — the proxy forwards the end-to-end `Authorization` header untouched). All 7 scenarios on loopback TCP; `Results` record; `main()` for manual runs.
- **`AuthenticatedClientServerDemoTest`** (new) — asserts all 7 scenarios.
- **`DemoRtpAll.demoRtpSession`** (fixed, pre-existing defect) — the collision-resolution assertion `newSsrc != session.localSsrc()` could never hold after the RtpSession contract change (resolveCollision REPLACES the local participant and adopts the new SSRC immediately — media/rtp, 2026-12-24 #26/#39 work). Verified pre-existing on pristine HEAD (be7747c7) in a throwaway git worktree before fixing. The demo now asserts the real contract: the candidate differs from the old local SSRC AND is adopted (`newSsrc == session.localSsrc()`).

### Verification
- `:demos:test` 784/784 (was 783), all result XMLs reconciled.

## 2026-12-30: Documentation audit (task #27, S2) — dropped the drifted Table of Contents from doc/REQUIREMENTS.md

The TOC blocks had drifted from the actual heading order (the root README's
carried the same defect and was fixed in the same arc); append-only history
and all commit entries are unchanged. S2 also removed the stale
`Total Tests` header lines from the same files' headers (the count lives in
the module README's Tests badge — the Documentation Scoping rule).
