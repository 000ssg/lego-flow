# HTTP Auth SSO — Requirements

## Original Request

> Implement SSO federation with JWT-based sessions, reverse proxy SSO with header injection, and SAML 2.0 assertion parsing.

## Requirements

1. SsoConfig with domain, cookie name, session timeout, trusted services, secure cookie flag
2. SsoSession tracking authenticated services and session attributes
3. SsoManager with login (JWT cookie), validateSession (cookie extraction + JWT validation), logout (invalidate + clear cookie + return services for propagation)
4. SsoManager implements AutoCloseable for cleanup
5. Expired session cleanup
6. ReverseProxySsoConfig with customizable header names and trusted proxies
7. AuthHeaderInjector for injecting user/roles/email/name headers
8. Header stripping to prevent header spoofing from untrusted sources
9. ReverseProxySso extracting AuthPrincipal from proxy headers
10. Backend request preparation: strip then inject
11. SamlConfig record with entityId, ssoUrl, certificate, nameIdFormat
12. SamlAssertionParser parsing NameID, Issuer, Attributes, Conditions from XML
13. Base64-encoded SAML response support
14. Issuer validation against config
15. Principal conversion from SAML assertions with role extraction
16. All public classes with Javadoc @since 0.1.0

## Implementation

- 8 test classes, 103 tests total
- SAML XML parsing uses simple string searching (no external XML library)
- Supports saml:, saml2:, and unprefixed namespace variants

## 2026-12-18: docs — volatile-content removal

- `AGENTS.md` — the test-count lines removed; the count lives in the `README.md` Tests badge.

## 2026-12-30: Documentation audit (task #27, S1) — trusted-proxy line → ❌, logout line → ⚠️ Partial, after code verification

- Trusted proxy: `trustedProxies`/`requireProxy` are config fields never
  consulted by any logic; `extractPrincipal()` trusts the auth headers
  regardless of requester, and the HttpRequest type has no peer-address
  member, so source-based filtering is structurally impossible at this layer
  (the header-STRIP leg is what actually prevents spoofing in the proxy
  flow). Line → ❌ Not implemented with the mechanism.
- Logout: the cookie clearing is real, but propagation is only the RETURNED
  set of service URLs — no code performs the propagation. Line → ⚠️ Partial.

AGENTS.md's SsoManager / ReverseProxySsoConfig lines updated to match (pointing
at doc/COMPLIANCE.md).

## 2026-12-30: doc/specs pin — reference specs pinned locally (task #48)

doc/specs: SAML 2.0 core (Assertions and Protocols) + Bindings — the individual OASIS PDFs 404, so both were extracted from the official OASIS complete-set zip (saml-2.0-os.zip). doc/specs/README.md documents the content with source URLs. README.md Documentation section + doc/COMPLIANCE.md now reference doc/specs (project-wide doc/specs rule, root AGENTS.md).
