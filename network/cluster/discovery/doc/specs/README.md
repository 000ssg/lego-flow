# Cluster Discovery (mDNS/DNS-SD) — Reference Specifications (local copies)

Local copies of the specifications the implementation is verified against,
with source URLs. Per the project doc/specs convention, these are the
canonical reference texts for protocol-accuracy work in this module.

| File | Specification | Source |
|------|---------------|--------|
| [rfc6762.txt](rfc6762.txt) | RFC 6762 — Multicast DNS (the multicast group, packet format, and the probe/announce/goodbye lifecycle) | https://www.rfc-editor.org/rfc/rfc6762.txt |
| [rfc6763.txt](rfc6763.txt) | RFC 6763 — DNS-Based Service Discovery (service instance naming, PTR/SRV/TXT record structure, the browse→resolve flow) | https://www.rfc-editor.org/rfc/rfc6763.txt |
| [rfc1035.txt](rfc1035.txt) | RFC 1035 — Domain Names: Implementation and Specification (the DNS wire format all mDNS packets use) | https://www.rfc-editor.org/rfc/rfc1035.txt |
| [rfc2782.txt](rfc2782.txt) | RFC 2782 — A DNS RR for specifying the location of services (DNS SRV) | https://www.rfc-editor.org/rfc/rfc2782.txt |

The mDNS packet format (RFC 6762: the 12-byte DNS header, the record
section encoding, and the 3-probe + announcement sequence of §8) and the
DNS-SD record types (RFC 6763 §4/§5) are pinned against the RFC texts in
the module's codec tests.
