
# Lego Flow LDAP Module

[![Java](https://img.shields.io/badge/Java-25+-orange.svg)](https://www.oracle.com/java/)
[![Maven](https://img.shields.io/badge/Maven-3.9+-blue.svg)](https://maven.apache.org/)
[![License](https://img.shields.io/badge/License-MIT-green.svg)]()
[![Tests](https://img.shields.io/badge/Tests-181-brightgreen.svg)]()
[![Version](https://img.shields.io/badge/Version-0.1.0-SNAPSHOT-blue.svg)]()

LDAP v3 protocol module for the Lego Flow framework, providing BER codec, stream-based client core, and service-branch client/server with pluggable directory backend.

## Overview

This module implements LDAP v3 (RFC 4511) from scratch, enabling Java applications to build LDAP clients and servers for directory services. The architecture layers protocol handling on top of BER/ASN.1 encoding shared with the `network-common` module and the service branch on top of the `service` module's channel pipeline:

```
LdapClientService / LdapService (service branch)
  → PipelineLdapTransport + ByteTransportStreamAdapter
    → LdapClient / LdapRequestDispatcher (transport-agnostic core)
      → Controls (paged results, sort)
        → Protocol (17 operation records, LdapMessage, LdapResult)
          → DN / Filter Parsing (RFC 4514, RFC 4515)
            → BER Codec (LdapCodec, LdapFilterCodec)
              → network-common (BER/ASN.1 primitives)
```

## Features

- **LDAP v3 (RFC 4511)** — full protocol implementation with all 17 operations
- **BER codec** — dual-mode: static one-shot encode/decode (thread-safe) and stream-oriented ByteBuffer accumulation (per-connection)
- **All 17 operations** — Bind, Unbind, Search, Modify, Add, Delete, ModifyDN, Compare, Abandon, Extended, plus response variants
- **DN parsing (RFC 4514)** — distinguished name parsing with proper escaping/unescaping
- **Search filters (RFC 4515)** — sealed hierarchy: and, or, not, equality, substring, comparison, present, approx, extensible match
- **Controls** — paged results and sort controls
- **Client** — `LdapClient` stream-based core (`fromStreams`), driven by `LdapClientService` over the service channel pipeline
- **Service-branch client** — `LdapClientService` on the `SelectableChannelManager`: non-blocking TCP, bounded connect timeout, read timeout
- **Service-branch server** — `LdapService` on the manager's selector with pluggable `DirectoryBackend` and `LdapRequestDispatcher` as the transport-agnostic server core
- **In-memory backend** — ConcurrentHashMap-based directory for testing and development
- **Sealed hierarchies** — `LdapProtocolOp` (17 records) and `SearchFilter` use sealed interfaces

## Quick Start

### Start a service-branch server with in-memory backend

```java
var backend = new InMemoryDirectoryBackend();
backend.addEntry("dc=example,dc=com", List.of(
    LdapAttribute.of("objectClass", "top", "domain"),
    LdapAttribute.of("dc", "example")
));

var ctx = new DefaultServiceContext(ServiceUser.anonymous());
var manager = new SelectableChannelManager(ctx, 8192, 50);
ctx.setAttribute("channelManager", manager);
manager.startEventLoop();

var server = LdapService.builder("0.0.0.0", 389).backend(backend).build();
server.connect(ctx);
// server is accepting; server.localPort() is the bound port
```

### Connect a service-branch client, bind, and search

```java
var clientService = LdapClientService.builder("localhost", 389)
        .connectTimeout(5000)
        .readTimeout(30_000)
        .build();
clientService.connect(ctx);
var client = clientService.getClient();

client.bind("cn=admin,dc=example,dc=com", "secret");
var results = client.search("dc=example,dc=com",
        SearchScope.WHOLE_SUBTREE,
        SearchFilter.equalityMatch("objectClass", "person"));
for (var entry : results) {
    System.out.println(entry.objectName());
}
clientService.disconnect(ctx);
```

### Add and modify entries

```java
client.add("cn=alice,dc=example,dc=com", List.of(
    LdapAttribute.of("objectClass", "person"),
    LdapAttribute.of("cn", "alice"),
    LdapAttribute.of("sn", "Smith")
));

client.modify("cn=alice,dc=example,dc=com", List.of(
    new ModifyRequest.Change(ModifyRequest.ModifyOperation.REPLACE,
        LdapAttribute.of("mail", "alice@example.com"))));
```

### Search with filters

```java
var filter = SearchFilter.and(
    SearchFilter.equalityMatch("objectClass", "person"),
    SearchFilter.substring("cn", "ali", null, null)
);
var results = client.search("dc=example,dc=com",
        SearchScope.WHOLE_SUBTREE, filter);
```

## Transport

The module runs on the service channel pipeline only. `PipelineLdapTransport`
is the BER-accumulator transport (client and server); inbound data feeds the
`LdapCodec` accumulator directly (the pipeline-codec contract) and outbound
data rides the transport ring. The stream view for the client core is the
service module's shared `ByteTransportStreamAdapter` (SOTE-while-open, `-1`
only on true EOF). The single-channel profile was A/B-evaluated against the
former direct-socket implementation — the service branch led on every metric
(median throughput 10589.71 vs 9663.98 searches/s; p99 0.17 vs 0.35 ms), so
the socket branch was removed (decision D-21, `doc/plans/enforce_dpdf/WIP.md`).

## Package Structure

```
- ssg.legoflow.network.ldap/
    - codec/ — BER encoder/decoder for LDAP messages, filter BER codec
    - protocol/ — All 17 operation records, LdapMessage, LdapResult, result codes, attributes
    - dn/ — Distinguished name parsing per RFC 4514
    - filter/ — Search filter sealed hierarchy and parser per RFC 4515
    - control/ — LDAP controls (paged results, sort)
    - client/ — LdapClient stream-based core (bind, search, modify, add, delete, compare, extended)
    - server/ — LdapRequestDispatcher, directory backend interface, in-memory backend
    - service/ — LdapClientService / LdapService and their channel handlers
    - transport/ — LdapTransport SPI, PipelineLdapTransport, InMemoryLdapTransport
```

## Dependencies

This module depends on:
- `lego-flow-service` — service channel pipeline (service branch)
- `network-common` — shared BER/ASN.1 codec (BerEncoder, BerDecoder, BerTag, BerLength)
- `slf4j-api` — logging

---

**Part of the [Lego Flow](../../README.md) framework.**

## Documentation

- [Architecture](doc/ARCHITECTURE.md) | [Requirements](doc/REQUIREMENTS.md) | [Compliance](doc/COMPLIANCE.md)
- [Root README](../../README.md) | [Root Architecture](../../doc/ARCHITECTURE.md)
