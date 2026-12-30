# SSO (SAML 2.0 + Reverse-Proxy Headers) — Reference Specifications (local copies)

Local copies of the specifications the implementation is verified against,
with source URLs. Per the project doc/specs convention, these are the
canonical reference texts for protocol-accuracy work in this module.

The two PDFs are the official files from the OASIS SAML 2.0 standard set
(`saml-2.0-os.zip`); the SAML Protocol is contained in the Core document
("Assertions and Protocols").

| File | Specification | Source |
|------|---------------|--------|
| [saml-core-2.0-os.pdf](saml-core-2.0-os.pdf) | SAML V2.0 Core — Assertions and Protocols (NameID, Issuer, AttributeStatement, EncryptedAssertion, AuthnRequest, LogoutRequest — the elements this module parses and emits) | https://docs.oasis-open.org/security/saml/v2.0/saml-2.0-os.zip |
| [saml-bindings-2.0-os.pdf](saml-bindings-2.0-os.pdf) | SAML V2.0 Bindings (the HTTP-POST binding: the `SAMLRequest` / `SAMLResponse` form parameters, the RelayState) | https://docs.oasis-open.org/security/saml/v2.0/saml-2.0-os.zip |

**Pointer (not cached):** the de-facto reverse-proxy SSO header conventions
(this module's header-based leg) are defined by each proxy, not by a single
specification: nginx (`auth_request`, `X-Forwarded-User` —
https://nginx.org/en/docs/http/ngx_auth_request.html), Traefik ForwardAuth
(https://doc.traefik.io/traefik/middlewares/forwardauth/), Apache
mod_auth_openidc (https://github.com/zmartino/mod_auth_openidc), Authelia
(https://www.authelia.com/configuration/), Authentik, and Keycloak
Gatekeeper. The module pins these by vendor documentation rather than a
normative document.

The SAML element names and namespaces (urn:oasis:names:tc:SAML:2.0:*) and
the POST-binding form layout (RFC 3986 application/x-www-form-urlencoded)
are pinned against the OASIS texts in the module's parser tests.
