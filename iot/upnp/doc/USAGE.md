# upnp — Usage

> Tier model: [root doc/USAGE.md](../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../AGENTS.md)

**Branch status**: both branches kept, service = module default (WIP
D-32) — the `SsdpService` multicast path runs through the service
layer (`SsdpServiceService`) by default.

## Entry Points

| Class | Role |
|-------|------|
| `ControlPoint` | SSDP browse → `DeviceProxy`/`MediaRendererProxy`/`MediaServerProxy`; `start()`/`stop()`, `DeviceListener` |
| `MediaRendererDevice` | Renderer: `AvTransport` (Play/Pause/Stop/SetAVTransportURI) + `RenderingControl`; `start()` |
| `MediaServerDevice` | Server: `ContentDirectory` (Browse/Search over DIDL-Lite) + `ConnectionManagerService`; `start()` |
| `SsdpService` | SSDP announce/browse over UDP multicast (`SsdpMessage`, `SsdpEvent`); multi-interface variant |
| `GenaEventServer` / `GenaSubscriber` | GENA eventing (last-event-id subscriptions) |
| `SoapClient` / `SoapMessage` / `SoapFault` | SOAP 1.1 envelopes over HTTP |
| `DeviceDescription` / `ScpdDocument` / `ServiceDescription` | Device-description XML model + SCPD parsing (`XmlSanitizer`) |
| DLNA types | `DlnaHeaders`, `DlnaMediaFormat`, `DlnaProfile`, `DlnaFlags` |

## Scenarios

### Renderer + control point

```java
var renderer = new MediaRendererDevice("Demo Renderer");
renderer.start();

var cp = new ControlPoint();
cp.start();   // SSDP browse discovers the renderer
```

The proxy then speaks AVTransport/RenderingControl through `SoapClient`
— `setAVTransportURI` + `Play` is the path the player demo drives.

### Media server + DLNA

`MediaServerDevice` serves a `ContentContainer` tree; a DLNA client
browses via `ContentDirectory.Browse` (DIDL-Lite) and fetches via
`ConnectionManager` — the `DlnaPlayerDemo`/`MultiRoomDemo` composites
show the full flow.

## Demos

In the `demos` module (`ssg.legoflow.upnp.demo`):
`SimpleMediaRendererDemo`, `SimpleMediaServerDemo`,
`MediaControllerDemo`, `DlnaDiscoveryDemo`, `DlnaPlayerDemo`,
`MultiRoomDemo` — plus the Media Control Center app
(`mcc.MediaControlCenterApp`, web variant in `mccweb`).

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
