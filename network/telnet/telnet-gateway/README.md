# Lego Flow Telnet — Gateway

[![Java](https://img.shields.io/badge/Java-25+-orange.svg)](https://www.oracle.com/java/)
[![Maven](https://img.shields.io/badge/Maven-3.9+-blue.svg)](https://maven.apache.org/)
[![License](https://img.shields.io/badge/License-MIT-green.svg)]
[![Tests](https://img.shields.io/badge/Tests-104-brightgreen.svg)]()
[![Version](https://img.shields.io/badge/Version-0.3.0--SNAPSHOT-blue.svg)]()

Bridges Telnet protocol to terminal emulators.

## Features

- `TelnetGateway` — high-level bridge between Telnet protocol and terminal emulation
- Automatic IAC stripping on input (protocol → terminal)
- Automatic IAC escaping on output (terminal → peer)
- Automatic option negotiation (ECHO, SUPPRESS_GO_AHEAD, TTYPE, NAWS, BINARY, LINEMODE, NEW_ENV, TERMINAL_SPEED)
- Echo control (enable/disable)
- **Sealed event hierarchy** — type-safe events with structured data (replaces enum-based events)
- DM (Data Mark) synchronization per RFC 854
- Null-safe operations (feed/null, send/null, forTerminal(null))
- Auto-flush on `feed()` — data flows through immediately
- Accessor methods for all handler components
- Custom negotiator support
- **DP/DF/service branch** — `TelnetClientService` / `TelnetServerService` on the service-manager `DataChannel` pipeline, sharing the exact same `TelnetConnection` / `TelnetGateway` core as the socket branch (D-24: keep both — the socket branch is the measured high-rate alternative, ≈1.7× client / ≈1.8× server on the echo-stream workload)

## Gateway Events (Sealed Interface)

All events implement `TelnetGateway.GatewayEvent` sealed interface:

```java
sealed interface GatewayEvent permits
    ConnectedEvent, DisconnectedEvent, NegotiatedEvent,
    ResizeEvent, TtyEvent, CommandEvent, DmEvent,
    BinaryEvent, EnvEvent, LineEvent,
    LinemodeActiveEvent, LinemodeInactiveEvent {
    String typeLabel();
}
```

Each event carries structured data:

```java
// Pattern match on events
gateway.addListener(event -> {
    if (event instanceof GatewayEvent.ResizeEvent e) {
        System.out.println("Resized to " + e.cols() + "x" + e.rows());
    } else if (event instanceof GatewayEvent.TtyEvent e) {
        System.out.println("Terminal type: " + e.type());
    } else if (event instanceof GatewayEvent.BinaryEvent e) {
        System.out.println("Binary: local=" + e.localBinary() + " remote=" + e.remoteBinary());
    } else if (event instanceof GatewayEvent.EnvEvent e) {
        System.out.println("Env: " + e.name() + "=" + e.variable());
    } else if (event instanceof GatewayEvent.LineEvent e) {
        System.out.println("Line: " + e.line());
    } else if (event instanceof GatewayEvent.DmEvent e) {
        System.out.println("DM: " + e.typeLabel());
    }
});
```

| Event | Data | When Fired |
|-------|------|------------|
| `ConnectedEvent` | — | Connection established |
| `DisconnectedEvent` | — | Connection closed |
| `NegotiatedEvent` | `optionCode` | Option negotiation complete |
| `ResizeEvent` | `cols`, `rows` | NAWS resize via peer |
| `TtyEvent` | `type` | Peer sends terminal type (TTYPE IS) |
| `CommandEvent` | `command` | Single-byte Telnet command received |
| `DmEvent` | `isSync` | DM received / DM sync confirmed |
| `BinaryEvent` | `localBinary`, `remoteBinary` | Binary mode state change |
| `EnvEvent` | `name`, `variable` | New environment variable received |
| `LineEvent` | `line` | Line submitted via LINEMODE |
| `LinemodeActiveEvent` | — | LINEMODE activated |
| `LinemodeInactiveEvent` | — | LINEMODE deactivated |

## Quick Start

### Gateway (shared by both transport branches)

```java
TerminalConfig config = TerminalConfig.builder()
        .rows(24).cols(80).build();
Terminal terminal = VT100Terminal.create(config);

TelnetGateway gateway = TelnetGateway.forTerminal(terminal)
        .writer(bytes -> socket.getOutputStream().write(bytes))
        .build();

// Feed data from socket (auto-flushed)
gateway.feed(socket.read(buffer));

// Terminal receives clean application data (IAC stripped)
// Responses are automatically IAC-escaped

// Send application data to peer
gateway.send("Welcome!\n");

// Listen for events using pattern matching
gateway.addListener(event -> {
    if (event instanceof GatewayEvent.ResizeEvent e) {
        System.out.println("Resized to " + e.cols() + "x" + e.rows());
    } else if (event instanceof GatewayEvent.TtyEvent e) {
        System.out.println("Terminal type: " + e.type());
    }
});
```

### Service branch (DP/DF/service)

```java
// The vt100 terminal module self-registers with TerminalFactory in a
// static initializer — load its class before creating a server session:
Class.forName("ssg.legoflow.network.terminals.vt100.VT100Terminal");

// Server on the service manager — no self-owned acceptor/reader threads
var server = TelnetServerService.builder("0.0.0.0", 0)
        .name("telnet-server")
        .terminalType("vt100")
        .build();
server.connect(ctx);

// Client on the service manager — same callbacks as TelnetClient
var client = TelnetClientService.builder("127.0.0.1", server.localPort())
        .name("telnet-client")
        .connectTimeout(5000)
        .readTimeout(30000)
        .build();
client.connect(ctx);
client.onData(data -> System.out.println("peer: " + new String(data)));
client.send("Hello telnet\r\n".getBytes());
```

### Socket branch (high-rate alternative)

```java
try (TelnetClient client = TelnetClient.builder()
        .connect("localhost", 23)
        .build()) {
    client.start();
    client.onData(data -> System.out.println("peer: " + new String(data)));
    client.send("Hello telnet\r\n".getBytes());
}
```

## Null Safety

```java
gateway.feed(null);      // No-op, no crash
gateway.feed(new byte[0]); // No-op, no crash
gateway.send(null);      // No-op, no crash
TelnetGateway.forTerminal(null); // Throws NullPointerException
```

## Terminal Types Supported

| Type | Class | Features |
|------|-------|----------|
| VT52 | `VT52Terminal` | Basic VT52 control sequences |
| VT100 | `VT100Terminal` | ANSI escape sequences, color support |
| VT200 | `VT200Terminal` | VT100 + alternate character set |
| VT400 | `VT400Terminal` | VT100 + soft reset, extended functions |
| VT500 | `VT500Terminal` | VT400 + DEC Peacock, true type setting |
| ANSI | `ANSITerminal` | ANSI X3.64 standard |
| XTERM | `XTERMTerminal` | 256-color, true color, mouse tracking, clipboard |

Terminal modules register their types with `TerminalFactory` in a static initializer — the terminal class must be loaded before `TerminalFactory.create(type)` can build it.

## Supported Telnet Options

| Option | Code | RFC | Handler |
|--------|------|-----|---------|
| BINARY | 0 | RFC 856 | `BinaryHandler` |
| ECHO | 1 | RFC 857 | Gateway echo control |
| SUPPRESS_GO_AHEAD | 3 | RFC 858 | Gateway suppress control |
| STATUS | 5 | RFC 859 | Rejected by the default negotiator (DONT/WONT) |
| TIMING_MARK | 6 | RFC 860 | Rejected by the default negotiator (DONT/WONT) |
| LINEMODE | 34 | RFC 1143 | `LinemodeHandler` |
| TTYPE | 24 | RFC 1091 | `TTYPEHandler` |
| NAWS | 31 | RFC 1073 | `NAWSHandler` |
| TERMINAL_SPEED | 42 | RFC 1079 | `SpeedHandler` |
| NEW_ENV | 39 | RFC 1408 | `NewEnvHandler` |

## Transport Branches

Both branches share one core; only the byte path differs (D-24):

| Branch | Client | Server | Byte path |
|--------|--------|--------|-----------|
| Direct socket (high-rate) | `TelnetClient` (reader thread) | `TelnetServer` (platform thread per session) | `java.net.Socket` streams; feed+flush into the shared `TelnetConnection` / `TelnetGateway` |
| DP/DF/service (unified default) | `TelnetClientService` | `TelnetServerService` | `TcpDataChannel` / `ServerDataChannel` → `PipelineByteTransport` → the same shared core (the manager's selector drives the channel; per-client `TelnetGateway` on the server) |

The decision and the measurement evidence live in [doc/plans/enforce_dpdf/WIP.md](../../../doc/plans/enforce_dpdf/WIP.md) (D-24).

## Package Structure

```
- ssg.legoflow.network.telnet.gateway/
    - TelnetGateway — protocol ↔ terminal bridge (shared core)
    - TelnetClient / TelnetServer — socket branch
    - service/ — TelnetClientService + TelnetClientChannelHandler,
      TelnetServerService + TelnetServerChannelHandler (service branch)
```

## Demos

Run all telnet demos:
```bash
mvn test -pl demos -Dtest="**/telnet/**"
```

- [GatewayDemo](../../../demos/src/main/java/ssg/legoflow/network/telnet/gateway/demo/GatewayDemo.java) — Full gateway features with all terminal types
- [NegotiationDemo](../../../demos/src/main/java/ssg/legoflow/network/telnet/negotiation/demo/NegotiationDemo.java) — All negotiation handlers (TTYPE, NAWS, Speed, Binary, Linemode, NewEnv)
- [TelnetDemo](../../../demos/src/main/java/ssg/legoflow/network/telnet/base/demo/TelnetDemo.java) — Base protocol (IAC escaping, commands, negotiation, subnegotiation)

## Documentation

- [Architecture](doc/ARCHITECTURE.md) | [Requirements](doc/REQUIREMENTS.md) | [Compliance](doc/COMPLIANCE.md) | [Development Guide](AGENTS.md) | [Specifications](doc/specs/README.md)

---

**Part of the [Lego Flow](../../../README.md) framework.**
