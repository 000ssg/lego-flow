# ftp — Usage

> Tier model: [root doc/USAGE.md](../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../AGENTS.md)

**Branch status**: both branches kept (WIP D-20) — FTP pays per-exchange
data-connection setup, and the service branch's per-exchange channel
cost moved p99 0.30 → 60.75 ms on the eval workload (300 NLST round
trips), past the keep-both threshold. The service branch
(`FtpClientService`/`FtpServerService`) remains the unified default;
high-rate LIST/NLST workloads should select the socket branch,
revisit only if a data-connection reuse protocol (EPSV long-lived)
appears.

## Entry Points

| Class | Role |
|-------|------|
| `FtpServer` | Control loop + data-connection broker; `FtpServerConfig.builder()`, `setFileSystem`, `setAuthenticator`, `start()`, `getPort()` |
| `FtpClient` | `connect(host, port)`, `list`, `get`/`put` (file or stream), MLSD-aware `FtpListParser`/`MlsdParser` |
| `DataConnectionFactory` / `Active` / `Passive` | PORT vs PASV data connections; `SocketDataConnectionSource` / `ServiceDataConnectionSource` per branch |
| `FtpFileSystem` | `InMemoryFileSystem`, `LocalFileSystem` |
| `FtpsConfig` / `FtpsHandler` | Explicit/implicit TLS (AUTH/TLS, PBSH, PBES) |
| Transports | `SocketFtpTransport`, `PipelineFtpTransport`, `InMemoryFtpTransport` |

## Scenarios

### In-memory file server + client

```java
var fs = new InMemoryFileSystem();
var server = new FtpServer(FtpServerConfig.builder().port(0).build());
server.setFileSystem(fs);
server.start();

var client = new FtpClient();
client.connect("127.0.0.1", server.getPort());
client.put(localPath, "/remote.txt");
List<FtpFileEntry> entries = client.list("/");
```

### TLS-protected transfer

Set `ftpsConfig(FtpsConfig)` on the server config and use the matching
`FtpClientConfig` — the `FtpsHandler` performs the AUTH/TLS exchange and
wraps both control and data connections.

## Demos

In the `demos` module (`ssg.legoflow.ftp.demo`): `FtpServerDemo`,
`SimpleFtpClientDemo`, `FileTransferDemo`, `FtpsDemo`, `VirtualFsDemo`,
`DemoFtpAll`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
