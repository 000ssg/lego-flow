# Lego Flow HTTP Auth Basic/Digest

[![Java](https://img.shields.io/badge/Java-25+-orange.svg)](https://www.oracle.com/java/)
[![Maven](https://img.shields.io/badge/Maven-3.9+-blue.svg)](https://maven.apache.org/)
[![License](https://img.shields.io/badge/License-MIT-green.svg)]
[![Tests](https://img.shields.io/badge/Tests-87-brightgreen.svg)]()
[![Version](https://img.shields.io/badge/Version-0.1.0-blue.svg)]()

HTTP Basic Authentication (RFC 7617) and HTTP Digest Authentication (RFC 7616) for the Lego Flow framework.

## Features

- HTTP Basic Auth with Base64 credential decoding
- In-memory user store with plain and hashed password support
- SHA-256 password hashing with per-user salt
- HTTP Digest Auth with MD5 and SHA-256 algorithms
- Quality of Protection: auth and auth-int
- Nonce management with expiry and replay detection
- Nonce count validation to prevent replay attacks

## Usage

```java
// Basic Auth
var userStore = new InMemoryUserStore()
    .addUser("alice", "password", Set.of("admin"));
var basicScheme = new BasicAuthScheme(userStore);
var context = new AuthContext("realm", userStore, null);

// Digest Auth
var nonceManager = new NonceManager(Duration.ofMinutes(5));
var digestScheme = new DigestAuthScheme(nonceManager, "SHA-256", "auth");
```

## Tests: 87

## Documentation

- [Architecture](doc/ARCHITECTURE.md) | [Requirements](doc/REQUIREMENTS.md) | [Compliance](doc/COMPLIANCE.md) | [Specifications](doc/specs/README.md)
- [HTTP Auth README](../README.md) | [Auth Module README](../../README.md) | [Root README](../../../README.md)
