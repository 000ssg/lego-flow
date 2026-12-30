# Kafka — Reference Specifications (local copies)

Local copies of the specifications the implementation is verified against,
with source URLs. Per the project doc/specs convention, these are the
canonical reference texts for protocol-accuracy work in this module.

| File | Specification | Source |
|------|---------------|--------|
| [rfc4616.txt](rfc4616.txt) | RFC 4616 — The PLAIN Simple Authentication and Security Layer (SASL) Mechanism (Kafka SASL/PLAIN) | https://www.rfc-editor.org/rfc/rfc4616.txt |
| [rfc7802.txt](rfc7802.txt) | RFC 7802 — The SCRAM-SHA-256 SASL Mechanism (updates RFC 5802; Kafka SASL/SCRAM-SHA-256, the `ScramSha256Server` implementation) | https://www.rfc-editor.org/rfc/rfc7802.txt |

The Kafka wire protocol itself is not an RFC: it is defined by the Apache
Kafka source (`clients/src/main/resources/common/message/*.json` schemas) and
the Kafka Protocol guide (`https://kafka.apache.org/protocol`). The reference
broker for interop is the Apache Kafka Docker image.
