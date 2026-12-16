# iot / upnp — Module-Specific Notes

> **Project-wide conventions**: See [root AGENTS.md](../../AGENTS.md) for requirements documentation, architecture practices, git commit rules, coding conventions, testing practices, JDK 25 features, and dual API design.
>
> This file only covers module-specific details not covered by the root guide.


## Module Purpose

The `upnp` module implements UPnP Device Architecture (UDA) and DLNA guidelines for device discovery, media sharing, and playback control on local networks. It builds on `service` (UDP/multicast), `http` (server/descriptions), and `web-services` (XML endpoints).

## Key Interfaces

- `ControlPoint` — orchestrates discovery, description, invocation, and event subscription
- `ContentDirectory` — Browse/Search with DIDL-Lite XML responses
- `AVTransport` — playback control with state machine
- `RenderingControl` — volume and mute control
- `SsdpDiscovery` — multicast M-SEARCH and NOTIFY handling (single and multi-interface)
- `MultiInterfaceSsdpService` — aggregates SSDP discovery across multiple network interfaces
- `SsdpService` — the branch-agnostic SSDP core (device cache, registered device identities, the M-SEARCH → 200 OK responder, max-age expiry maintenance); the `SsdpDatagramSink` seam makes it branch-neutral; `forManagedChannel` is the unstarted service-branch factory
- `SsdpServiceService` — DP/DF/service-branch SSDP endpoint: manager-driven `MulticastDataChannel` on fixed wildcard:1900 (SO_REUSEADDR + SO_REUSEPORT where the platform exposes the option — the Windows JDK does not: a single service binds with SO_REUSEADDR alone), group join per interface, sink = `UdpDataChannel::sendTo`, `SsdpChannelHandler` reused
- `SsdpChannelHandler` — the shared `DatagramHandler` (both branches): decodes UTF-8, parses `SsdpMessage`, feeds `SsdpService.processMessage()`
- `SoapClient` / `SoapEndpoint` — SOAP action invocation
- `GenaSubscription` — event subscription lifecycle
- `GenaEventServer` — server-side GENA: per-service-endpoint SUBSCRIBE/UNSUBSCRIBE handling (SID issue/renew, 412 on unknown SID) + HTTP NOTIFY delivery with per-subscription monotonic SEQ
- `UpnpDeviceHttpServer` — the device-side HTTP host: static GET resources (description, SCPD, content bytes), SOAP control dispatch with UPnP fault mapping, raw GENA verb routing; the host behind `MediaServerDevice`/`MediaRendererDevice`

## Package Breakdown

| Package | Purpose |
|---------|---------|
| `ssdp` | SSDP multicast discovery: M-SEARCH requests, NOTIFY advertisements, device cache with expiry, multi-interface support via `MultiInterfaceSsdpService` |
| `ssdp.service` | Service-branch endpoint: `SsdpServiceService` (the module default) |
| `device` | Device description model: UDN, device type URNs, service type URNs, SCPD parsing; the device-side HTTP host (`UpnpDeviceHttpServer`) |
| `soap` | SOAP 1.1 envelope construction, action dispatch, fault parsing, XML namespaces |
| `gena` | GENA eventing both directions: client SUBSCRIBE/UNSUBSCRIBE + NOTIFY callback handling (`GenaSubscriber`), server-side event endpoint + NOTIFY delivery (`GenaEventServer`), SID management |
| `dlna` | DLNA profiles (DLNA.ORG_PN), protocolInfo parsing, media format capabilities |
| `mediaserver` | Media server device: ContentDirectory provider, ConnectionManager, DIDL-Lite generation, content storage + byte serving, device host + SSDP advertising (incl. on-demand `reAdvertise()`) + GENA publish on library changes |
| `mediarenderer` | Media renderer device: AVTransport state machine, RenderingControl channel management, device host + SSDP advertising + GENA publish on playback/volume changes |
| `controlpoint` | Control point: device discovery flow, description cache, action invocation helpers, subscription lifecycle |

Demo applications (`SimpleMediaServerDemo`, `SimpleMediaRendererDemo`, `MediaControllerDemo`, `DlnaPlayerDemo`, `MultiRoomDemo`, plus the `mcc`/`mccweb` Media Control Center apps) live in the top-level `demos` module (`ssg.legoflow.upnp.demo`), not in this module.

## UPnP-Specific Coding Conventions

### Transport Branches (D-32: service prevails as the default, keep the socket alternative)
- **One core, two datagram paths**: `SsdpService` is branch-agnostic at the MESSAGE level; the seam is `SsdpDatagramSink` (`send(ByteBuffer, SocketAddress)`). The socket branch feeds/uses its own `DatagramChannel` (blocking receive vthread), the service branch feeds the manager-driven `MulticastDataChannel` (`onDatagram` + `sendTo`). Never duplicate protocol logic per branch.
- **SSDP pins its port**: 239.255.255.250:1900, no port-0 option — a service binds the fixed port with SO_REUSEADDR + SO_REUSEPORT (two or more services per host) and joins the group on its configured interface (loopback ON — local discovery/E2E depends on it). SO_REUSEPORT is set **best-effort** in both branches (run 134111499609: the Windows JDK does not expose the option — `UnsupportedOperationException`): there a single service still binds with SO_REUSEADDR alone, and a second co-located service gets a `BindException` — the honest "the environment cannot host two" signal.
- **Managed (service-branch) cores run unstarted**: `SsdpService.forManagedChannel` + `startMaintenance()` (the expiry-purge half of `start()`); a managed `start()` throws; `close()` is channel-null-tolerant.
- **The M-SEARCH responder is in the shared core** (UDA §1.5.2): register a `DeviceIdentity` (location/NT/USN/server/maxAge) and the core answers matching searches (`ssdp:all`/NT/USN) with a 200 OK unicast to the request source; a core with no identities answers nothing. `SsdpEvent.SearchReceived` surfaces received M-SEARCHes.
- **Kernel constraint (probed, macOS)**: a local unicast to (hostIp, 1900) reaches ONE of the co-located :1900 sockets — a same-host M-SEARCH *response* round trip is not L3-testable (kernel delivery, not a branch property); the E2E asserts the request leg (group delivery reaches every joined :1900 socket), the 200 OK logic is L1 (recording sink).
- **Why both / who is the default**: the firehose A/B (`TransportEvaluationTest`, tag `transport-eval` — 500 unique-USN NOTIFY × 5 runs × 3 passes) measured the socket branch +6.3/+8.9/+13.2 % in saturation throughput in every pass (zero-thread-hop blocking receive vs selector→drain→onDatagram) with p50/p99 tied; SSDP steady state is low-rate (a few NOTIFY/s, M-SEARCH bounded by MX), so the service branch is the module default and the socket branch is the high-rate alternative.
- **Multi-interface**: socket branch = `MultiInterfaceSsdpService` (aggregated per-interface cores); service branch = N single-interface `SsdpServiceService` on the same manager. `ControlPoint` stays on the socket branch (public-API scope).

### XML Namespaces
- Device descriptions: `urn:schemas-upnp-org:device-1-0`
- Service descriptions (SCPD): `urn:schemas-upnp-org:service-1-0`
- SOAP envelopes: `http://schemas.xmlsoap.org/soap/envelope/`
- DIDL-Lite: `urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/`
- Dublin Core: `http://purl.org/dc/elements/1.1/`
- UPnP metadata: `urn:schemas-upnp-org:metadata-1-0/upnp/`

### Standard URNs
- `urn:schemas-upnp-org:device:MediaServer:1`
- `urn:schemas-upnp-org:device:MediaRenderer:1`
- `urn:schemas-upnp-org:service:ContentDirectory:1`
- `urn:schemas-upnp-org:service:AVTransport:1`
- `urn:schemas-upnp-org:service:RenderingControl:1`
- `urn:schemas-upnp-org:service:ConnectionManager:1`

### DIDL-Lite Conventions
- Items have `<res>` elements with protocolInfo attributes
- protocolInfo format: `http-get:*:audio/mpeg:DLNA.ORG_PN=MP3`
- Containers have `childCount` attribute and `@parentID` reference
- Use `dc:title`, `upnp:class`, `dc:creator` for metadata

### State Machine (AVTransport)
- States: `NO_MEDIA_PRESENT`, `STOPPED`, `PLAYING`, `PAUSED_PLAYBACK`, `TRANSITIONING`
- Transitions: SetAVTransportURI -> STOPPED, Play -> PLAYING, Pause -> PAUSED_PLAYBACK, Stop -> STOPPED
- `TransportState` is a sealed interface with pattern matching

## Testing Practices

- Unit tests for each protocol layer (SSDP, SOAP, GENA) independently
- Integration tests that compose multiple layers (control point -> SSDP -> description -> SOAP)
- Demo functional tests exercising complete workflows (discover -> browse -> play)
- Most tests use in-memory or loopback transports; the L3 `SsdpServiceBranchE2ETest` uses REAL multicast loopback (skipped where the environment cannot run it)
- DIDL-Lite XML round-trip tests: generate -> parse -> verify
- AVTransport state machine tests: verify all valid/invalid transitions
- GENA subscription lifecycle tests: subscribe -> notify -> renew -> unsubscribe
- L1 service branch: `SsdpServiceServiceTest` (builder surface, build-time core, pre-connect state); `SsdpServiceTest.ManagedCore` (managed start() refusal, maintenance CAS, sink seam, 200 OK through a recording sink — match/construction/unicast target, early re-advertisement of a registered identity, re-registration replacing the refresh task)
- L3 E2E: `SsdpServiceBranchE2ETest` — two `SsdpServiceService` endpoints on the same host (fixed :1900) over REAL multicast on the manager datapath (NOTIFY alive/byebye, M-SEARCH request delivery, non-matching-ST silence, strict double-disconnect); unique-per-run NT/USN so the LAN's real UPnP stack cannot answer for us; skipped where the environment cannot run it (no multicast IPv4 interface, SO_REUSEPORT unsupported — the Windows JDK, a :1900 bind/group-join refusal, or no multicast route). The gates run in ALL THREE L3 E2E suites (and the demos `DlnaDiscoveryDemoTest`, inlined) through the shared `SsdpMulticastEnv` helper: `reusePortSupported()` (the setOption capability probe) + `assumeMulticastEgress(iface)` (bind :1900, one probe datagram to the group — the send-side case the setup gate cannot see, run 130410383915/134111499609). **Window recovery is driven, not left to the M-SEARCH leg** (CI 134593700627): the in-window M-SEARCH 200-OK answer is an unsolicited same-host unicast to (hostIp,1900) that the kernel delivers to ONE of the co-located :1900 sockets (SO_REUSEPORT receive-side hashing on Linux; probed on macOS), so a window in which every group NOTIFY is dropped starves for the FULL latch budget regardless of scale — the discovery-latch tests drive a per-test 5 s periodic re-announce on the RELIABLE group-delivery NOTIFY leg (cancelled before any byebye/removal assertion, with a stabilization where a late re-announce can land under it)
- L3 E2E (socket branch): `ControlPointSsdpE2ETest` — a device-side `SsdpService` (NOTIFY alive/byebye, M-SEARCH) and a `ControlPoint(iface)` on the same host over REAL multicast, with the description XML fetched over loopback HTTP: the whole discovery pipeline (USN→UDN, fetch+classify, the multi-service arms, embedded devices, the UDN-alias key, the failed-device record + refresh retry, the SearchReceived log arm, the periodic M-SEARCH re-scan, idempotent stop/close). Same environment gate + unique-per-run UUIDs. **Two deliberate gaps**: the M-SEARCH 200-OK response arm (the kernel delivers the unsolicited (hostIp,1900) unicast to ONE of the co-located :1900 sockets — a kernel property, not a branch property) and a UDN-less embedded child (`DeviceDescription.parseXml` rejects UDN-less nested devices before `registerEmbeddedDevices` sees them — that arm is defensive). `announce()` returns a 5 s periodic re-announce handle per USN (the suite's device core has no registered identities — it cannot answer M-SEARCH, so the periodic is its ONLY in-window recovery; CI 134593700627) — cancelled before every phase that asserts the device is GONE (removal, byebye, refresh; the refresh phase drains an in-flight re-announce with a bounded re-clear-until-stable loop)
- Controlpoint wire suites (D-41 heavy tier): `DeviceProxySoapTest` (remote `invokeAction` over a self-started loopback SOAP endpoint — success/fault/transport-error, service resolution, the four control-URL resolution arms, null/empty/malformed description XML) and `MediaRendererProxyRemoteTest` (every typed remote method as recorded SOAP actions; DIDL metadata generation; the fault-606 → -1/false fallbacks; `inferMimeType`). Note: the JDK `HttpClient` throws `ConnectException` WITHOUT a message for a refused connection — `ControlPoint`'s failed-device record falls back to the exception class name (`FailedDevice.errorMessage` must stay human-readable)
- Device-side host suites: `UpnpDeviceHttpServerTest` (14 — static GET resources, content bytes, SOAP dispatch success/fault-401/fault-402/malformed-400, raw GENA SUBSCRIBE/UNSUBSCRIBE, 404, lifecycle guards; loopback JDK HttpClient) and `GenaEventServerTest` (11 — the `handle()` contract + real HTTP NOTIFY delivery to a `com.sun.net.httpserver` callback; assert the delivered SEQ set, never order — NOTIFYs fly on virtual threads). Device-host read contract: a request whose first TCP chunk already carries part of the body must be read from the accumulated buffer, not re-read for the full Content-Length (a full re-read stalls the connection for the 30 s read timeout).
- Remote GENA round trip: `MediaRendererProxyGenaTest` (4 — the proxy's `subscribeTransportEvents` against a real started `MediaRendererDevice`: SUBSCRIBE to the AVTransport AND RenderingControl event endpoints — the device publishes transport state on one and volume/mute on the other, mirroring the local `addPlaybackListener` wiring — wire Play/SetVolume/Pause → device publish → NOTIFY → mapped `PlaybackEvent`; a failed SUBSCRIBE closes the just-created callback server, no leak).
- L3 device E2E: `MediaServerDeviceSsdpE2ETest` — a `MediaServerDevice` (device host + real SSDP advertising) discovered by a real `ControlPoint` over real multicast, then Browse → content bytes, SCPD over the device host, GENA subscribe → publish → NOTIFY with the real `GenaSubscriber`, and BYE-BYE → ControlPoint forgets the device. The ControlPoint must join the multicast group BEFORE the device announces (the initial NOTIFY is fire-and-forget). Window recovery is DRIVEN, not left to the M-SEARCH leg (see `SsdpServiceBranchE2ETest` above — CI 134593700627 starved the 90 s latch on that leg): the test re-advertises the device every 5 s through `MediaServerDevice.reAdvertise()` (the reliable group-delivery NOTIFY leg; the running-gate makes ticks after `stop()` no-ops). D-38/D-39 scale: 90 s discovery/delivery latches, 120 s class backstop — with the driven recovery they bound a genuinely broken multicast environment, not a delivery-hashing lottery (the 30 s scale flaked in ALL THREE L3 E2E suites under the local 18-fork `mvn -T 1C` regime, and the 90 s scale starved a full budget in CI 134593700627 — 2026-12-16). Same environment gate + unique-per-run UDN
- A/B transport evaluation: `TransportEvaluationTest` (tag `transport-eval`) — evidence for D-32, asserts correctness/sanity only, never an A/B ordering. **Environment-gated** (D-34, same pattern as `SsdpServiceBranchE2ETest`): setup failures (no multicast IPv4 interface, `SO_REUSEPORT` unsupported — Java on Windows, a `:1900` bind/group-join refusal) abort as SKIPS, and a one-datum multicast-EGRESS probe in `evaluate()` catches the send-side case the setup gate cannot see (interface up, bind ok, no multicast route — `NoRouteToHostException`). Never let the eval fail a build for an environment property — measure or skip.
- Test count: 526

## Network Diagnostics

When SSDP discovery fails to find real devices, the most common cause is VPN/security software capturing the multicast route. Key diagnostic commands:

```bash
# Check multicast route (most critical)
netstat -rn -f inet | grep 224
# Should show en0 without ! flag

# Fix VPN-captured multicast route
sudo route delete -net 224.0.0.0/4
sudo route add -net 224.0.0.0/4 -interface en0

# Check interfaces
ifconfig | grep -E "^[a-z]|inet |status:"
```

The code handles this gracefully:
- `SsdpService` catches `NoRouteToHostException` with diagnostic log messages
- `ControlPoint(List<NetworkInterface>)` tries all interfaces, skips failures
- `findAllPhysicalInterfaces()` prefers `en*`/`eth*`/`wlan*` over `utun*` (VPN tunnels)

See [ARCHITECTURE.md — UPnP/SSDP Network Diagnostics](doc/ARCHITECTURE.md#upnpssdp-network-diagnostics) for the full troubleshooting guide.
