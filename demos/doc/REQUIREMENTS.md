# Demos Module — Requirements Evolution

## Module Timeline Overview

- **Start Date**: 2026-07-28 (Quick Wins commit moved demos from protocol modules)
- **Total Tests**: 0 (demo module — excluded from install/deploy lifecycle)
- **Purpose**: Protocol demonstration and example code, separated from production library sources

---

## Table of Contents

- [Module Timeline Overview](#module-timeline-overview)
- **Commits by date (newest → oldest)**
  - [Quick Wins Commit — Cleanup ephemeral files, configure Maven parallelism, consolidate AGENTS.md](#commit-quick-wins-2026-07-28)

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
