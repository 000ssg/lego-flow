# Lego Flow — Usage Guide

How to use the framework at each level, and which entry point fits which
scenario. Companion to [README.md](../README.md) (what it is),
[doc/ARCHITECTURE.md](ARCHITECTURE.md) (how it is built), and each module's
own `doc/USAGE.md` (module-specific usage, scenarios, demos).

---

## The Three Usage Tiers

| Tier | Entry point | What you program against | When to use |
|------|------------|--------------------------|-------------|
| **1 — DP/DF pipeline** | `DP<I,O>` processors, `DF<T>` filters, `Service` lifecycles from `blocks`/`service` | Filter chains, `Context`, `State`, `Statistics`, scoped values (JEP 481) | The protocol is one stage in a data pipeline; you want uniform state/statistics and composition with other blocks |
| **2 — Protocol API** | Client/server classes of the protocol module | The protocol's own types (frames, sessions, exchanges) over a transport | You want the protocol directly, with full control of the protocol lifecycle |
| **3 — In-memory transport** | `InMemory*Transport` pairs (per module) | Identical protocol API, no sockets | Unit tests, prototyping, embedded use — never a production transport |

Tier 2 splits into two **transport branches** for the socket-dependent
modules (see below): the **service branch** (the service manager owns the
socket channels, non-blocking only — the project's canonical rule: protocol
implementations never touch `SocketChannel`/`Selector` directly) and the
**socket branch** (the client/server classes open blocking sockets
themselves, virtual-thread friendly).

### Branch status (measured, per the evidence gate)

The branch split is decided per module by the A/B evaluation rule in
[doc/plans/enforce_dpdf/PLAN.md](plans/enforce_dpdf/PLAN.md) (keep both only
on a sustained, measured performance/resource delta beyond the thresholds;
otherwise the service branch prevails and the socket branch is removed).
Decisions with measured numbers are logged in
[doc/plans/enforce_dpdf/WIP.md](plans/enforce_dpdf/WIP.md).

| Status | Modules |
|--------|---------|
| **Service-only** (no direct sockets in `src/main`) | messaging/{amqp, kafka, stomp, nats, mqtt, xmpp, wamp}, web/{http, http2, http3, web-services, http-proxy}, rpc/{grpc, graphql}, network/{common, cluster/*, telnet/{base, negotiation}, terminals/*}, media/common |
| **Both branches** (service = unified default; socket = measured high-rate alternative) | network/{ssh, dns, syslog, ftp, snmp, modbus, telnet/gateway}, database/{mysql, postgresql, redis}, email/{smtp, imap}, media/{rtsp, sip} |
| **Both branches, service = module default** (socket kept as measured alternative) | iot/{coap, upnp} |
| **Unified on service** (socket branch removed) | network/ldap |
| **Socket-only today** (UDP media transport; no service class) | media/rtp |

Dual API throughout: every public API from the `service` module upward
exposes sync + async (`CompletableFuture`) and procedural + functional
variants (see [README — Dual API Design](../README.md#dual-api-design)).

---

## Choosing a Tier

```mermaid
graph TD
    A[What am I building?] --> B{Protocol inside a<br/>data pipeline?}
    B -- yes --> C["Tier 1: DP/DF + Service<br/>statistics, state, scoped values"]
    B -- no --> D{Direct protocol<br/>control needed?}
    D -- yes --> E{Performance-critical<br/>high-rate loopback path?}
    E -- "yes, and the module's WIP.md shows keep-both" --> F[Tier 2 socket branch<br/>measured alternative]
    E -- "no, or service-only module" --> G[Tier 2 service branch<br/>canonical]
    D -- no --> H["Tier 3: in-memory transport<br/>tests / prototypes / embedded"]
```

Rules of thumb:

- **Default to the service branch.** It is the branch that carries the
  bounded-on-both-ways lifecycle, the manager's connection accounting, and
  the TLS data filter. Reach for the socket branch only where WIP.md
  records a keep-both decision with the measured delta (e.g. FTP: the
  service branch pays the manager's select poll on every short data
  connection — D-20).
- **Use Tier 3 for every unit test** — protocol logic is transport-agnostic
  by design; the in-memory pair exercises the exact same protocol API.
- **Compose, don't wrap**: when two protocols must talk (bridge,
  control+media), compose both modules' Tier-2 APIs in the application —
  see the composition scenarios below and their demos.

---

## Cross-Cutting Scenarios

| Scenario | How | Demo |
|----------|-----|------|
| Bridge two messaging protocols (MQTT ↔ CoAP) | Tier-2 APIs of both modules; bridge subscription feeds the other's resource/publish | `demos` `MqttCoapBridgeDemo` |
| Control session driving real media (RTSP + RTP) | RTSP Tier-2 client/server for control; RTP transport for the media flow; the PLAY/PAUSE state gates the media pump | `demos` `RtspRtpMediaDemo` |
| Full device discovery + control (UPnP/DLNA) | Service branch on a `ServiceGroup`-hosted SSDP; all protocol handlers (description/SCPD/content/SOAP/GENA) in one composite | `demos` `DlnaDiscoveryDemo` |
| Reliable delivery under loss (CoAP) | Service-branch client shape with the `CoapDatagramSink` seam — retransmission visible at the sink | `demos` `CoapReliabilityDemo` |
| Real-time transport + RTCP (RTP) | Paired UDP channels (even RTP port + RTCP), jitter-buffer receive, SR/RR exchange | `demos` `RtpUdpDemo` |
| Room/chat with roles (XMPP MUC) | `MucRoomManager` on the XMPP Tier-2 API | `demos` `MucRoomDemo` |
| Authenticated binary protocol (WAMP-CRA) | WAMP Tier-2 API + binary serializers (CBOR/MessagePack) | `demos` `WampAdvancedDemo` |
| Multi-node cluster (discovery, coordination, partition tolerance) | `network/cluster/*` service-only modules composed | `demos` cluster demos |

Every demo has a test in the `demos` module (783 tests, 185 files); the
demo list with benefit/drawback notes lives in [demos/README.md](../demos/README.md).

---

## Per-Module Usage

Each leaf module's `doc/USAGE.md` documents its tiers, the key entry
points, two or three short scenarios, and the demos that exercise it:

| Module | Usage |
|--------|-------|
| blocks | [blocks/doc/USAGE.md](../blocks/doc/USAGE.md) |
| service | [service/doc/USAGE.md](../service/doc/USAGE.md) |
| web (http, http2, http3, web-services, http-proxy) | `web/*/doc/USAGE.md` |
| messaging (amqp, kafka, mqtt, nats, stomp, wamp, xmpp) | `messaging/*/doc/USAGE.md` |
| network (common, dns, ftp, ldap, modbus, snmp, ssh, syslog) | `network/*/doc/USAGE.md` |
| telnet (base, negotiation, gateway) | `network/telnet/*/doc/USAGE.md` |
| terminals (10 leaves) | `network/terminals/*/doc/USAGE.md` |
| cluster (core, discovery) | `network/cluster/*/doc/USAGE.md` |
| email (common, smtp, imap) | `email/*/doc/USAGE.md` |
| database (mysql, postgresql, redis) | `database/*/doc/USAGE.md` |
| iot (coap, upnp) | `iot/*/doc/USAGE.md` |
| media (common, rtp, rtsp, sip) | `media/*/doc/USAGE.md` |
| auth (gssapi, http-auth/{core, basic-digest, oauth, spnego, sso}) | `auth/{gssapi,http-auth/*}/doc/USAGE.md` |
| rpc (grpc, graphql) | `rpc/*/doc/USAGE.md` |

---

## References

- [doc/plans/enforce_dpdf/PLAN.md](plans/enforce_dpdf/PLAN.md) — the DP/DF/service unification plan + decision rule
- [doc/plans/enforce_dpdf/WIP.md](plans/enforce_dpdf/WIP.md) — per-module A/B decisions with measured numbers
- [doc/AGENTS_test_patterns.md](AGENTS_test_patterns.md) — testing the tiers
- [doc/AGENTS_protocol_accuracy.md](AGENTS_protocol_accuracy.md) — protocol-level usage discipline
- [doc/COMPARISON.md](COMPARISON.md) — DP/DF design comparison with alternatives
