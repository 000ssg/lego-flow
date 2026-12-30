# Telnet (base) — Reference Specifications (local copies)

Local copies of the specifications the implementation is verified against,
with source URLs. Per the project doc/specs convention, these are the
canonical reference texts for protocol-accuracy work in this module.

| File | Specification | Source |
|------|---------------|--------|
| [rfc854.txt](rfc854.txt) | RFC 854 — TELNET Protocol Specification (the protocol core: the IAC/WILL/WONT/DO/DONT option negotiation byte codes, the data stream rules) | https://www.rfc-editor.org/rfc/rfc854.txt |

The IAC escape sequence and the option-negotiation byte codes
(IAC 0xFF, WILL 0xFB, WONT 0xFC, DO 0xFD, DONT 0xFE, SB 0xF0, SE 0xF3 —
RFC 854 §3/§6.1) are pinned against the RFC text in the module's codec
tests. The option definitions themselves (NAWS, TTYPE, ECHO, …) are pinned
in [telnet-negotiation/doc/specs](../telnet-negotiation/doc/specs/README.md).
