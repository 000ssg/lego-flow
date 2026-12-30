# UPnP IGD reference for the `interop-upnp` group ONLY.
#
# Reference: miniupnpd — the MAINTAINED UPnP Internet Gateway Device
# (the daemon embedded in production gateways). The original "upnpd"
# reference stopped at 1.1.1 (2013, sourceforge-only — an unmaintained
# source build in the CI gate); miniupnpd is its maintained lineage and
# the de-facto production IGD. Debian package: reproducible, no source
# build. `miniupnpc` (the `upnpc` CLI) is an independent reference
# CONTROL POINT — the in-VM oracle for live-verification of what this
# reference actually advertises (discovery, description, SOAP).
#
# Network: this service runs with `network_mode: host`. UPnP discovery
# is L2 multicast (239.255.255.250:1900) — the lego side runs on the
# same host/VM, so the two must share ONE network namespace for
# discovery to work at all (CI ubuntu: a host-net container IS the
# runner's netns, the same one the test JVM runs in; locally: both are
# in the Colima VM's netns). No published ports — the httpd is reached
# at 127.0.0.1:5000 of the netns.
FROM debian:bookworm-slim
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        miniupnpd miniupnpc curl ca-certificates iproute2 tcpdump \
    && rm -rf /var/lib/apt/lists/*
COPY entrypoint.sh /entrypoint.sh
RUN chmod +x /entrypoint.sh
# The IGD httpd (description XML, SCPDs, SOAP control, GENA eventing).
EXPOSE 5000/tcp
# miniupnpd rejects HTTP peers that are NOT in the LAN defined by
# listening_ip ("is not from a LAN, closing") — 127.0.0.1 is refused,
# so the probe must come from the netns's own LAN address (the same one
# the entrypoint resolved into the config). The ROOT DESCRIPTION is the
# probe — GET / is 404; the SSDP LOCATION is /rootDesc.xml (verified
# live: upnpc -l).
HEALTHCHECK --interval=5s --timeout=10s --retries=12 \
    CMD IFACE=$(ip -o -4 route show default | awk '{print $5; exit}'); \
        ADDR=$(ip -o -4 addr show "$IFACE" | awk '{print $4}' | head -1 | cut -d/ -f1); \
        curl -sf "http://$ADDR:5000/rootDesc.xml" >/dev/null || exit 1
ENTRYPOINT ["/entrypoint.sh"]
