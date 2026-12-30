# Reference SNMP agent for the `interop-infra` group (SnmpInteropTest).
#
# There is NO net-snmp image on Docker Hub (verified 2026-12-23 against the
# Hub API: the pflaechig/snmpd and h2non/snmpd candidates 404). This builds
# net-snmp from the distro package (debian:trixie ships 5.9.x) with a pinned
# agent config:
#   - v2c: read-only community `public`, pinned sysname/syslocation/syscontact
#   - v3 USM: user `interopuser` (authPriv, SHA-1 + AES-128 — the
#     lego AuthProtocol/PrivProtocol intersection net-snmp also implements),
#     explicit view + access lines (no reliance on createUser defaults)
#
# Built natively per platform (arm64 local, amd64 CI) — no cross-arch
# emulation. The healthcheck lives in docker-compose.infra.yml.

FROM debian:trixie-slim

# Keep package postinsts from starting services inside the image.
RUN echo 'exit 101' > /usr/sbin/policy-rc.d

# `snmp` = client tools (the healthcheck uses snmpget), `snmpd` = agent.
# MIB note (verified 2026-12-23): debian trixie ships NO package with the
# STANDARD MIB text files (RFC1213-MIB, SNMPv2-MIB, ...) — `libsnmp-base`
# carries only net-snmp's own MIBs (13 files) and no `mibs` package
# exists. Consequence: client NAME resolution fails ("Unknown Object
# Identifier: system") while the agent — whose mibII is COMPILED IN —
# answers NUMERIC OIDs fine. The compose healthcheck therefore uses a
# numeric OID (.1.3.6.1.2.1.1.1.0 = sysDescr.0); the earlier
# name-based healthcheck sat unhealthy for 6+ hours on this.
RUN apt-get update && apt-get install -y --no-install-recommends \
        snmp snmpd \
    && rm -rf /var/lib/apt/lists/* \
    && rm /usr/sbin/policy-rc.d

COPY snmpd.conf /etc/snmp/snmpd.conf

# snmpd flags (5.9): -L oC = log to stderr, no fork, no default config
# files; -f = foreground (PID 1). The agent listens on 0.0.0.0:161/udp
# by default (the test connects from the host).
CMD ["snmpd", "-LoC", "-f", "-c", "/etc/snmp/snmpd.conf"]
