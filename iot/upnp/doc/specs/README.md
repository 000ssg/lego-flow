# UPnP — Reference Specifications (local copies)

Local copies of the specifications the implementation is verified against,
with source URLs. Per the project doc/specs convention, these are the
canonical reference texts for protocol-accuracy work in this module.

The legacy UPnP Forum spec PDFs were removed from upnp.org (the domain now
serves the Open Connectivity Foundation landing page); the six v1 documents
below were retrieved from the Internet Archive's captures of the canonical
`www.upnp.org/specs/` URLs, verified by first-page title and revision date
(e.g. UDA-1.1: "UPnP™ Device Architecture 1.1, 15 October 2008", 136 pp).

| File | Specification | Source |
|------|---------------|--------|
| [UDA-1.0.pdf](UDA-1.0.pdf) | UPnP Device Architecture 1.0 (rev. 2008-10-15, 80 pp) | https://www.upnp.org/specs/arch/UPnP-arch-DeviceArchitecture-v1.0.pdf (archived: web.archive.org) |
| [UDA-1.1.pdf](UDA-1.1.pdf) | UPnP Device Architecture 1.1 (rev. 2008-10-15, 136 pp) | https://www.upnp.org/specs/arch/UPnP-arch-DeviceArchitecture-v1.1.pdf (archived: web.archive.org) |
| [UPnP-av-Architecture-v1-Service.pdf](UPnP-av-Architecture-v1-Service.pdf) | UPnP AV Architecture:1, v1.0 (2008-09-30, 30 pp) | https://www.upnp.org/specs/av/UPnP-av-AVArchitecture-v1-20080930.pdf (archived: web.archive.org) |
| [UPnP-av-ConnectionManager-v1-Service.pdf](UPnP-av-ConnectionManager-v1-Service.pdf) | ConnectionManager:1 Service Template, v1.0.1 (70 pp) | https://www.upnp.org/specs/av/UPnP-av-ConnectionManager-v1-Service.pdf (archived: web.archive.org) |
| [UPnP-av-AVTransport-v1-Service.pdf](UPnP-av-AVTransport-v1-Service.pdf) | AVTransport:1 Service Template, v1.01 (66 pp) | https://www.upnp.org/specs/av/UPnP-av-AVTransport-v1-Service.pdf (archived: web.archive.org) |
| [UPnP-av-RenderingControl-v1-Service.pdf](UPnP-av-RenderingControl-v1-Service.pdf) | RenderingControl:1 Service Template, v1.01 (63 pp) | https://www.upnp.org/specs/av/UPnP-av-RenderingControl-v1-Service.pdf (archived: web.archive.org) |
| [UPnP-av-ContentDirectory-v1-Service.pdf](UPnP-av-ContentDirectory-v1-Service.pdf) | ContentDirectory:1 Service Template, v1.01 (89 pp) | https://www.upnp.org/specs/av/UPnP-av-ContentDirectory-v1-Service.pdf (archived: web.archive.org) |
| [UPnP-av-ContentDirectory-v2-Service-20060531.pdf](UPnP-av-ContentDirectory-v2-Service-20060531.pdf) | ContentDirectory:2 Service Template, v1.01 (2006-05-31, 172 pp) | https://www.upnp.org/specs/av/UPnP-av-ContentDirectory-v2-Service-20060531.pdf (archived: web.archive.org) |
| [UPnP-av-ContentDirectory-v2-Service.pdf](UPnP-av-ContentDirectory-v2-Service.pdf) | ContentDirectory:2 — Standardized DCP Annex (2010-10-06, 4 pp) | https://www.upnp.org/specs/av/UPnP-av-ContentDirectory-v2-Service-AnnexA-20101006.pdf (archived: web.archive.org) |
| [UPnP-av-ContentDirectory-v4-Service.pdf](UPnP-av-ContentDirectory-v4-Service.pdf) | ContentDirectory:4 Service Template (v4-2015) | https://www.upnp.org/specs/av/UPnP-av-ContentDirectory-v4-Service.pdf (archived: web.archive.org) |

**Pointer (not cached):** DLNA Guidelines (selected profiles) — the DLNA
specifications are published by the Digital Lifestyle Network Association
and require a (free) registration to download, so they are pinned by URL:
https://www.dlna.org/techinfo/ (the module follows the media-server /
renderer profile headers, e.g. `objectType` DLNA classes and the
`transferMode.dlna.org` streaming header).

The SCPD models (the argument triples and allowed values served by the
device) are pinned against these PDFs in the module's `ScpdDocument` spec
tests; the live reference control point (upnpclient) validates the served
documents through its own parse+validate path.
