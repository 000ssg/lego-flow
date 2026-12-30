
# Lego Flow Auth — Authentication Modules

[![Java](https://img.shields.io/badge/Java-25+-orange.svg)](https://www.oracle.com/java/)
[![Maven](https://img.shields.io/badge/Maven-3.9+-blue.svg)](https://maven.apache.org/)
[![License](https://img.shields.io/badge/License-MIT-green.svg)]

Aggregator module for authentication and security implementations in the Lego Flow framework.

## Sub-modules

| Module | Artifact | Description |
|--------|----------|-------------|
| [gssapi](gssapi/) | `lego-flow-gssapi` | GSS-API / Kerberos V5 / SPNEGO primitives |
| [http-auth](http-auth/) | `lego-flow-http-auth` | HTTP authentication (parent POM) |
| [core](http-auth/core/) | `lego-flow-http-auth-core` | Auth framework, sessions, JWT |
| [basic-digest](http-auth/basic-digest/) | `lego-flow-http-auth-basic-digest` | Basic (RFC 7617) + Digest (RFC 7616) |
| [oauth](http-auth/oauth/) | `lego-flow-http-auth-oauth` | OAuth 2.0, PKCE, OpenID Connect |
| [sso](http-auth/sso/) | `lego-flow-http-auth-sso` | Reverse proxy SSO, SAML |
| [spnego](http-auth/spnego/) | `lego-flow-http-auth-spnego` | HTTP Negotiate (SPNEGO) |

## Demo Applications

Runnable demo applications live in the top-level [demos](../demos/) module
(each module's README carries the per-demo breakdown):

| Module | Demo applications (source) |
|--------|----------------------------|
| [gssapi](gssapi/) | [DemoGssapiAll](../demos/src/main/java/ssg/legoflow/auth/gssapi/demo/DemoGssapiAll.java) |
| [core](http-auth/core/) | [DemoHttpAuthCoreAll](../demos/src/main/java/ssg/legoflow/http/auth/demo/DemoHttpAuthCoreAll.java) |
| [basic-digest](http-auth/basic-digest/) | [DemoBasicDigestAll](../demos/src/main/java/ssg/legoflow/http/auth/basic/demo/DemoBasicDigestAll.java) |
| [oauth](http-auth/oauth/) | [DemoOAuthAll](../demos/src/main/java/ssg/legoflow/http/auth/oauth2/demo/DemoOAuthAll.java) |
| [sso](http-auth/sso/) | [DemoSsoAll](../demos/src/main/java/ssg/legoflow/http/auth/sso/demo/DemoSsoAll.java) |
| [spnego](http-auth/spnego/) | [DemoSpnegoAll](../demos/src/main/java/ssg/legoflow/http/auth/spnego/demo/DemoSpnegoAll.java) |

## Build Commands

```bash
# Build all auth modules
mvn test -pl auth/gssapi,auth/http-auth/core,auth/http-auth/basic-digest,auth/http-auth/oauth,auth/http-auth/sso,auth/http-auth/spnego -am

# Gradle
./gradlew :auth:gssapi:test :auth:http-auth:core:test
```
