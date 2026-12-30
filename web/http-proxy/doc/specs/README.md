# HTTP Proxy — Reference Specifications (local copies)

Local copies of the specifications the implementation is verified against,
with source URLs. Per the project doc/specs convention, these are the
canonical reference texts for protocol-accuracy work in this module.

| File | Specification | Source |
|------|---------------|--------|
| [rfc9110.txt](rfc9110.txt) | RFC 9110 — HTTP Semantics (forward-proxy request form, `CONNECT` method, absolute-URI requests, proxy status codes 407/502/503/504) | https://www.rfc-editor.org/rfc/rfc9110.txt |

The `CONNECT` method semantics (RFC 9110 §9.2.8), the absolute-URI request
target form (§3.2.3), and the proxy-specific status codes are pinned against
this text in the module's proxy tests.
