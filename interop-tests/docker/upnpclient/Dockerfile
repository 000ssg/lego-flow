# UPnP reference CONTROL POINT for the `interop-upnp` group ONLY
# (REVERSE cell: reference CP -> the lego MediaServerDevice).
#
# Reference: upnpclient (pinned 2.0.3) — an independent UPnP stack
# (device description parsing, SCPD-VALIDATED SOAP action calls, GENA
# eventing). The one-shot client discovers the lego device over SSDP,
# asserts the ContentDirectory Browse pins (the spec's
# BrowseDirectChildren flag — pinned against the ContentDirectory v2
# spec and the anacrolix/dms reference SCPD, iot/upnp/doc/specs), fetches
# a content item over HTTP, and writes its verdict to the shared results
# volume — the host-side test polls THAT FILE (no docker CLI in the JVM).
#
# Network: `network_mode: host` — SSDP discovery is L2 MULTICAST
# (239.255.255.250:1900); the reference must share ONE network namespace
# with the lego device it discovers (CI ubuntu: a host-net container IS
# the runner's netns, the same one the test JVM runs in). No published
# ports, no healthcheck: the client is one-shot (restart "no") and its
# verdict FILE is the gate's signal, not container health.
FROM python:3.11-slim
RUN pip install --no-cache-dir upnpclient==2.0.3
COPY client.py /app/client.py
