# HTTP SPNEGO Auth — Reference Specifications (local copies)

Local copies of the specifications the implementation is verified against,
with source URLs. Per the project doc/specs convention, these are the
canonical reference texts for protocol-accuracy work in this module.

| File | Specification | Source |
|------|---------------|--------|
| [rfc4559.txt](rfc4559.txt) | RFC 4559 — SPNEGO-based Kerberos and NTLM HTTP Authentication in Microsoft Windows (the `Negotiate` scheme over HTTP) | https://www.rfc-editor.org/rfc/rfc4559.txt |
| [rfc4178.txt](rfc4178.txt) | RFC 4178 — The Simple and Protected GSS-API Negotiation Mechanism (SPNEGO) (the token exchange; the same RFC as in the [gssapi module](../../gssapi/doc/specs/README.md)) | https://www.rfc-editor.org/rfc/rfc4178.txt |

The `Negotiate` challenge/response exchange (RFC 4559 §2: the base64
SPNEGO token in the `Authorization` header) is pinned against the RFC
texts in the module's exchange tests.
