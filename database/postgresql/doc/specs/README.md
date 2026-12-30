# PostgreSQL — Reference Specifications (local copies)

Local copies of the specifications the implementation is verified against,
with source URLs. Per the project doc/specs convention, these are the
canonical reference texts for protocol-accuracy work in this module.

| File | Specification | Source |
|------|---------------|--------|
| [rfc5802.txt](rfc5802.txt) | RFC 5802 — SCRAM-SHA-1 and SCRAM-SHA-256 SASL Mechanisms (the SASL/SCRAM-SHA-256 four-step handshake + the `hi()`/PBKDF2 key derivation) | https://www.rfc-editor.org/rfc/rfc5802.txt |

**Pointer (not cached):** the PostgreSQL v3 frontend/backend protocol itself
is defined by the PostgreSQL documentation, Chapter 55 — *The Wire Protocol*
(`<https://www.postgresql.org/docs/current/protocol.html>`). It is a
version-tracked online manual (no single canonical document), so it is
pinned by URL rather than cached; the reference implementation for interop
is the PostgreSQL server itself. The SCRAM leg of the authentication
handshake is pinned against the cached RFC 5802 text.
