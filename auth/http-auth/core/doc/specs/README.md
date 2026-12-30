# HTTP Auth (core) — Reference Specifications (local copies)

Local copies of the specifications the implementation is verified against,
with source URLs. Per the project doc/specs convention, these are the
canonical reference texts for protocol-accuracy work in this module.

| File | Specification | Source |
|------|---------------|--------|
| [rfc7235.txt](rfc7235.txt) | RFC 7235 — Hypertext Transfer Protocol (HTTP/1.1): Authentication (the scheme parsing, the WWW-Authenticate / Authorization header fields, credential extraction) | https://www.rfc-editor.org/rfc/rfc7235.txt |
| [rfc7519.txt](rfc7519.txt) | RFC 7519 — JSON Web Token (JWT) (the JOSE header/payload/signature structure, the standard claims) | https://www.rfc-editor.org/rfc/rfc7519.txt |
| [rfc7515.txt](rfc7515.txt) | RFC 7515 — JSON Web Signature (JWS) (the JWS Compact / JSON Serialization syntax, the signing/verification) | https://www.rfc-editor.org/rfc/rfc7515.txt |

The `WWW-Authenticate` challenge parsing (RFC 7235 §2.1: the scheme plus
the auth-param list) and the JWS Compact Serialization layout
(`BASE64URL(header).BASE64URL(payload).BASE64URL(signature)` — RFC 7515
§3.1) are pinned against the RFC texts in the module's parser tests.
