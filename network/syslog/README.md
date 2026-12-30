# Lego Flow Syslog

[![Java](https://img.shields.io/badge/Java-25+-orange.svg)](https://www.oracle.com/java/)
[![Maven](https://img.shields.io/badge/Maven-3.9+-blue.svg)](https://maven.apache.org/)
[![License](https://img.shields.io/badge/License-MIT-green.svg)]
[![Tests](https://img.shields.io/badge/Tests-154-brightgreen.svg)]()
[![Version](https://img.shields.io/badge/Version-0.1.0-blue.svg)]()

RFC 5424 structured syslog protocol implementation with UDP (RFC 5426), TCP (RFC 6587), and TLS (RFC 5425) transports.

## Features

- Full RFC 5424 message format: PRI, VERSION, TIMESTAMP, HOSTNAME, APP-NAME, PROCID, MSGID, STRUCTURED-DATA, MSG
- All 24 facility codes (kern through local7) and 8 severity levels (emergency through debug)
- Structured data with proper escaping and well-known SD-IDs (timeQuality, origin, meta)
- UDP transport: one message per datagram
- TCP transport: octet counting and non-transparent framing
- TLS transport: encrypted syslog over TLS with octet counting
- Two transport branches over one shared codec/framing core: the direct-socket branch (`SyslogSender`/`SyslogCollector`) and the DP/DF/service branch (`SyslogSenderService`/`SyslogCollectorService`, manager-driven channels, bounded-on-both-ways) — A/B measured, both kept (enforce_dpdf D-15)
- High-level SyslogSender and SyslogCollector APIs
- Virtual threads for concurrent connection handling (socket branch); selector-driven channels (service branch)

## Quick Start

### Sending Messages

```java
// UDP sender
try (var sender = SyslogSender.udp("syslog.example.com")) {
    sender.send(Facility.DAEMON, Severity.INFO, "Service started");
}

// TCP sender with structured data
try (var sender = SyslogSender.tcp("syslog.example.com", 514)
        .withHostname("myhost")
        .withAppName("myapp")) {
    var sd = StructuredData.builder("origin")
            .param("ip", "192.168.1.1")
            .build();
    sender.send(Facility.AUTH, Severity.WARNING, "Login failed", List.of(sd));
}
```

### Collecting Messages

```java
var collector = SyslogCollector.builder()
        .udp(514)
        .tcp(514)
        .build();
collector.start(msg -> {
    System.out.printf("[%s.%s] %s%n",
            msg.facility(), msg.severity(), msg.message());
});
```

## Architecture

```
- ssg.legoflow.network.syslog
    - SyslogSender — High-level send API (socket branch)
    - SyslogCollector — High-level collect API (socket branch)
    - protocol/
        - Facility — 24 syslog facility codes
        - Severity — 8 severity levels
        - StructuredData — SD-ELEMENT with ID and params
        - SyslogMessage — Complete RFC 5424 message record
        - SyslogCodec — Encode/decode RFC 5424 format
        - SyslogParseException
    - transport/ — socket branch
        - FramingMode — OCTET_COUNTING, NON_TRANSPARENT
        - SyslogFraming — outbound framing; SyslogFrameDecoder — shared inbound stream parser
        - UdpSender / UdpCollector — UDP datagrams (RFC 5426)
        - TcpSender / TcpCollector — TCP stream (RFC 6587)
        - TlsSender / TlsCollector — TLS (RFC 5425)
        - SyslogTransport — byte-level SPI (extends ByteTransport); InMemorySyslogTransport for tests
    - service/ — DP/DF/service branch
        - SyslogSenderService + SyslogSenderChannelHandler (bounded connect, TLS via shared SslPipelineByteTransport)
        - SyslogCollectorService + SyslogCollectorChannelHandler (accept path, per-client frame decoders)
```

## Demo Applications

The demo application lives in the top-level `demos` module (`ssg.legoflow.network.syslog.demo`):

1. **[DemoSyslogAll](../../demos/src/main/java/ssg/legoflow/network/syslog/demo/DemoSyslogAll.java)** — End-to-end send/collect tour: UDP and TCP transports, RFC 5424 encoding, structured data, all facilities/severities (default: in-house `SyslogCollector`; optionally an external rsyslog/syslog-ng)

## Documentation

- [Architecture](doc/ARCHITECTURE.md) — module design, Mermaid diagrams, transport model
- [Requirements](doc/REQUIREMENTS.md) — technical requirements and commit history
- [Compliance Matrix](doc/COMPLIANCE.md) — RFC 5424/5425/5426/6587 coverage with known limitations
- [Specifications](doc/specs/README.md) — pinned reference specs (local copies, source URLs)
- [Development Guide](CLAUDE.md) — coding conventions and testing practices for Claude
