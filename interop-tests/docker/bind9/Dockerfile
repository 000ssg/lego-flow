# Reference DNS server (bind9) for the `interop-infra` group
# (DnsInteropTest). Debian trixie ships bind9 9.20 — the same ISC
# nameserver the production deployments this interop validates against
# run.
#
# Authoritative-only (named.conf: `recursion no`): the mounted
# interop.example zone is the deterministic fixture, and every query the
# interop test can issue is answered from it — the container never
# touches an external resolver, so the run works on CI runners without
# egress DNS.
#
# Built natively per platform (arm64 local, amd64 CI) — no cross-arch
# emulation. `named-checkzone` at build time fails the build on a
# malformed zone (the environment is verified before it is tested
# against). The healthcheck lives in docker-compose.infra.yml.

FROM debian:trixie-slim

# Keep package postinsts from starting services inside the image.
RUN echo 'exit 101' > /usr/sbin/policy-rc.d

# `bind9` = the nameserver, `bind9utils` = named-checkzone (build-time
# zone validation), `dnsutils` = dig (the compose healthcheck).
RUN apt-get update && apt-get install -y --no-install-recommends \
        bind9 bind9utils dnsutils \
    && rm -rf /var/lib/apt/lists/* \
    && rm /usr/sbin/policy-rc.d

COPY named.conf /etc/bind/named.conf
COPY interop.example.zone /etc/bind/interop.example.zone
COPY 2.0.192.in-addr.arpa.zone /etc/bind/2.0.192.in-addr.arpa.zone

# Verify the zones before the image exists.
RUN named-checkzone interop.example /etc/bind/interop.example.zone && \
    named-checkzone 2.0.192.in-addr.arpa /etc/bind/2.0.192.in-addr.arpa.zone

# -g = log to stderr, -u bind = drop privileges (the Debian package
# runs named as the `bind` user; the zone files are world-readable).
# The server listens on 0.0.0.0:53 (udp+tcp); the compose file publishes
# it on a NON-standard host port — 53 on a macOS host is not bindable
# without root and is used by the host's own resolver stack.
CMD ["named", "-g", "-u", "bind", "-c", "/etc/bind/named.conf"]
