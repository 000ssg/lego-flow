# HTTP Auth SPNEGO — Requirements

## Original Request

> Implement HTTP Negotiate (SPNEGO) authentication per RFC 4559, bridging the shared GSSAPI module to HTTP authentication with realm stripping support.

## Requirements

1. NegotiateAuthScheme implementing AuthenticationScheme with scheme name "Negotiate"
2. Extract SPNEGO token from `Authorization: Negotiate <base64>` header
3. Case-insensitive scheme name matching in Authorization header
4. Base64 decode the token; return failure on invalid encoding
5. Detect SPNEGO token wrapper and extract inner mechanism token via SpnegoTokenHandler
6. Create server-side GSS context via GssContextFactory and process mechanism token
7. Return Success with AuthPrincipal on established context
8. Return Challenge with continuation token when context is not yet established
9. WWW-Authenticate: Negotiate challenge header generation
10. Credential extraction returning Bearer-style credentials with the SPNEGO token
11. SpnegoConfig with builder pattern combining GssConfig and stripRealmFromPrincipal (default: true)
12. SpnegoConfig.of(gssConfig) factory method for default configuration
13. Realm stripping: "user@EXAMPLE.COM" becomes "user" when enabled
14. All public classes with Javadoc @since 0.1.0

## Implementation

- 2 test classes, 29 tests total
- Delegates GSS-API context establishment to the shared gssapi module
- Uses GssContextWrapper (AutoCloseable) for proper resource cleanup

## 2026-12-18: docs — volatile-content removal

- `AGENTS.md` — the test-count lines removed; the count lives in the `README.md` Tests badge.

## 2026-12-18: Deterministic branch-coverage lift — 80.95% → 84.13%

Part of the coverage-variance effort (CI 135790202944 gate failure on run-to-run
measurement variance; root AGENTS.md D-55): lift every module ≤ 82.2% above 82%
with ≥ 0.5% headroom, by DETERMINISTIC tests only. The only in-scope uncovered
lines were the pure realm-stripping contract of `NegotiateAuthScheme.stripRealm`
(both arms) — the KDC-bound GSS exchange stays uncovered (no KDC in the test
environment, module policy).

- `NegotiateAuthScheme` (PRODUCTION, visibility only) — `stripRealm` made
  package-private (was private) with a javadoc note naming its single production
  caller (the success branch of `authenticate`); no behavior change.
- `NegotiateAuthSchemeCoverageTest` +1 — `testStripRealmBothArms`: realm stripped
  (`user@EXAMPLE.COM` → `user`), no `@` returned unchanged, and the
  `atIndex > 0` guard arm (`@EXAMPLE.COM` unchanged).

**Result**: 71 tests (was 70), 0 failures; line coverage 80.95% → 84.13%
(53/63) on a single local run — deterministic, no variance surface.

README Tests badge: 70 → 71.

## 2026-12-30: Documentation audit (task #27, S1) — §4 multi-round-trip line demoted to ⚠️ Partial after code verification

The line claimed the SPNEGO continuation flow works; verification found
`authenticate()` computes the GSS response token but DISCARDS it when the
context is not yet established, so the continuation 401 is a bare
`WWW-Authenticate: Negotiate` with no server token — a real client cannot
complete negotiation (RFC 4559 §2 requires the SPNEGO token in the
continuation 401). Line demoted with the mechanism; Known Limitations bullet
added.

## 2026-12-30: doc/specs pin — reference specs pinned locally (task #48)

doc/specs: RFC 4178 (Kerberos V5 CNAME) + RFC 4559 (SPNEGO) local copies. doc/specs/README.md documents the content with source URLs. README.md Documentation section + doc/COMPLIANCE.md now reference doc/specs (project-wide doc/specs rule, root AGENTS.md).
