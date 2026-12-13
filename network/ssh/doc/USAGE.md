# ssh — Usage

> Tier model: [root doc/USAGE.md](../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../AGENTS.md)

**Branch status**: both branches kept (WIP D-6) — the first A/B decision
of the enforce_dpdf effort: the socket branch sustained 15.7% higher
throughput (880 vs 742 exchanges/s median) on the 256 B/64 KB echo
workload, past the 10% keep-both threshold. The service branch
(`SshClientService`/`SshServerService`) remains the unified default.

## Entry Points

| Class | Role |
|-------|------|
| `SshClient` | `connect(host, port)` (socket branch) or `connect(SshTransport)` (injected); `openSession()`, channels |
| `SshServer` | `setHostKey(SshKeyPair)`, `setAuthenticator(AuthContext)`, `setShellFactory`, `setCommandFactory`, `bind(port)`, `startExternalAccept()`, `port()` |
| `SessionChannel` | `requestPty`, `requestShell`, `requestExec`, `requestSubsystem` (sftp), env, signals, agent/X11 forwarding |
| `SftpClient` / `SftpServer` | SFTP subsystem |
| `ScpClient` / `ScpServer` | scp file transfer |
| `SshAgent` | ssh-agent protocol (signing requests) |
| `KnownHosts` / `HostKeyFactory` | Host key storage, pinning, and certificate verification |
| Transports | `SshTransport` SPI: `InMemorySshTransport`, `PipelineSshTransport` |

## Scenarios

### In-process server, exec a command

```java
var server = new SshServer();
server.setHostKey(hostKey);
server.setAuthenticator(authContext);
server.setCommandFactory(commandFactory);
server.bind(0);
server.startExternalAccept();

var client = new SshClient();
client.connect("127.0.0.1", server.port());
var session = client.openSession();
session.requestExec("echo hello");
```

### File transfer and terminal sessions

`session.requestSubsystem("sftp")` hands the channel to `SftpClient`
(browse/put/get); `requestPty` + `requestShell` opens an interactive
session (the terminal demo drives a PTY round trip); `SshAgent`
forwards key-signing to an agent socket.

## Demos

In the `demos` module (`ssg.legoflow.ssh.demo`): `SimpleConnectDemo`,
`TerminalSessionDemo`, `SftpBrowseDemo`, `ScpTransferDemo`,
`PortForwardingDemo`, `SshServerDemo`, `DemoSshAll`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
