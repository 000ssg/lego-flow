# Lego Flow HTTP Auth Core

[![Java](https://img.shields.io/badge/Java-25+-orange.svg)](https://www.oracle.com/java/)
[![Maven](https://img.shields.io/badge/Maven-3.9+-blue.svg)](https://maven.apache.org/)
[![License](https://img.shields.io/badge/License-MIT-green.svg)]
[![Tests](https://img.shields.io/badge/Tests-132-brightgreen.svg)]()
[![Version](https://img.shields.io/badge/Version-0.1.0-blue.svg)]()

Core authentication framework for the Lego Flow HTTP Auth module. Provides the pluggable authentication scheme architecture, session management, and JWT token handling.

## Features

- Sealed `AuthCredentials` and `AuthResult` types for exhaustive pattern matching
- Pluggable `AuthenticationScheme` interface with case-insensitive registry
- `AuthFilter` for automated Authorization header parsing
- `AuthMiddleware` for protecting HTTP handlers with path exclusion and role-based access
- Cookie-based session management with configurable expiry and SameSite support
- JWT token generation/validation from scratch (HS256, RS256) with no external dependencies

## Usage

```java
// Register authentication schemes
var registry = new AuthSchemeRegistry();
registry.register(basicScheme);
registry.register(bearerScheme);

// Protect endpoints
var filter = new AuthFilter(registry, AuthContext.ofRealm("api"));
var middleware = new AuthMiddleware(handler, filter, Set.of("/public"), Set.of("admin"));

// JWT tokens
var jwt = JwtTokenProvider.hmac256("secret-key-32-bytes-minimum!!!!!", "issuer", Duration.ofHours(1));
String token = jwt.generateToken("alice", Map.of("role", "admin"));
Optional<Map<String, Object>> claims = jwt.validateToken(token);
```

## Tests: 134

## Documentation

- [Architecture](doc/ARCHITECTURE.md) | [Requirements](doc/REQUIREMENTS.md) | [Compliance](doc/COMPLIANCE.md) | [Specifications](doc/specs/README.md)
- [HTTP Auth README](../README.md) | [Auth Module README](../../README.md) | [Root README](../../../README.md)
