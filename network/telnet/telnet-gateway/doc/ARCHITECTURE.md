# Telnet Gateway — Architecture

## Overview

The TelnetGateway bridges the Telnet protocol parser with a terminal emulator, handling protocol-specific concerns (IAC escaping, option negotiation) transparently. Both transport branches — the direct-socket client/server and the DP/DF/service client/server — attach the same shared core (`TelnetConnection` / `TelnetGateway`); only the byte path differs (D-24: keep both).

## Transport Branches

```mermaid
graph TB
    subgraph Socket branch "high-rate alternative"
        SC["TelnetClient<br/>(reader thread)"] -->|"socket stream<br/>feed + flush"| CONN1["TelnetConnection"]
        SSRV["TelnetServer<br/>(platform thread per session)"] -->|"socket stream<br/>feed"| GW1["TelnetGateway"]
    end

    subgraph Service branch "unified default"
        SCS["TelnetClientService"] -->|"TcpDataChannel"| CHT["TelnetClientChannelHandler"]
        CHT -->|"onRead chunk<br/>feed + flush"| CONN2["TelnetConnection"]
        CONN2 -->|"response<br/>PipelineByteTransport.send"| CHT
        SSS["TelnetServerService"] -->|"ServerDataChannel<br/>registered with manager"| SHT["TelnetServerChannelHandler"]
        SHT -->|"onRead chunk<br/>feed"| GW2["TelnetGateway per client"]
        GW2 -->|"response<br/>transport.send (onWrite)"| SHT
    end

    CONN1 -. same core .- CONN2
    GW1 -. same core .- GW2
    TERM["Terminal<br/>(TerminalFactory)"] <--> GW1
    TERM2["Terminal<br/>(TerminalFactory)"] <--> GW2
```

The service branch is driven by the channel manager's selector — no self-owned acceptor or reader threads. Inbound read chunks are fed directly to the shared core (the `PipelineByteTransport` ring is outbound-only); responses are written through the transport and drained in `onWrite` (write-ordering invariant, D-4).

## Data Flow

```mermaid
sequenceDiagram
    Peer->>Gateway: raw bytes (with IAC commands)
    Gateway->>Parser: feed bytes
    Parser->>Gateway: onData(clean data)
    Gateway->>Terminal: feed clean data
    alt echo enabled
        Gateway->>Peer: echo bytes (IAC escaped)
    end
    Peer->>Gateway: IAC WILL ECHO
    Gateway->>Negotiator: negotiate(WILL, ECHO)
    Negotiator-->>Gateway: DO ECHO
    Gateway->>Peer: IAC DO ECHO
    
    Terminal->>Gateway: application output
    Gateway->>Peer: output (IAC escaped)
```

## Protocol Bridge

```mermaid
graph TD
    SUB["Subnegotiation Handler"]
    NEG["OptionNegotiator"]
    TTYPE["TTYPEHandler"]
    NAWS["NAWSHandler"]
    TELNET["TelnetConnection"]
    GW["TelnetGateway"]
    TERM["Terminal"]
    
    TELNET --> GW
    GW --> TERM
    GW --> NEG
    GW --> TTYPE
    GW --> NAWS
    TTYPE --> SUB
    NAWS --> SUB
```

## Design Decisions

- **Auto-negotiation** — ECHO and SUPPRESS_GO_AHEAD enabled by default
- **TTYPE auto-response** — responds with terminal type when peer requests
- **NAWS event** — a peer NAWS fires `ResizeEvent(cols, rows)` for the application; the terminal itself is not resized (there is no terminal resize API)
- **Feed + Flush** — `gateway.feed()` calls `connection.feed()` then `connection.flush()` to ensure data delivery; every reader loop / pump / channel handler in both branches must make the same pair of calls (the parser accumulates application data until `flush()` or an IAC byte)
- **One core, two byte paths (D-24)** — the shared `TelnetConnection` / `TelnetGateway` core is attached to the socket branch (`TelnetClient` reader thread, `TelnetServer` per-session platform threads) and the service branch (`TelnetClientService` / `TelnetServerService` on the manager-driven `DataChannel` pipeline). The A/B evaluation (`TransportEvaluationTest`, tag `transport-eval`; evidence in [doc/plans/enforce_dpdf/WIP.md](../../../../doc/plans/enforce_dpdf/WIP.md)) measured the socket branch ≈1.67× (client) / ≈1.81× (server) better in every run of every metric — zero thread hops vs selector dispatch per exchange — so both branches are kept: service branch = unified default, socket branch = measured high-rate alternative
- **Fail-fast terminal-type validation** — terminal modules register with `TerminalFactory` in a static initializer (e.g. `VT100Terminal`); `TelnetServerService.doConnect` validates the type before binding, so an unregistered type fails the connect instead of silently killing every accepted session
- **Per-client server state from BOTH `onConnect` and first `onRead`** (D-16 — the manager may deliver the first read before the connect callback)
- **Test dependency on VT100** — tests use VT100Terminal as a concrete Terminal implementation (the E2E/eval suites load its class via `Class.forName` in `@BeforeAll` for the factory registration)

