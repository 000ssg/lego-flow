# Telnet Gateway — Reference Specifications (pointer only)

The telnet-gateway module carries no wire protocol of its own: it relays
client connections to a telnet target and performs the Telnet option
negotiation on the client's behalf. Its wire contract is therefore the
Telnet protocol itself, which is pinned in the sibling modules:

- [telnet-base/doc/specs](../telnet-base/doc/specs/README.md) — RFC 854 (the
  protocol core: IAC, WILL/WONT/DO/DONT, the data stream rules)
- [telnet-negotiation/doc/specs](../telnet-negotiation/doc/specs/README.md)
  — the option specifications (NAWS, TTYPE, ECHO, …)

No separate local copy is stored here; the sibling `doc/specs` directories
are the canonical reference texts for protocol-accuracy work in this module.
