# OAuth 2.0 — Reference Specifications (local copies)

Local copies of the specifications the implementation is verified against,
with source URLs. Per the project doc/specs convention, these are the
canonical reference texts for protocol-accuracy work in this module.

| File | Specification | Source |
|------|---------------|--------|
| [rfc6749.txt](rfc6749.txt) | RFC 6749 — The OAuth 2.0 Authorization Framework (the four grant types, the authorization / token endpoints) | https://www.rfc-editor.org/rfc/rfc6749.txt |
| [rfc6750.txt](rfc6750.txt) | RFC 6750 — The OAuth 2.0 Authorization Framework: Bearer Token Usage (the `Bearer` token type) | https://www.rfc-editor.org/rfc/rfc6750.txt |
| [rfc7591.txt](rfc7591.txt) | RFC 7591 — OAuth 2.0 Dynamic Client Registration Protocol (the `registration` endpoint) | https://www.rfc-editor.org/rfc/rfc7591.txt |
| [rfc7636.txt](rfc7636.txt) | RFC 7636 — Proof Key for Code Exchange by OAuth Public Clients (PKCE: `code_challenge` / `code_verifier`) | https://www.rfc-editor.org/rfc/rfc7636.txt |
| [rfc7662.txt](rfc7662.txt) | RFC 7662 — OAuth 2.0 Token Introspection (the introspection endpoint) | https://www.rfc-editor.org/rfc/rfc7662.txt |
| [openid-connect-core-1_0.html](openid-connect-core-1_0.html) | OpenID Connect Core 1.0 (final, 2014-08-09) — the identity layer on top of OAuth 2.0 (the `id_token`, the discovery document) | https://openid.net/specs/openid-connect-core-1_0.html |

The authorization-code flow (RFC 6749 §4.1), the PKCE challenge/verifier
computation (RFC 7636 §4.1: `code_challenge = BASE64URL(SHA256(code_verifier))`),
and the Bearer token usage (RFC 6750 §2.1) are pinned against the spec
texts in the module's flow tests.
