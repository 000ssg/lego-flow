
# demos — Module-Specific Notes

> **Project-wide conventions**: See [root AGENTS.md](../AGENTS.md) for requirements documentation, architecture practices, git commit rules, coding conventions, testing practices, JDK 25 features, and dual API design.
>
> This file only covers module-specific details not covered by the root guide.

## Module Purpose

The `demos` module contains end-to-end integration demos exercising cross-module scenarios. Demos validate that multiple protocol modules work together in realistic deployments.

## Demo Convention

**All protocol module demos live in this central `demos` module, not in individual modules.**

### Directory Structure
Demos are organized by protocol area using sub-packages that mirror the source module paths:

```
- demos/
    - src/main/java/ssg/legoflow/
    - blocks/demo/ — blocks module demos
    - database/redis/demo/ — redis module demos
    - ftp/demo/ — ftp module demos
    - network/
        - terminals/base/demo/ — terminals-base demos
        - terminals/vt52/demo/ — VT52 terminal demos
        - terminals/vt100/demo/ — VT100 terminal demos
        - terminals/... — all terminal type demos
        - telnet/base/demo/ — telnet-base demos
        - telnet/gateway/demo/ — telnet-gateway demos
    - ...
    - src/test/java/ssg/legoflow/ — mirrored test packages
```

### Rules
1. **Never place demo classes inside individual protocol modules** — demos belong in `demos/` only
2. **Package names mirror the source module** — e.g., `ssg.legoflow.network.terminals.vt100.demo`
3. **Each demo has a main class and a test class** — `TerminalDemo.java` and `TerminalDemoTest.java`
4. **Demo tests use Given/When/Then style** and follow project test conventions (AssertJ, no Thread.sleep)
5. **No demo class should be committed to individual module `src/main/java/*/demo/`** — use `demos/` instead

### Dependencies
Add new module dependencies to `demos/build.gradle.kts` in the appropriate category section.

## Demo Categories

| Category | Description |
|----------|-------------|
| Cluster | Multi-node clustering (partition tolerance, cache coherence, leader election) |
| Messaging | Cross-protocol messaging (NATS, Kafka, AMQP, MQTT) |
| HTTP | Server-client integration, load balancing, sticky sessions |
| Protocol | Protocol-specific demos (SIP, RTP, DNS, Redis, Terminals, Telnet) |
| Database | Redis, PostgreSQL, MySQL demos |
| Auth | GSSAPI, OAuth, SSO demos |

## Key Notes

- **No COMPLIANCE.md required** — Demos validate integration, not spec compliance
- **Test coverage** — Demo tests verify multi-module scenarios
- **Test count** — 783 tests (185 files)
- **UPnP composite** — `ssg.legoflow.upnp.demo.DlnaDiscoveryDemo` runs the full UPnP handler set on the production wire path with the device-side SSDP driven by a `ServiceGroup` (service branch): both devices host their own HTTP endpoints (description/SCPD/content/SOAP/GENA), advertise over the group-hosted SSDP, and are driven by a real `ControlPoint` (browse, content bytes from the DIDL res URL, GENA subscribe → Play/SetVolume → NOTIFY, BYE-BYE departure). Legacy UPnP demos use EPHEMERAL device ports (`setHttpPort(0)`) — the devices bind a real host in `start()`, and fixed ports collide across demo classes in one JVM; content items use `addContent(item, payload)` so every res URL is served at `/media/<id>`. `DlnaDiscoveryDemoTest` is environment-gated per the upnp module's L3 E2E contract (the `SsdpMulticastEnv` logic, inlined — the demos module cannot reference upnp's test sources): SKIPPED, not failed, where no multicast-capable IPv4 interface exists, where the JDK does not expose SO_REUSEPORT (the Windows JDK — the demo runs two or more co-located :1900 services), or where the one-datagram multicast-egress probe fails (no multicast route — run 134111499609)
- **Mainframe terminals** — `TN3270Demo` (raw mode + field-structured data stream: keyboard area + length/attribute field records + virtual key map) and `TN5250Demo` (text + CR/LF cursor motion + 5250 field attributes) — the two terminal leaves that had no demo
- **WAMP advanced profile** — `ssg.legoflow.wamp.demo.base.WampAdvancedDemo` runs WAMP-CRA (challenge/sign/verify — correct secret verifies, wrong secret rejected) and round-trips the CHALLENGE/AUTHENTICATE wire messages through the CBOR + MessagePack binary serializers
- **XMPP MUC** — `ssg.legoflow.xmpp.demo.MucRoomDemo` drives `MucRoomManager` (XEP-0045): join/leave, inbound occupant tracking, groupchat message listener delivery, nick change, moderator role + affiliation updates, generated join presence
- **RTP/RTCP over UDP** — `ssg.legoflow.media.rtp.demo.RtpUdpDemo` runs two loopback peers over `RtpTransport`'s paired UDP channels (even RTP port + RTCP +1, free-port re-roll allocation): 50 RTP packets through the `RtpReceiver` decode → collision check → jitter-buffer path with session participant registration, then the SR/RR RTCP exchange over the RTCP channel
- **CoAP reliability** — `ssg.legoflow.coap.demo.CoapReliabilityDemo` runs the RFC 7252 §4.2 retransmit loop under injected loss at the `CoapDatagramSink` seam (service-branch client shape: `CoapClient(config, sink)` + `onDatagram` fed by a receive vthread) — recovery after 2 dropped datagrams, and bounded failure (the "timed out after N retransmissions" `IOException`, never a hang) when the budget is exhausted
- **Multi-protocol compositions** — `ssg.legoflow.demos.bridge.MqttCoapBridgeDemo` (MQTT ↔ CoAP bridge, both directions: in-house `MqttBroker` + in-memory client pairs on one side, in-house `CoapServer` on loopback UDP on the other) and `ssg.legoflow.demos.media.RtspRtpMediaDemo` (a real RTSP control session driving a real RTP media flow — 25 packets per PLAY phase, the sequence counter continuing across the paused interval so the jitter buffer does not flag phase-2 packets as duplicates). Benefit/drawback notes live in the README; the RTSP composite's SDP assertions are what exposed the `RtspServer` DESCRIBE model-`toString()` stub (fixed with `SdpWriter` in `media/rtsp`)
- **Flaky tests** — Some demos depend on timing (network, CoAP). CoAP demo tests build their client with a loopback-tuned retransmission profile (`CoapClientConfig` ackTimeout 500ms, maxRetransmit 3) instead of the RFC 7252 public-network defaults, and wrap requests in a small retry helper — a starved loopback receive thread under full-suite load must not hang a request for the full ~62s default budget
- **No source code published** — Demos are development/test assets, not library code
