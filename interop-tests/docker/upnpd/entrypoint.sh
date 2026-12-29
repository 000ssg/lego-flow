#!/bin/sh
# Generates miniupnpd's config for THIS network namespace (host-network
# mode — the host/VM's own interfaces) and runs the IGD in the
# foreground (-d).
#
# miniupnpd 2.3.x CLI (verified from the binary's usage text): -f
# config_file (NOT -i — -i is the WAN ifname), -a listening_ip, -d = run
# as a standard (non-forked) program, -t notify_interval.
set -e

# The primary interface of this netns (CI: the runner's default route
# iface; local Colima: the VM's eth0) and its primary IPv4 address.
IFACE="$(ip -o -4 route show default | awk '{print $5; exit}')"
ADDR="$(ip -o -4 addr show "$IFACE" | awk '{print $4}' | head -1 | cut -d/ -f1)"
if [ -z "$IFACE" ] || [ -z "$ADDR" ]; then
    echo "entrypoint: cannot resolve the primary interface/address (iface=$IFACE addr=$ADDR)" >&2
    exit 1
fi
echo "entrypoint: miniupnpd on $IFACE ($ADDR), httpd :5000"

cat > /etc/miniupnpd/miniupnpd.conf <<CONF
# interop rig config — host-network mode (this IS the host/VM netns)
ext_ifname=$IFACE
listening_ip=$ADDR
http_port=5000
# 5 s NOTIFY alive cadence — the discovery leg must not starve a window
# in which every group NOTIFY is dropped (the module's driven-recovery
# shape).
notify_interval=5
# IGD v1 device template (InternetGatewayDevice:1) — the UDA v1 contract
# the lego module implements; miniupnpd 2.3.x defaults to IGDv2.
force_igd_desc_v1=yes
CONF

exec miniupnpd -f /etc/miniupnpd/miniupnpd.conf -d
