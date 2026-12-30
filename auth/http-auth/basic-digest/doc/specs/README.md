# HTTP Basic/Digest Auth — Reference Specifications (local copies)

Local copies of the specifications the implementation is verified against,
with source URLs. Per the project doc/specs convention, these are the
canonical reference texts for protocol-accuracy work in this module.

| File | Specification | Source |
|------|---------------|--------|
| [rfc7617.txt](rfc7617.txt) | RFC 7617 — The 'Basic' HTTP Authentication Scheme (the `Basic` scheme: `Base64(user:pass)`) | https://www.rfc-editor.org/rfc/rfc7617.txt |
| [rfc7616.txt](rfc7616.txt) | RFC 7616 — HTTP Digest Access Authentication (the `Digest` scheme: the nonce/nc/cnonce/response computation) | https://www.rfc-editor.org/rfc/rfc7616.txt |

The Authorization header grammar and the digest response computation
(RFC 7616 §3.3: `HA1 = MD5(user:realm:pass)`, `response = MD5(HA1:nc:nonce:…:`)
are pinned against the RFC texts in the module's credential tests.
