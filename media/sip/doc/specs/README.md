# SIP — Reference Specifications (local copies)

Local copies of the specifications the implementation is verified against,
with source URLs. Per the project doc/specs convention, these are the
canonical reference texts for protocol-accuracy work in this module.

| File | Specification | Source |
|------|---------------|--------|
| [rfc3261.txt](rfc3261.txt) | RFC 3261 — SIP: Session Initiation Protocol (transactions, dialogs, the request/response state machine, header fields) | https://www.rfc-editor.org/rfc/rfc3261.txt |

The SIP message grammar (RFC 3261 §18/§20: request lines, the Via/From/To/
CSeq/Call-ID headers, and the response-branching rules of §17) is pinned
against the RFC text in the module's message codec tests.
