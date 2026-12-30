# MQTT — Reference Specifications (local copies)

Local copies of the specifications the implementation is verified against,
with source URLs. Per the project doc/specs convention, these are the
canonical reference texts for protocol-accuracy work in this module.

| File | Specification | Source |
|------|---------------|--------|
| [mqtt-v3.1.1-os.pdf](mqtt-v3.1.1-os.pdf) | MQTT Version 3.1.1 — OASIS Standard (2014) | https://docs.oasis-open.org/mqtt/mqtt/v3.1.1/os/mqtt-v3.1.1-os.pdf |
| [mqtt-v5.0-os.pdf](mqtt-v5.0-os.pdf) | MQTT Version 5.0 — OASIS Standard (2019) | https://docs.oasis-open.org/mqtt/mqtt/v5.0/os/mqtt-v5.0-os.pdf |

The fixed header (protocol name, level byte, remaining-length varint),
CONNECT/CONNACK flags (§3.1/§3.2), QoS flow and PUBLISH/retry semantics
(§3.3.3), and the MQTT 5 reason codes / properties (§2.2, §3.2.2.2) are
pinned against the OASIS texts in the module's codec tests.
