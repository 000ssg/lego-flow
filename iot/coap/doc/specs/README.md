# CoAP — Reference Specifications (local copies)

Local copies of the specifications the implementation is verified against,
with source URLs. Per the project doc/specs convention, these are the
canonical reference texts for protocol-accuracy work in this module.

| File | Specification | Source |
|------|---------------|--------|
| [rfc7252.txt](rfc7252.txt) | RFC 7252 — The Constrained Application Protocol (CoAP) | https://www.rfc-editor.org/rfc/rfc7252.txt |
| [rfc7641.txt](rfc7641.txt) | RFC 7641 — Observing Resources in the Constrained Application Protocol (CoAP) | https://www.rfc-editor.org/rfc/rfc7641.txt |
| [rfc7959.txt](rfc7959.txt) | RFC 7959 — Block-Wise Transfers in the Constrained Application Protocol (CoAP) | https://www.rfc-editor.org/rfc/rfc7959.txt |
| [rfc6690.txt](rfc6690.txt) | RFC 6690 — Constrained RESTful Environments (CoRE) Link Format | https://www.rfc-editor.org/rfc/rfc6690.txt |

The CoAP message format (RFC 7252 §3: the 4-byte header with ver/type/tkl/
code/token-length, the 16-bit message id, and the token) and the
CON/NON/ACK/RESP code taxonomy are pinned against the RFC text in the
module's frame codec tests.
