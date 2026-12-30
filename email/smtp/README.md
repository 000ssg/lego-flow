
# Lego Flow SMTP Module

[![Java](https://img.shields.io/badge/Java-25+-orange.svg)](https://www.oracle.com/java/)
[![Maven](https://img.shields.io/badge/Maven-3.9+-blue.svg)](https://maven.apache.org/)
[![License](https://img.shields.io/badge/License-MIT-green.svg)]
[![Tests](https://img.shields.io/badge/Tests-478-brightgreen.svg)]()
[![Version](https://img.shields.io/badge/Version-0.1.0-SNAPSHOT-blue.svg)]()

SMTP protocol module for the Lego Flow framework, providing complete client and server implementations for email message transfer.

## Overview

This module implements the Simple Mail Transfer Protocol (RFC 5321) with ESMTP extensions, enabling Java applications to send and receive email over SMTP. The protocol core (codec, `SmtpClient` send logic, `SmtpSession` state machine) is transport-agnostic and layers on the `SmtpTransport` byte seam, so both the direct-socket branch and the DP/DF/service branch share one core:

```
SmtpClient / SmtpServer (application layer)
  -> SASL Authentication (PLAIN, LOGIN, CRAM-MD5, XOAUTH2)
    -> ESMTP Extensions (SIZE, 8BITMIME, STARTTLS, PIPELINING, CHUNKING, DSN)
      -> Protocol Codec (command/reply text encoding, dot-stuffing)
        -> SmtpTransport (byte seam: PipelineSmtpTransport, InMemorySmtpTransport;
           the socket branch feeds the same core through socket streams)
```

## Features

- **RFC 5321 SMTP** -- complete client and server implementations
- **ESMTP extensions** -- SIZE, 8BITMIME, STARTTLS, AUTH, PIPELINING, CHUNKING, DSN, ENHANCEDSTATUSCODES, SMTPUTF8
- **SASL authentication** -- PLAIN (RFC 4616), LOGIN, CRAM-MD5 (RFC 2195), XOAUTH2
- **TLS support** -- STARTTLS upgrade (RFC 3207) and implicit TLS on the direct-socket branch (real in-path upgrade: the mid-stream socket swap)
- **Chunked transfer** -- BDAT command (RFC 3030) for large/binary messages
- **Enhanced status codes** -- RFC 3463 / RFC 2034 structured error reporting (X.Y.Z format)
- **Delivery Status Notifications** -- RFC 3461/3464 bounce, delay, and success reports
- **Relay control** -- domain-based restrictions, sender allow/block lists, auth requirement
- **Pluggable message store** -- `MessageStore` interface with in-memory implementation
- **Pluggable handler** -- `SmtpHandler` interface for sender/recipient/message acceptance policies
- **Virtual threads** -- one virtual thread per client connection on the server side
- **Bounded reads on both branches** -- a silent peer fails with `SocketTimeoutException` at the bound (60 s client / 600 s session), it never pins a thread
- **DP/DF/service branch** -- `SmtpClientService` / `SmtpServerService` on the service-manager `DataChannel` pipeline, sharing the exact same `SmtpClient` / `SmtpServer` core as the socket branch (D-28: keep both — the socket branch is the measured high-rate alternative, ≈2.21× client / ≈2.04× server on the full-send workload)
- **JDK-only** -- no external dependencies beyond SLF4J for logging

## Quick Start

### Send a simple email

```java
var config = SmtpClientConfig.builder("smtp.example.com", 587)
    .tlsMode(SmtpClientConfig.TlsMode.STARTTLS)
    .auth("user", "password")
    .build();
try (var client = new SmtpClient(config)) {
    client.connect();
    client.send("sender@example.com",
        List.of("recipient@example.com"),
        "Subject: Test\r\n\r\nHello!");
}
```

### One-shot message submission

```java
var result = MessageSubmission.sendSimple(
    SmtpClientConfig.builder("smtp.example.com", 587)
        .tlsMode(SmtpClientConfig.TlsMode.STARTTLS)
        .auth("user", "password")
        .build(),
    "sender@example.com",
    List.of("recipient@example.com"),
    "Hello Subject",
    "Hello, this is the message body.");
if (!result.success()) {
    System.err.println("Failed: " + result.message());
}
```

### Start an SMTP server

```java
var store = new InMemoryMessageStore();
try (var server = new SmtpServer("localhost", 2525)) {
    server.setMessageStore(store);
    server.setHandler(SmtpHandler.acceptAll());
    server.start();
    // server is now accepting connections on port 2525
}
```

### Authenticated server with relay restrictions

```java
var handler = new SmtpHandler() {
    @Override
    public boolean authenticate(String username, String password) {
        return "user".equals(username) && "pass".equals(password);
    }
    @Override
    public boolean acceptRecipient(String recipient, String sender) {
        return recipient.endsWith("@example.com");
    }
};
var relayConfig = RelayConfig.builder()
    .allowDomain("example.com")
    .requireAuth(true)
    .maxMessageSize(5 * 1024 * 1024)
    .build();

try (var server = new SmtpServer("localhost", 2525)) {
    server.setMessageStore(new InMemoryMessageStore());
    server.setHandler(handler);
    server.setRelayConfig(relayConfig);
    server.start();
}
```

### DP/DF/service branch

```java
var ctx = new DefaultServiceContext(ServiceUser.anonymous());
var manager = new SelectableChannelManager(ctx, 8192, 50);
ctx.setAttribute("channelManager", manager);
manager.startEventLoop();

var store = new InMemoryMessageStore();
var server = SmtpServerService.builder("127.0.0.1", 0, store)
        .name("smtp-server")
        .build();
server.connect(ctx);

var client = SmtpClientService.builder("127.0.0.1", server.localPort())
        .connectTimeout(5000)   // bounded connect (a refused server fails, not hangs)
        .readTimeout(60_000)    // per-read budget (socket-branch SO_TIMEOUT parity)
        .build();
client.connect(ctx);

// The shared SmtpClient core — the full send surface (plaintext-only, see below).
var reply = client.client().send("sender@example.com",
        List.of("recipient@example.com"),
        "Subject: Test\r\n\r\nHello!");

client.disconnect(ctx);
server.disconnect(ctx);
manager.stopEventLoop();
manager.close();
```

## Transport Branches

Both branches share one core (`SmtpClient`/`SmtpConnection` on the client side, the `SmtpSession` state machine + handler + `MessageStore` on the server side); only the byte path differs (D-28):

| Branch | Client | Server | Byte path |
|--------|--------|--------|-----------|
| Direct socket (high-rate) | `SmtpClient.connect` (blocking `Socket`) | `SmtpServer` (own acceptor + virtual thread per session) | Socket streams into the shared core; real in-path TLS (mid-stream STARTTLS swap, IMPLICIT); bounded reads (60 s client / 600 s session) |
| DP/DF/service (unified default) | `SmtpClientService` | `SmtpServerService` | `TcpDataChannel` / `ServerDataChannel` → `PipelineSmtpTransport` → the same shared core (the manager's selector drives the channel; per-client session on a virtual thread) |

**TLS nuance (R-4)**: the service branch is plaintext-only. The mid-stream STARTTLS upgrade (command → byte-path swap mid-session) is the socket branch's in-path shape and is not the whole-channel TLS data filter used for service-branch TLS elsewhere; it is a documented gap, not a branch regression, and the service-branch server never advertises STARTTLS.

The decision and the measurement evidence live in [doc/plans/enforce_dpdf/WIP.md](../../doc/plans/enforce_dpdf/WIP.md) (D-28).

## Package Structure

```
- ssg.legoflow.email.smtp/
    - protocol/ — SMTP command/reply codec, ESMTP extensions, dot-stuffing, enhanced status codes
    - auth/ — SASL authentication: PLAIN, LOGIN, CRAM-MD5, XOAUTH2
    - server/ — SMTP server: session state machine, relay config, message store, handler, the branch-neutral handleConnection seam
    - client/ — SMTP client: connection management, DATA/BDAT transfer, MessageSubmission
    - service/ — Service-branch client and server: SmtpClientService + SmtpClientChannelHandler, SmtpServerService + SmtpServerChannelHandler
    - transport/ — SmtpTransport SPI, PipelineSmtpTransport, InMemorySmtpTransport, SmtpTransportStreamAdapter (bounded stream view)
    - dsn/ — Delivery Status Notifications: report model and MIME generator
```

## Demo Applications

The demo applications live in the top-level `demos` module (`ssg.legoflow.email.smtp.demo`):

1. **[DemoSmtpAll](../../demos/src/main/java/ssg/legoflow/email/smtp/demo/DemoSmtpAll.java)** — Full feature tour
2. **[SimpleSmtpDemo](../../demos/src/main/java/ssg/legoflow/email/smtp/demo/SimpleSmtpDemo.java)** -- Local server and client exchanging a single plain text message
3. **[MultiRecipientDemo](../../demos/src/main/java/ssg/legoflow/email/smtp/demo/MultiRecipientDemo.java)** -- Sending a message to multiple recipients in one transaction
4. **[AuthSmtpDemo](../../demos/src/main/java/ssg/legoflow/email/smtp/demo/AuthSmtpDemo.java)** -- Server with authentication requirement and domain-based relay restrictions

## Dependencies

This module depends on:
- `lego-flow-blocks` -- DP/DF data processing primitives
- `lego-flow-service` -- TCP transport, lifecycle management, virtual threads
- `lego-flow-email-common` -- Shared MIME parsing (RFC 2045-2049)

---

**Part of the [Lego Flow](../../README.md) framework.**

## Documentation

- [Architecture](doc/ARCHITECTURE.md) | [Requirements](doc/REQUIREMENTS.md) | [Compliance](doc/COMPLIANCE.md) | [Specifications](doc/specs/README.md)
- [Root README](../../README.md) | [Root Architecture](../../doc/ARCHITECTURE.md)
