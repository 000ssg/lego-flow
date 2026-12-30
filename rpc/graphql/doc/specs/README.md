# GraphQL — Reference Specifications (local copies)

Local copies of the specifications the implementation is verified against,
with source URLs. Per the project doc/specs convention, these are the
canonical reference texts for protocol-accuracy work in this module.

| File | Specification | Source |
|------|---------------|--------|
| [graphql-spec-june2018.html](graphql-spec-june2018.html) | The GraphQL Specification (June 2018, version 2018-06-27) — single-HTML archive of the published spec (pinned at graphql/graphql-spec commit `f6e116ac8e489d63ac7a53d48b03bb914ac3f8be`) | https://spec.graphql.org/June2018/ |
| [graphql-transport-ws-README.md](graphql-transport-ws-README.md) | graphql-transport-ws — the de facto WebSocket subprotocol for GraphQL over WS (`connection_init` / `connection_ack` / `subscribe` / `next` / `error` / `complete` / `ping` / `pong` message types) (pinned at enisdenjo/graphql-ws commit `166b98eca70956af901f7244a0d837c880d7432b`) | https://github.com/enisdenjo/graphql-ws/blob/master/README.md |

The GraphQL-over-HTTP POST contract (JSON body `{query, variables, operationName}`,
application/json response, 400 on parse/validate failure) and the WS
message-type set are pinned against these texts in the module's transport
tests.
