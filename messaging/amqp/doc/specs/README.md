# AMQP 1.0 — Reference Specifications (local copies)

Local copies of the specifications the implementation is verified against,
with source URLs. Per the project doc/specs convention, these are the
canonical reference texts for protocol-accuracy work in this module.

| File | Specification | Source |
|------|---------------|--------|
| [amqp-core-complete-v1.0-os.pdf](amqp-core-complete-v1.0-os.pdf) | AMQP 1.0 Core Specification, OASIS Standard v1.0 (complete spec: types §3, transport §5, messaging §5.3, sessions/links/transactions/security) — ISO/IEC 19464:2014 | http://docs.oasis-open.org/amqp/core/v1.0/os/amqp-core-complete-v1.0-os.pdf |

The container protocol (open-frame, performative type codes, `amqp:` type
encoding, `:0`/`:1` symbol encoding) is pinned against the OASIS text in the
module's frame codec tests.
