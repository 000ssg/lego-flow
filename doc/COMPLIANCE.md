# Service-Branch Compliance — DP/DF + ServicesManager Coverage

Two complementary compliance views, each owned where it belongs:

- **Spec compliance** (protocol correctness against the pinned spec) is
  audited per module in each leaf module's `doc/COMPLIANCE.md` — the
  authoritative spec-coverage matrices live there, with the pinned spec
  files under each module's `doc/specs/`. This document does not duplicate
  them.
- **Service-branch compliance** (which protocols compose in the same
  `ServicesManager` engine) is what this document tracks.

The compliance pattern: the service extends
`AbstractService<ByteBuffer, ByteBuffer>` and implements the DP/DF
pipeline (`convertToOutput()` / `convertToInput()`); a `ChannelHandler`
bridges `DataChannel` events to the protocol transport; a builder
configures the service (host, port, dependencies, priority). The
transport-branch decision (keep-both vs service-branch-prevails) for each
module is recorded in `doc/ARCHITECTURE.md` (the D-21…D-32 decisions) and
in each module's `doc/ARCHITECTURE.md`.

## Protocol module coverage

| Module | Server on the manager | Client on the manager | Notes |
|--------|----------------------|----------------------|-------|
| web/http | `HttpServerService` (plus the framework-native `HttpService`) | `HttpClientService` | The HTTP framework IS the DP/DF pipeline |
| web/http2 | `Http2ServerService` | `Http2ClientService` | |
| web/http3 | `Http3ServerService` | `Http3ClientService` | over QUIC (RFC 9000/9001) |
| web/http-proxy | — | — | `ForwardProxyServer` is a standalone server (own socket, `AutoCloseable`), NOT a manager service; the client leg is the shared `HttpClient` with its `ProxyHandler` |
| web/web-services | via the HTTP framework | — | `WebService` is the endpoint SPI (descriptor + `handle`), dispatched through the HTTP framework — not an `AbstractService` |
| messaging/kafka | `KafkaBrokerService` | `KafkaClientService` | |
| messaging/mqtt | `MqttBrokerService` | `MqttClientService` | |
| messaging/nats | `NatsServerService` | `NatsService` | |
| messaging/amqp | `AmqpContainerService` | `AmqpClientService` | AMQP 1.0 container |
| messaging/stomp | `StompServerService` | `StompClientService` | |
| messaging/xmpp | `XmppServerService` | `XmppClientService` | |
| messaging/wamp | `WebSocketWampService` | — | the server adapter is a plain virtual-thread session service, not an `AbstractService` wrapper; the client side is the core's Caller/Callee/Publisher/Subscriber roles driven through the `WampTransport` SPI |
| rpc/grpc | `GrpcServerService` | `GrpcClientService` | the client owns its own non-blocking `TcpDataChannel` (not attached to the manager) |
| rpc/graphql | via the HTTP framework | `GraphQLHttpClient` / `GraphQLWebSocketClient` | `GraphQLHttpHandler` / `GraphQLWebSocketHandler` are web endpoint handlers; the clients are plain |
| database/mysql | `MysqlServerService` | `MysqlClientService` | keep-both (D-25) |
| database/postgresql | `PgServerService` | `PgClientService` | keep-both (D-26) |
| database/redis | `RedisServerService` | `RedisClientService` | keep-both (D-27) |
| email/imap | `ImapServerService` | `ImapClientService` | keep-both (D-29) |
| email/smtp | `SmtpServerService` | `SmtpClientService` | keep-both (D-28) |
| network/ssh | `SshServerService` | `SshClientService` | the earlier-generation `SshService` client adapter (ssh/service) remains for its own API |
| network/dns | `DnsServerService` | `DnsClientService` | `DnsService` (dns/service) is the DP/DF adapter the A/B comparison benchmark runs |
| network/ftp | `FtpServerService` | `FtpClientService` | dual-channel: per-transfer data channels on auxiliary slots (`FtpServiceDataHandler`, D-20 keep-both) |
| network/ldap | `LdapService` | `LdapClientService` | service-branch only (D-21, socket branch removed) |
| network/snmp | `SnmpAgentService` | `SnmpManagerService` | keep-both (D-22) |
| network/modbus | `ModbusServerService` | `ModbusClientService` | keep-both (D-23) |
| network/telnet (gateway) | `TelnetServerService` | `TelnetClientService` | keep-both (D-24) |
| network/syslog | `SyslogCollectorService` | `SyslogSenderService` | |
| iot/coap | `CoapServerService` | `CoapClientService` | service branch prevails as the module default (D-30), socket branch kept |
| iot/upnp | `SsdpServiceService` | — | SSDP on the fixed 239.255.255.250:1900 multicast group (no client/server split — the endpoint is the group); `ControlPoint` stays on the socket branch (public-API scope, D-32) |
| media/rtsp | `RtspServerService` | `RtspClientService` | the socket-branch `RtspServer` is a marked STUB (binds but does not service connections) — the service branch is the real server path |
| media/sip | `SipServerService` | `SipClientService` | |
| media/rtp | — | — | a UDP transport primitive, not a request/response service |

## Reading the table

- **Server on the manager** — an `AbstractService`-based server registered
  with the `ServicesManager` (plus the module's `*ChannelHandler`). "Via
  the HTTP framework" means the protocol is served as web endpoint
  handlers on the HTTP framework's DP/DF pipeline rather than as a
  standalone service.
- **Client on the manager** — an `AbstractService`-based client on the
  manager. Where the client is a plain class (wamp roles, graphql
  clients, the gRPC client's own channel), the note says so — the claim
  is scoped to what runs on the manager.
- **keep-both (D-xx)** — the module keeps a direct-socket branch as the
  measured high-rate alternative over the shared protocol core; the
  decision and its A/B measurements live in `doc/ARCHITECTURE.md` and the
  module's own docs.
- Stubs are never silently compliant: where a branch is a STUB (the rtsp
  socket server), the row says so, and the module's `doc/COMPLIANCE.md`
  carries the spec-level status.

Per-module test coverage for the service classes lives in each module's
`doc/COMPLIANCE.md` and `AGENTS.md` (the service-class unit suites +
the L3 E2E rigs).
