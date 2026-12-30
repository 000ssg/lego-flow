# NATS — Reference Specifications (pointer only)

Per the project doc/specs convention, this module pins its specification by
URL. NATS has **no formal specification document**: the protocol is defined
by the reference server implementation and its reference documentation —
the wire commands (`CONNECT`, `PING`, `PONG`, `SUB`, `UNSUB`, `PUB`, the
`+OK` / `-ERR` responses, the INFO JSON) are documented page-by-page, not
in a single normative document to cache.

| Specification | Version | Source |
|---------------|---------|--------|
| NATS Protocol (reference documentation) | the current release documentation | https://docs.nats.io/running-a-nats-service/nats-protocol |
| NATS JetStream (persistent streaming extension) | the current release documentation | https://docs.nats.io/nats-concepts/jetstream |

The reference implementation for interop is the NATS server itself
(the `nats/nats-server` Docker image). The wire commands and the INFO JSON
fields the module parses (`server_id`, `version`, `max_payload`, `connect_urls`)
are pinned against the reference documentation in the module's codec tests.
