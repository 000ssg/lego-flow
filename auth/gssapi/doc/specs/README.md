# GSS-API — Reference Specifications (local copies)

Local copies of the specifications the implementation is verified against,
with source URLs. Per the project doc/specs convention, these are the
canonical reference texts for protocol-accuracy work in this module.

| File | Specification | Source |
|------|---------------|--------|
| [rfc2743.txt](rfc2743.txt) | RFC 2743 — Generic Security Service Application Program Interface (GSS-API) V2 (the API surface: init_sec_context / accept_sec_context, the token exchange) | https://www.rfc-editor.org/rfc/rfc2743.txt |
| [rfc4121.txt](rfc4121.txt) | RFC 4121 — The Kerberos Version 5 Generic Security Service Application Program Interface (GSS-API) Mechanism (the `gss-kerb-v5` token grammar — implemented via the JDK Kerberos provider) | https://www.rfc-editor.org/rfc/rfc4121.txt |
| [rfc4178.txt](rfc4178.txt) | RFC 4178 — The Simple and Protected GSS-API Negotiation Mechanism (SPNEGO) (the token exchange, the mechListMIC) | https://www.rfc-editor.org/rfc/rfc4178.txt |

The GSS-API token exchange (RFC 2743 §8: init/accept token pairs) and the
SPNEGO negotiation token layout (RFC 4178 §4: negTokenInit / negTokenResp
with the mechanism list) are pinned against the RFC texts in the module's
token codec tests.
