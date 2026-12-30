# Syslog — Reference Specifications (local copies)

Local copies of the specifications the implementation is verified against,
with source URLs. Per the project doc/specs convention, these are the
canonical reference texts for protocol-accuracy work in this module.

| File | Specification | Source |
|------|---------------|--------|
| [rfc5424.txt](rfc5424.txt) | RFC 5424 — The Syslog Protocol (the message format: PRI, TIMESTAMP, HOSTNAME, APP-NAME, PROCID, MSGID, STRUCTURED-DATA, MSG; and the octet-count framing) | https://www.rfc-editor.org/rfc/rfc5424.txt |
| [rfc5425.txt](rfc5425.txt) | RFC 5425 — Transport Layer Security (TLS) Transport Mapping for Syslog | https://www.rfc-editor.org/rfc/rfc5425.txt |
| [rfc5426.txt](rfc5426.txt) | RFC 5426 — Transmission of Syslog Messages over UDP | https://www.rfc-editor.org/rfc/rfc5426.txt |
| [rfc6587.txt](rfc6587.txt) | RFC 6587 — Transmission of Syslog Messages over TCP (the octet-count framing of RFC 5424 §7.2 over TCP) | https://www.rfc-editor.org/rfc/rfc6587.txt |

The PRI decoding (RFC 5424 §6.2.1: facility/severity, `LOGFacility(3*P+S)`)
and the octet-count framing are pinned against the RFC texts in the
module's codec tests.
