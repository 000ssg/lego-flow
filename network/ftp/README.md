# Lego Flow FTP Module

[![JDK](https://img.shields.io/badge/JDK-25-blue)](https://openjdk.org/)
[![Tests](https://img.shields.io/badge/Tests-550-brightgreen.svg)]()
[![RFC 959](https://img.shields.io/badge/RFC-959-orange)](https://datatracker.ietf.org/doc/html/rfc959)
[![RFC 4217](https://img.shields.io/badge/RFC-4217-orange)](https://datatracker.ietf.org/doc/html/rfc4217)

FTP (File Transfer Protocol) and FTPS (FTP over TLS) implementation from scratch, supporting both client and server with pluggable filesystems and authentication.

## Features

- **Full FTP client**: connect, login, upload, download, list, rename, delete, mkdir, rmdir
- **FTP server**: virtual threads, pluggable filesystem, configurable authentication
- **FTPS support**: explicit (AUTH TLS) and implicit (port 990) modes
- **Active and passive data connections**: PORT, EPRT, PASV, EPSV
- **Directory listing parsers**: Unix ls -l, Windows DIR, MLSD (RFC 3659)
- **Transfer modes**: ASCII (with CRLF conversion) and binary
- **In-memory filesystem**: for testing and virtual servers
- **Local filesystem**: with chroot security (path traversal protection)
- **Dual transport branches**: direct-socket (high-rate alternative) and the
  DP/DF/service branch (unified default — control channel on the service's
  primary slot, one auxiliary data channel per transfer on the channel
  manager's pipeline); both drive the same protocol core
- **RFC compliance**: 959, 2389, 2428, 3659, 4217

## Quick Start

### FTP Client

```java
try (var client = new FtpClient()) {
    client.connect("ftp.example.com", 21);
    client.login("user", "password");
    client.setPassiveMode(true);
    client.setTransferType(FtpTransferType.BINARY);

    // Upload
    client.put(Path.of("local/file.zip"), "/remote/file.zip");

    // Download
    client.get("/remote/file.zip", Path.of("downloaded.zip"));

    // List files
    List<FtpFileEntry> files = client.list("/remote");
}
```

### FTP Server

```java
var config = FtpServerConfig.builder()
    .host("0.0.0.0").port(2121).build();
var fs = new InMemoryFileSystem();

try (var server = new FtpServer(config)) {
    server.setFileSystem(fs);
    server.setAuthenticator(FtpAuthenticator.singleUser("user", "pass"));
    server.start();
}
```

### FTPS Client

```java
try (var client = new FtpClient()) {
    client.connect("ftps.example.com", 21);
    client.enableTls(FtpsConfig.trustAll());
    client.login("user", "password");
}
```

### Service branch (DP/DF)

The same protocol core runs on the channel manager's pipeline: the control
channel rides the service's primary slot, and every transfer opens a
short-lived auxiliary data channel on the same pipeline.

```java
var ctx = new DefaultServiceContext(ServiceUser.anonymous());
var manager = new SelectableChannelManager(ctx, 8192, 50);
ctx.setAttribute("channelManager", manager);
manager.startEventLoop();

var client = FtpClientService.builder("127.0.0.1", 21).build();
client.connect(ctx);
try {
    var ftp = client.getClient(); // the shared FtpClient core
    ftp.login("user", "password");
} finally {
    client.disconnect(ctx);
}
```

## Transport branches

The module ships two transport branches that drive the same protocol core:

- **Direct socket** — `FtpClient`/`FtpServer` on raw `Socket`/`ServerSocket`
  (blocking, `SO_TIMEOUT`-bounded). The high-rate/low-latency alternative:
  in the module A/B evaluation it ran ~12× the exchange rate of the service
  branch (5342 vs 433 exchanges/s on a 300-NLST + 10×256 KiB STOR loopback
  workload; p99 0.30 ms vs 60.75 ms).
- **DP/DF/service** — `FtpClientService`/`FtpServerService` on the
  `SelectableChannelManager` pipeline (non-blocking channels, selector-
  driven). The unified default: bounded on both read and write, composable
  with the service manager, and the shape every other protocol module's
  service branch follows.

Both branches are verified against each other by cross-branch E2E tests
(login, LIST, 256 KiB STOR/RETR round trip, MLSD, DELE, NLST — passive and
active modes, in both directions and service↔service).

## Packages

| Package | Description |
|---------|-------------|
| `protocol` | FTP commands, reply codes, transfer types, codec |
| `data` | Active/passive data connections, transfer handling |
| `security` | FTPS/TLS configuration and negotiation |
| `client` | FTP client, directory listing parsers |
| `server` | FTP server, filesystem implementations |
| `service` | DP/DF/service branch: client/server services, auxiliary data-channel plumbing |
| `transport` | Transport SPI (`FtpTransport` = `ByteTransport` + address view, in-memory pair) |

Demo applications (`DemoFtpAll`, `FtpServerDemo`, `FileTransferDemo`, `FtpsDemo`, `VirtualFsDemo`) live in the top-level `demos` module (`ssg.legoflow.ftp.demo`).

## Dependencies

- `lego-flow-blocks` (core data processing)
- `lego-flow-service` (TCP transport)
- SLF4J (logging)
- JUnit 5, AssertJ (testing)

## Documentation

- [Architecture](doc/ARCHITECTURE.md) | [Requirements](doc/REQUIREMENTS.md) | [Compliance](doc/COMPLIANCE.md) | [Specifications](doc/specs/README.md)
- [Root README](../README.md) | [Root Architecture](../../doc/ARCHITECTURE.md)
