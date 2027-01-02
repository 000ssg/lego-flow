
# Lego Flow UPnP/DLNA Module

[![Java](https://img.shields.io/badge/Java-25+-orange.svg)](https://www.oracle.com/java/)
[![Maven](https://img.shields.io/badge/Maven-3.9+-blue.svg)](https://maven.apache.org/)
[![License](https://img.shields.io/badge/License-MIT-green.svg)]
[![Tests](https://img.shields.io/badge/Tests-566-brightgreen.svg)]()
[![Version](https://img.shields.io/badge/Version-0.3.0-SNAPSHOT-blue.svg)]()

UPnP/DLNA module for the Lego Flow framework, providing device discovery, media sharing, and playback control on local networks.

## Overview

This module implements the UPnP Device Architecture (UDA) and DLNA guidelines, enabling Java applications to discover, control, and expose media devices on a LAN. The architecture flows through layered protocols:

```
SSDP (UDP multicast discovery)
  → Device Description (HTTP GET XML)
    → SOAP (action invocation) / GENA (event subscription)
      → Media Services (ContentDirectory, AVTransport, RenderingControl)
        → Control Point (orchestrates all of the above)
```

## Features

- **SSDP multicast discovery** — M-SEARCH requests, NOTIFY advertisements, and the device-side M-SEARCH → 200 OK responder over UDP 239.255.255.250:1900; multi-interface support for Wi-Fi + Ethernet simultaneously with VPN-tolerant error handling
- **Dual SSDP transport branches** — the unified `SsdpServiceService` (DP/DF/service: manager-driven `MulticastDataChannel`, the module default) and the direct-socket `SsdpService` (the measured high-rate alternative) over the same branch-agnostic core (the `SsdpDatagramSink` seam); two or more endpoints per host via the fixed-port SO_REUSEADDR+SO_REUSEPORT bind
- **SOAP action invocation** — XML envelope construction, action dispatch, fault handling; remote device control via SoapClient with automatic control URL resolution from device description XML
- **GENA eventing, both directions** — client: SUBSCRIBE/UNSUBSCRIBE/renewal and a callback HTTP server for NOTIFY delivery (`GenaSubscriber`); `MediaRendererProxy.subscribeTransportEvents` runs the full remote round trip (SUBSCRIBE to the device's AVTransport + RenderingControl event endpoints, NOTIFYs mapped to `PlaybackEvent`s); server: per-endpoint event servers that answer SUBSCRIBE/UNSUBSCRIBE (SID issue/renew, 412 on unknown SID) and push HTTP NOTIFY with per-subscription monotonic SEQ (`GenaEventServer`)
- **ContentDirectory** — Browse and Search actions with DIDL-Lite XML responses, container/item hierarchy
- **AVTransport** — Play, Pause, Stop, Seek, SetAVTransportURI; full state machine (STOPPED, PLAYING, PAUSED_PLAYBACK, TRANSITIONING)
- **RenderingControl** — GetVolume, SetVolume, GetMute, SetMute per channel (Master, LF, RF)
- **DIDL-Lite XML** — parsing and generation of media metadata (title, artist, album, genre, resolution, protocolInfo)
- **DLNA profiles** — media format profiles (DLNA.ORG_PN) and protocol info negotiation; 24 profiles including MP3, FLAC, WAV, WMA, OGG, AAC, AVC HD, MPEG-TS, AVI, WMV
- **Complex devices** — smart TV support with both MediaServer and MediaRenderer services in a single device; embedded device registration
- **Device-side HTTP host** — the `MediaServerDevice`/`MediaRendererDevice` serve their own description, SCPD documents, content bytes, SOAP control endpoints (with UPnP fault mapping), and GENA event endpoints over a real HTTP host (`UpnpDeviceHttpServer`); with an injected `SsdpService` they advertise themselves over SSDP (rootdevice + device type + each service) and send BYE-BYE on stop — a device on this LAN is discoverable and fully controllable by any UPnP control point
- **Streaming media proxy** — HTTP reverse proxy for DLNA content to browser; uses InputStream piping (no full-file buffering) with Range request forwarding (206 Partial Content) and DLNA transfer mode headers
- **Browser playback** — HTML5 audio/video/img elements with expand/collapse overlay, volume control slider, and media support info in footer; Renderer/Browser mode toggle
- **Audio codecs** — MP3 (mp3spi) and FLAC (jflac-codec) decoding via javax.sound.sampled SPI providers; explicit SPI registration for JDK 25 module system compatibility
- **Media support info** — status line displaying which library/framework provides playback support for current media type (shown in Swing StatusBar and web UI footer)
- **XML sanitizer** — character-level scanner for HTML void elements in device/DIDL-Lite XML (handles quoted attributes, case-insensitive tags)
- **UPnP message logging** — centralized protocol message capture (SSDP, HTTP, SOAP) with enable/disable toggle, live UI in both Swing and React apps
- **Unrecognized devices** — devices that fail discovery are tracked and displayed with error details and raw response text; a failed fetch is retried after a time-bounded backoff (a transient failure self-heals on the next SSDP event, `refresh()` lifts the backoff immediately)
- **Version-agnostic device matching** — recognizes MediaServer/MediaRenderer at any UPnP version (:1, :2, :3) via prefix matching
- **Atomic device deduplication** — prevents duplicate discovery of the same device across concurrent virtual threads using atomic pending-fetch guards
- **Dual API** — sync + async (CompletableFuture), procedural + functional styles

## Quick Start

### Discover all devices on the network (including routers, printers, etc.)

```java
// Single interface
var controlPoint = new ControlPoint(NetworkInterface.getByName("en0"));

// Or: multi-interface (tries all physical interfaces, skips failures)
var interfaces = List.of(
    NetworkInterface.getByName("en0"),  // Wi-Fi
    NetworkInterface.getByName("en1")); // Ethernet
var controlPoint = new ControlPoint(interfaces);

controlPoint.start(); // starts SSDP multicast listener + initial M-SEARCH

// All discovered devices (media servers, renderers, routers, etc.)
controlPoint.getDevices().forEach(device ->
    System.out.println(device.getFriendlyName() + " [" + device.getDeviceType() + "]"));

// Media-specific queries
controlPoint.discoverMediaServers();
controlPoint.discoverMediaRenderers();

// Refresh (triggers new M-SEARCH ssdp:all)
controlPoint.refresh();
```

### Run SSDP as a service-branch endpoint (the module default)

```java
var ctx = new DefaultServiceContext(ServiceUser.anonymous());
var manager = new SelectableChannelManager(ctx, 8192, 50);
ctx.setAttribute("channelManager", manager);
manager.startEventLoop();

var ssdp = SsdpServiceService.builder(networkInterface)
        .multicastTtl(4)
        .build();
// Register the identity this endpoint represents — advertised in NOTIFY
// and answered for in M-SEARCH responses (UDA §1.5.2).
ssdp.core().registerDevice(new SsdpService.DeviceIdentity(
        "http://host:80/desc.xml", "upnp:rootdevice",
        "uuid:abc-123::upnp:rootdevice", "LegoFlow/0.2", 1800));
ssdp.connect(ctx);   // binds the fixed 239.255.255.250:1900, joins the group
ssdp.core().searchAll();   // or listen: ssdp.core().addListener(...)
```

### Browse a media server library

```java
var server = controlPoint.discoverMediaServers().getFirst();
server.browseRoot().forEach(item ->
    System.out.println(item.getTitle() + " — " + item.getProtocolInfo()));
```

### Play content on a renderer

```java
var renderer = controlPoint.discoverMediaRenderers().getFirst();
renderer.playItem(item);   // SetAVTransportURI + Play via SOAP
```

### Control playback volume

```java
var renderer = controlPoint.discoverMediaRenderers().getFirst();
renderer.setVolume(50);
renderer.setMute(false);
```

## Package Structure

```
- ssg.legoflow.upnp/
    - ssdp/ — SSDP discovery (M-SEARCH, NOTIFY, device advertisements) — both transport branches, shared core
    - ssdp.service/ — `SsdpServiceService` (service branch, the module default)
    - device/ — Device/service description model, UDN, device types
    - soap/ — SOAP envelope construction, action invocation, fault handling
    - gena/ — GENA event subscription and notification
    - dlna/ — DLNA profiles, protocolInfo, media format negotiation
    - mediaserver/ — Media server (ContentDirectory, ConnectionManager)
    - mediarenderer/ — Media renderer (AVTransport, RenderingControl)
    - controlpoint/ — Control point orchestration (discover, describe, invoke, subscribe)
```

## Demo Applications

The demo applications live in the top-level `demos` module (`ssg.legoflow.upnp.demo`):

1. **[SimpleMediaServerDemo](../../demos/src/main/java/ssg/legoflow/upnp/demo/SimpleMediaServerDemo.java)** — UPnP media server hosting a sample content library
2. **[SimpleMediaRendererDemo](../../demos/src/main/java/ssg/legoflow/upnp/demo/SimpleMediaRendererDemo.java)** — Media renderer that logs playback events (AVTransport + RenderingControl)
3. **[MediaControllerDemo](../../demos/src/main/java/ssg/legoflow/upnp/demo/MediaControllerDemo.java)** — DLNA control point: discovers servers and renderers, browses content, plays it
4. **[DlnaPlayerDemo](../../demos/src/main/java/ssg/legoflow/upnp/demo/DlnaPlayerDemo.java)** — Full end-to-end DLNA playback
5. **[MultiRoomDemo](../../demos/src/main/java/ssg/legoflow/upnp/demo/MultiRoomDemo.java)** — Multi-room audio: one server, multiple renderers (rooms), synchronized playback
6. **Media Control Center (Swing)** — Full desktop GUI with dark theme matching the web variant (slate color palette, flat three-column layout, 1px separators). Device list with Servers/Renderers/All tabs (accent-underlined active tab, emoji device icons, green selection border). Content browser (tree+table) with dark styling and drag-and-drop from both tree and table. Circular playback control buttons (⏮⏪▶⏸⏹⏩⏭) with hover effects. Local player with real image display (ImageIO, aspect-ratio scaling), WAV/AIFF/MP3/FLAC audio playback (via SPI), and metadata panels for unsupported formats. Gradient album art in Now Playing panel with seek-on-click progress bar. Scans real network via SSDP with Refresh button. All device types shown including routers. Drag-and-drop from content browser (tree or table) to renderer or local player; cross-sync between renderer and local player. Per-type device details: server protocol info, renderer transport state, generic device services. Remote media server browsing via SOAP. Diagnostic error messages on browse/search failures. Proper JVM exit on window close.
7. **Media Control Center (Web)** — React SPA served by TCP HTTP server with virtual threads: same features as Swing variant with REST API. Three-tab device panel (Servers/Renderers/All), content browser, transport controls, volume. Real network scanning with refresh. HTML5 drag-and-drop for playing content on renderer or local player. Per-type device details panel with manufacturer/model/services info. **Browser playback mode**: Renderer/Browser toggle switches between DLNA renderer control and in-browser HTML5 playback via media proxy. Independent column scrolling for devices, content, and player areas. Accessible at `http://host:port/` (URL printed on startup).

## Troubleshooting

### No devices discovered on the network

SSDP multicast discovery can be blocked by VPN software or network security extensions. Diagnostic steps:

```bash
# Check multicast routing (most common issue)
netstat -rn -f inet | grep 224
# Should show your physical interface (en0) without ! flag

# If VPN captured the route or it shows ! (rejected):
sudo route delete -net 224.0.0.0/4
sudo route add -net 224.0.0.0/4 -interface en0
```

The module handles this gracefully: `NoRouteToHostException` is caught with a diagnostic log message, and multi-interface mode skips failed interfaces automatically. See [Architecture — Network Diagnostics](doc/ARCHITECTURE.md#upnpssdp-network-diagnostics) for the full diagnostic guide.

### Built-in diagnostics

- Enable UPnP message logging via "Diagnostics" menu (Swing) or toggle button (Web) to capture all SSDP/SOAP/HTTP protocol messages
- Check the "Unrecognized" tab for devices that failed during discovery (shows error details and raw XML)

## Dependencies

This module depends on:
- `lego-flow-service` — UDP transport (UdpDataChannel, MulticastDataChannel) for SSDP
- `lego-flow-http` — HTTP server for device descriptions, SOAP endpoints, GENA callbacks
- `lego-flow-web-services` — XML content negotiation and endpoint routing

---

**Part of the [Lego Flow](../../README.md) framework.**

## Documentation

- [Architecture](doc/ARCHITECTURE.md) | [Requirements](doc/REQUIREMENTS.md) | [Compliance](doc/COMPLIANCE.md) | [Specifications](doc/specs/README.md)
- [Root README](../../README.md) | [Root Architecture](../../doc/ARCHITECTURE.md)
