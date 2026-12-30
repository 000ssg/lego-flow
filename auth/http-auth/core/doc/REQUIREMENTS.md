# HTTP Auth Core — Requirements

## Original Request

> Create a complete http-auth module with core sub-module providing pluggable authentication framework, session management, and JWT from scratch using javax.crypto.

## Requirements

1. Pluggable authentication scheme interface with scheme name, authenticate, challenge, and extractCredentials methods
2. Case-insensitive scheme registry using ConcurrentHashMap
3. AuthFilter that parses Authorization header and delegates to registered schemes
4. AuthMiddleware wrapping HttpRequestHandler with path exclusion and role-based access control
5. Sealed AuthCredentials interface with Basic, Bearer, Digest, and None variants
6. Sealed AuthResult interface with Success (principal), Failure (reason), and Challenge (scheme name) variants
7. AuthPrincipal with name, roles (Set), and attributes (Map)
8. AuthContext with realm, UserStore interface, and optional SessionManager
9. Cookie-based session management with HttpSession, SessionStore interface, InMemorySessionStore
10. SessionCookie with SameSite, Secure, HttpOnly, Max-Age, Path, Domain support
11. JWT from scratch: HS256 (javax.crypto.Mac), RS256 (java.security.Signature)
12. JWT claims with JSON serialization/deserialization from scratch (no external JSON library)
13. All classes with Javadoc including @since 0.1.0
14. Thread-safe implementations using ConcurrentHashMap and volatile fields
15. AutoCloseable for SessionManager

## Implementation

- 14 test classes, 134 tests total
- Zero external dependencies beyond slf4j-api
- Uses JDK 24 sealed interfaces and records

## 2026-12-13: doc — AGENTS.md test count refreshed (132)

### Summary

Full local suite run (2026-12-13, all green) regenerated the module's
test-results: 132 tests, vs the 134 recorded in AGENTS.md — the count
drifted from a removed/renamed test. AGENTS.md refreshed to the
run-verified number.

### Verification

- `auth/http-auth/core` suite green; per-class test-results sum to 132.

## 2026-12-18: docs — code-vs-doc verification sweep + badge sync

- `README.md` — Tests badge synced to 132. `AGENTS.md` — the test-count lines removed.

## 2026-12-30: doc/specs pin — reference specs pinned locally (task #48)

doc/specs: RFC 7235 (HTTP Authentication) + RFC 7515/7519 (JWT — the `Authorization: Bearer` tokens) local copies. doc/specs/README.md documents the content with source URLs. README.md Documentation section + doc/COMPLIANCE.md now reference doc/specs (project-wide doc/specs rule, root AGENTS.md).
