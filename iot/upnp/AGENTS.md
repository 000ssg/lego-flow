# iot / upnp — Module-Specific Notes

> **Project-wide conventions**: See [root AGENTS.md](../../AGENTS.md) for requirements documentation, architecture practices, git commit rules, coding conventions, testing practices, JDK 25 features, and dual API design.
>
> This file only covers module-specific details not covered by the root guide.


## Module Purpose

The `upnp` module implements UPnP Device Architecture (UDA) and DLNA guidelines for device discovery, media sharing, and playback control on local networks. It builds on `service` (UDP/multicast), `http` (server/descriptions), and `web-services` (XML endpoints).

## Key Interfaces

- `ControlPoint` — orchestrates discovery, description, invocation, and event subscription; the failed-device negative cache is TIME-BOUNDED — a failed description fetch may be retried once its 30 s backoff (`FAILED_RETRY_AFTER`) has elapsed, because the periodic re-scan is a pure searchAll and never clears the cache, so an unbounded negative entry made one transient failure (a whole-machine stall outlasting the 5 s fetch timeout) park the UDN unregistrable for the whole run (CI 135085157416); a manual `refresh()` clears it immediately
- `ContentDirectory` — Browse/Search with DIDL-Lite XML responses
- `AVTransport` — playback control with state machine
- `RenderingControl` — volume and mute control
- `SsdpDiscovery` — multicast M-SEARCH and NOTIFY handling (single and multi-interface)
- `MultiInterfaceSsdpService` — aggregates SSDP discovery across multiple network interfaces
- `SsdpService` — the branch-agnostic SSDP core (device cache, registered device identities, the M-SEARCH → 200 OK responder, max-age expiry maintenance); the `SsdpDatagramSink` seam makes it branch-neutral; `forManagedChannel` is the unstarted service-branch factory; `search()` sends with an EPHEMERAL source port and collects the 200 OK answers on a transient collector socket (the deterministic same-host response path — the answers land on the single socket bound to that port, not in the SO_REUSEPORT delivery lottery of the co-located :1900 sockets)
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
- **The same-host M-SEARCH response is deterministic (run 134701147783)**: a local unicast to (hostIp, 1900) reaches ONE of the co-located :1900 sockets (SO_REUSEPORT receive-side hashing on Linux; probed on macOS) and the 4-tuple is machine-constant — on a machine whose hash picks the wrong socket the search leg is DEAD for the whole run. `search()` therefore sends with an EPHEMERAL source port (RFC 6331 does not fix the M-SEARCH source port) and receives the answers on a transient collector socket bound to that port — the unicast lands on the SINGLE bound socket, deterministically. The collector is never joined to the group (macOS delivers stray group traffic to unjoined wildcard sockets — it filters to `M_SEARCH_RESPONSE`), and its receive loop is `Selector.select(bounded)` — JDK 25 / Darwin 25.6 ignores `SO_TIMEOUT` on a quiet `DatagramChannel.receive` (probed: the read blocks indefinitely past the deadline). If the port cannot be opened (exhaustion) it falls back to the legacy :1900 egress + sleep. The L3 branch suite asserts the FULL round trip (request leg + 200 OK answer).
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
- L3 E2E: `SsdpServiceBranchE2ETest` — two `SsdpServiceService` endpoints on the same host (fixed :1900) over REAL multicast on the manager datapath (NOTIFY alive/byebye, M-SEARCH request delivery, non-matching-ST silence, strict double-disconnect); unique-per-run NT/USN so the LAN's real UPnP stack cannot answer for us; skipped where the environment cannot run it (no multicast IPv4 interface, SO_REUSEPORT unsupported — the Windows JDK, a :1900 bind/group-join refusal, or no multicast route). The gates run in ALL THREE L3 E2E suites (and the demos `DlnaDiscoveryDemoTest`, inlined) through the shared `SsdpMulticastEnv` helper: `reusePortSupported()` (the setOption capability probe) + `assumeMulticastEgress(iface)` (bind :1900, one probe datagram to the group — the send-side case the setup gate cannot see, run 130410383915/134111499609). **The M-SEARCH leg is asserted in full** (run 134701147783): `testMsearchRoundTripSameHost` asserts BOTH the request leg (group delivery reaches the device's manager-driven channel) and the 200 OK answer round trip — deterministic through the ephemeral-source response path (see the kernel-constraint bullet above), so on every machine the leg is live instead of a SO_REUSEPORT delivery lottery. **Window recovery is still driven** (CI 134593700627): a window in which every group NOTIFY is dropped starves for the FULL latch budget regardless of scale — the discovery-latch tests drive a per-test 5 s periodic re-announce on the RELIABLE group-delivery NOTIFY leg (cancelled before any byebye/removal assertion, with a stabilization where a late re-announce can land under it)
- L3 E2E (socket branch): `ControlPointSsdpE2ETest` — a device-side `SsdpService` (NOTIFY alive/byebye, M-SEARCH) and a `ControlPoint(iface)` on the same host over REAL multicast, with the description XML fetched over loopback HTTP: the whole discovery pipeline (USN→UDN, fetch+classify, the multi-service arms, embedded devices, the UDN-alias key, the failed-device record + refresh retry, the SearchReceived log arm, the periodic M-SEARCH re-scan, idempotent stop/close). Same environment gate + unique-per-run UUIDs. **Real-LAN noise is filtered, not forbidden** (run 134701147783): with the deterministic M-SEARCH response path, real UPnP stacks on the LAN (routers, media players) are RELIABLY discovered by this CP — the group leg always exposed them, the search leg used to drop them in the delivery lottery — and their proxies legitimately share the CP's views: topology assertions filter the rig UDN out of the views (`rigDevices`), and removal assertions assert UDN ABSENCE (a LAN device that answered an M-SEARCH may legitimately remain after the rig device is removed). **One deliberate gap**: the rig's own 200-OK response arm (the suite's device core has no registered identities — a core with no identities answers nothing, which is the UDA contract; the real-LAN devices exercising that arm are the noise filtered above) — plus a UDN-less embedded child (`DeviceDescription.parseXml` rejects UDN-less nested devices before `registerEmbeddedDevices` sees them — that arm is defensive). `announce()` returns a 5 s periodic re-announce handle per USN (the suite's device core cannot answer M-SEARCH, so the periodic is the rig's ONLY in-window recovery; CI 134593700627) — cancelled before every phase that asserts the device is GONE (removal, byebye, refresh; the refresh phase drains an in-flight re-announce with a bounded re-clear-until-stable loop). A starved discovery latch fails with the RIG-SPECIFIC CP message-log state as the diagnostic (`expectLatch` — per rig UDN: NOTIFY alive(s) + the rig's `FailedDevice` record (errorMessage @ location) + description-fetch attempt count: the leg dead vs the fetch failed (a transient stall parked the UDN in the negative cache — CI 135085157416) vs a guard blocked the pipeline; the LAN-wide counts stay as context — the earlier whole-log counts were all real-LAN devices' and proved nothing about the rig)
- Controlpoint wire suites (D-41 heavy tier): `DeviceProxySoapTest` (remote `invokeAction` over a self-started loopback SOAP endpoint — success/fault/transport-error, service resolution, the four control-URL resolution arms, null/empty/malformed description XML) and `MediaRendererProxyRemoteTest` (every typed remote method as recorded SOAP actions; DIDL metadata generation; the fault-606 → -1/false fallbacks; `inferMimeType`). Note: the JDK `HttpClient` throws `ConnectException` WITHOUT a message for a refused connection — `ControlPoint`'s failed-device record falls back to the exception class name (`FailedDevice.errorMessage` must stay human-readable)
- `ControlPointFailedRetryTest` (3 — the failed-device negative cache's retry backoff, CI 135085157416): a failed fetch is NOT retried inside the backoff (the re-announce cadence must not storm a dead device), the next event after the backoff retries and registers (the transient-failure self-heal), and `refresh()` lifts the backoff immediately. Drives `handleSsdpEvent` directly (the package-private test-injection seam — no real multicast) with the fetch over loopback HTTP against a dead port (failure) or a self-started `HttpServer` (success); the backoff is overridden per test via the package-private `failedRetryAfter()` seam
- Device-side host suites: `UpnpDeviceHttpServerTest` (14 — static GET resources, content bytes, SOAP dispatch success/fault-401/fault-402/malformed-400, raw GENA SUBSCRIBE/UNSUBSCRIBE, 404, lifecycle guards; loopback JDK HttpClient) and `GenaEventServerTest` (11 — the `handle()` contract + real HTTP NOTIFY delivery to a `com.sun.net.httpserver` callback; assert the delivered SEQ set, never order — NOTIFYs fly on virtual threads). Device-host read contract: a request whose first TCP chunk already carries part of the body must be read from the accumulated buffer, not re-read for the full Content-Length (a full re-read stalls the connection for the 30 s read timeout).
- Remote GENA round trip: `MediaRendererProxyGenaTest` (4 — the proxy's `subscribeTransportEvents` against a real started `MediaRendererDevice`: SUBSCRIBE to the AVTransport AND RenderingControl event endpoints — the device publishes transport state on one and volume/mute on the other, mirroring the local `addPlaybackListener` wiring — wire Play/SetVolume/Pause → device publish → NOTIFY → mapped `PlaybackEvent`; a failed SUBSCRIBE closes the just-created callback server, no leak).
- L3 device E2E: `MediaServerDeviceSsdpE2ETest` — a `MediaServerDevice` (device host + real SSDP advertising) discovered by a real `ControlPoint` over real multicast, then Browse → content bytes, SCPD over the device host, GENA subscribe → publish → NOTIFY with the real `GenaSubscriber`, and BYE-BYE → ControlPoint forgets the device. The ControlPoint must join the multicast group BEFORE the device announces (the initial NOTIFY is fire-and-forget). Window recovery is DRIVEN (see `SsdpServiceBranchE2ETest` above): the test re-advertises the device every 5 s through `MediaServerDevice.reAdvertise()` (the reliable group-delivery NOTIFY leg; the running-gate makes ticks after `stop()` no-ops), and the CP's M-SEARCH re-scan is the DETERMINISTIC second leg (the ephemeral-source response path — run 134701147783: the part-c machine's SO_REUSEPORT hash killed the legacy search leg for the whole run, and a ~172 s whole-machine multicast blackout then starved BOTH legs). D-38/D-39 scale: 90 s discovery/delivery latches, 120 s class backstop — with the driven recovery they bound a genuinely broken multicast environment (the 30 s scale flaked in ALL THREE L3 E2E suites under the local 18-fork `mvn -T 1C` regime, and the 90 s scale starved a full budget in CI 134593700627 / 134701147783 — 2026-12-16). The CP's message log is enabled for the `expectLatch` starve diagnostic — RIG-SPECIFIC (CI 135085157416: the whole-log counts were all real-LAN devices'): per rig UDN, NOTIFY alive(s) + M-SEARCH response(s) (both legs — the device core here HAS registered identities, so it answers the CP's re-scan) + description-fetch attempts + the rig's `FailedDevice` record; the removal latch gets its own `expectByebyeLatch` (rig NOTIFY byebye counts). Same environment gate + unique-per-run UDN
- A/B transport evaluation: `TransportEvaluationTest` (tag `transport-eval`) — evidence for D-32, asserts correctness/sanity only, never an A/B ordering. **Environment-gated** (D-34, same pattern as `SsdpServiceBranchE2ETest`): setup failures (no multicast IPv4 interface, `SO_REUSEPORT` unsupported — Java on Windows, a `:1900` bind/group-join refusal) abort as SKIPS, and a one-datum multicast-EGRESS probe in `evaluate()` catches the send-side case the setup gate cannot see (interface up, bind ok, no multicast route — `NoRouteToHostException`). Never let the eval fail a build for an environment property — measure or skip.
- Test count: 529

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
