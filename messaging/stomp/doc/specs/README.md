# STOMP — Reference Specifications (local copies)

Local copies of the specifications the implementation is verified against,
with source URLs. Per the project doc/specs convention, these are the
canonical reference texts for protocol-accuracy work in this module.

| File | Specification | Source |
|------|---------------|--------|
| [stomp-specification-1.2.html](stomp-specification-1.2.html) | STOMP Specification 1.2 (Apache, 2017) — the de facto STOMP protocol definition: CONNECT/CONNECTED, SEND, SUBSCRIBE/UNSUBSCRIBE, BEGIN/COMMIT/ABORT, RECEIPT, and the heart-beat negotiation rules (§5.3) | https://stomp.github.io/stomp-specification-1.2.html |

STOMP has no RFC; the Apache STOMP 1.2 specification is the normative
reference. The frame layout (`<command>\n<headers>\n\n<body>\n\x00`), header
escaping (`\\n`, `\\r`, `\\c`, `\\:`), and the `stomp` magic CONNECTED string
are pinned against the spec text in the module's frame codec tests.
