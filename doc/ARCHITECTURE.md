# Lego Flow Architecture

This document describes the current architectural decisions for the Lego Flow project. It is edited in place to always reflect the latest state.

---

## Project Purpose

Lego Flow is a composable data processing framework providing layered abstractions from low-level data blocks to high-level protocol implementations. The design philosophy is "building blocks" — small, composable units that snap together to form complex data processing pipelines and network services.

## Layered Architecture

```mermaid
graph TD
    subgraph "Web (web/)"
        wamp["wamp"]
        upnp["upnp"]
        ws["web-services"]
        http["http"]
        http2["http2"]
        http3["http3"]
        proxy["http-proxy"]
        auth["auth"]
    end

    subgraph "Messaging (messaging/)"
        kafka["kafka"]
        amqp["amqp"]
        stomp["stomp"]
        nats["nats"]
        mqtt["mqtt"]
        xmpp["xmpp"]
    end

    subgraph "RPC (rpc/)"
        grpc["grpc"]
        graphql["graphql"]
    end

    subgraph "Database (database/)"
        redis["redis"]
        postgresql["postgresql"]
        mysql["mysql"]
    end

    subgraph "Email (email/)"
        smtp["smtp"]
        imap["imap"]
    end

    subgraph "Network (network/)"
        dns["dns"]
        ldap["ldap"]
        snmp["snmp"]
        syslog["syslog"]
        modbus["modbus"]
        ssh["ssh"]
        ftp["ftp"]
        terminals["terminals"]
        telnet["telnet"]
        clustercore["cluster-core"]
        clusterdiscovery["cluster-discovery"]
    end

    subgraph "IoT (iot/)"
        coap["coap"]
    end

    subgraph "Media (media/)"
        rtsp["rtsp"]
        rtp["rtp"]
        sip["sip"]
    end

    subgraph "Service Layer"
        svc["service"]
        coord["cluster-coordination"]
    end

    subgraph "Foundation"
        blocks["blocks"]
    end

    wamp -->|uses| ws
    upnp -->|uses| ws
    ws -->|uses| http
    http2 -->|extends| http
    http3 -->|extends| http
    proxy -->|extends| http
    auth -->|extends| http
    grpc -->|uses| http2
    graphql -->|uses| http
    stomp -->|uses| http
    dns -->|uses| http
    http -->|uses| svc
    mqtt -->|uses| svc
    coap -->|uses| svc
    xmpp -->|uses| svc
    ssh -->|uses| svc
    ftp -->|uses| svc
    kafka -->|uses| svc
    amqp -->|uses| svc
    nats -->|uses| svc
    redis -->|uses| svc
    postgresql -->|uses| svc
    mysql -->|uses| svc
    smtp -->|uses| svc
    imap -->|uses| svc
    ldap -->|uses| svc
    snmp -->|uses| svc
    syslog -->|uses| svc
    modbus -->|uses| svc
    terminals -->|uses| svc
    telnet -->|uses| svc
    telnet -->|uses| terminals
    rtsp -->|uses| svc
    rtp -->|uses| svc
    sip -->|uses| svc
    clusterdiscovery --> clustercore
    coord --> clustercore
    grpc --> clustercore
    nats --> clustercore
    http --> clustercore
    proxy --> clustercore
    clusterdiscovery --> dns
    svc -->|uses| blocks
```

Each layer depends only on layers below it. No circular dependencies.

## Key Abstractions

### DP<I,O> — Data Processor (blocks)
- Bidirectional data processing unit
- Remote boundary: consume(I) / produce(I)
- Local boundary: accept(O) / submit(O)
- Single-item boundary forms: consumeSingle / submitSingle (the single-element array is built in one place; pass-through filters may reuse the input array reference)
- Internal conversion: I↔O with filter chains at each boundary
- Closeable, stateful, statistics-tracking

### DF<T> — Data Filter (blocks)
- Positioned at boundaries: DF<I> at remote boundary, DF<O> at local boundary
- Can transform, validate, or reject data
- Chainable (SequencedCollection<DataFilter>)

### Context (blocks → extended in each layer)
- blocks: logging, statistics, error handling, attributes
- service: + scopes (Site, Application, Session, Request), users, roles
- http: + HTTP specifics (method, URI, headers)
- websocket: + endpoint specifics
- wamp: + WAMP session, realm

## Dual API Design (service and above)

### Approach: Wrapper Pattern
- **Core implementation is synchronous** (procedural)
- **Async variant is a lightweight wrapper** returning CompletableFuture, delegating to sync on virtual threads
- Single code path, no duplication

### Approach: Combined Procedural + Functional
- **Procedural methods** coexist with **functional-style default methods** in the same interfaces
- Functional package provides pipelines, builders, composers
- Consistent pattern across service, http, websocket, wamp

## Thread Safety Model

- **Virtual threads** for all I/O-bound operations
- **Scoped Values** for context propagation across virtual threads — replaces ThreadLocal
- **Structured Concurrency** for parallel service startup/shutdown with dependency ordering
- **Concurrent collections** and **atomic counters** for shared state
- **Pattern matching on sealed interfaces** for compile-time exhaustive dispatch

## HTTP Feature System

Features divided into categories: CORE (always on), TRANSFER, CONTENT, CACHING, CONNECTION, ENTITY, METADATA, SECURITY, WEBSOCKET, STATIC, HTTP2, HTTP3. Each is a pluggable HttpFeature with enable/disable/configure. Standard profiles group features for common scenarios.

Server side: fully configurable (enable/disable any feature).
Client side: adaptive (config defines allowed features as upper bounds, client negotiates within limits).

## HTTP/2 Architecture

Full RFC 7540 / RFC 9113 implementation as a separate module (`http2`) that extends the `http` module's feature system via `HttpFeatureCategory.HTTP2`. Uses TCP transport with binary framing, HPACK header compression, stream multiplexing, flow control, server push, and H2c upgrade. The `Http2RequestAdapter` bridges HTTP/2 streams to the existing `HttpRouter` so handlers require no changes.

## HTTP/3 Architecture

Full RFC 9114 implementation as a separate module (`http3`) that extends the `http` module's feature system via `HttpFeatureCategory.HTTP3`. Built on QUIC transport (RFC 9000) which uses UDP instead of TCP, providing connection-level encryption, independent stream multiplexing without head-of-line blocking, 0-RTT connection establishment, and connection migration. QPACK (RFC 9204) provides header compression adapted for QUIC's out-of-order delivery.

**Why a separate module (not inline in http):** QUIC uses fundamentally different transport (UDP datagrams vs TCP byte streams). The connection lifecycle, loss recovery, congestion control, and stream multiplexing all operate at the transport layer rather than the application layer. This makes HTTP/3 architecturally distinct from HTTP/1.1 and HTTP/2 (both TCP-based), warranting its own module. The same pattern is used for http2.

## UDP Transport (service module)

The service module supports UDP-based communication alongside the existing TCP/NIO channel infrastructure:

- **UdpDataChannel** — DataChannel implementation for UDP datagrams, wrapping a `DatagramChannel`
- **DatagramHandler** — callback interface for datagram events (onReceive, onSend, onError)
- **MulticastDataChannel** — extends UdpDataChannel with multicast group management (join, leave, TTL)
- **MulticastConfig** — configuration record for multicast settings (group address, network interface, TTL)
- **DatagramPacketInfo** — metadata record carrying source/destination address and port for each datagram
- **UdpChannelManager** — manages UDP channels with virtual-thread receive loops, analogous to SelectableChannelManager for TCP

**UDP platform discipline** (enforce_dpdf D-13, JDK 25 / Darwin 25.6): bounded
UDP round trips are driven by `Selector.select(remaining)` against
non-blocking channels — blocking-mode UDP `receive` ignores `SO_TIMEOUT` on
this platform. Client UDP channels open with the protocol family of the
resolved target; a dual-stack wildcard socket carrying single-stack traffic
intermittently loses response datagrams there. Applies to every UDP protocol
module (dns, coap, upnp done; rtp in its phase).

## WAMP Architecture

Two-layer design:
1. **Invariant base** (`wamp.core`) — pure WAMP protocol, transport-agnostic
2. **WebSocket adapter** (`wamp.adapter.websocket`) — bridges to HTTP module's WebSocket support

WampTransport is the SPI boundary. Core tests use in-memory transport. Future adapters (raw TCP, long-polling) don't touch core logic.

## UPnP/DLNA Architecture

The `upnp` module implements the UPnP Device Architecture (UDA) and DLNA guidelines, layered on top of the `http`, `service`, and `web-services` modules.

### Protocol Layers

```mermaid
graph TD
    dlna["DLNA<br/>(profiles, protocolInfo, media format negotiation)"]
    upnp_svc["UPnP Services<br/>(ContentDirectory, AVTransport, RenderingControl, ConnectionManager)"]
    soap["SOAP<br/>(action invocation, XML envelopes)"]
    gena["GENA<br/>(event subscription, HTTP SUBSCRIBE/NOTIFY)"]
    http_desc["HTTP<br/>(device/service description XML)"]
    http_evt["HTTP<br/>(event delivery)"]
    ssdp["SSDP<br/>(UDP multicast discovery: M-SEARCH, NOTIFY on 239.255.255.250:1900)"]
    svc["service module<br/>(UDP transport, multicast)"]

    dlna -->|uses| upnp_svc
    upnp_svc -->|uses| soap
    upnp_svc -->|uses| gena
    soap -->|uses| http_desc
    gena -->|uses| http_evt
    http_desc -->|uses| ssdp
    http_evt -->|uses| ssdp
    ssdp -->|uses| svc
```

### SSDP Transport Branches (enforce_dpdf D-32)

SSDP runs on TWO transport branches over the SAME branch-agnostic
`SsdpService` core — the seam is the message-level `SsdpDatagramSink`
(`send(ByteBuffer, SocketAddress)`):

- **Service branch (the module default)** — `SsdpServiceService`: a
  channel-manager-driven `MulticastDataChannel` bound to the fixed
  wildcard:1900 (SO_REUSEADDR + SO_REUSEPORT — two or more services per
  host), group join on the configured interface (loopback enabled),
  datagrams arrive through `SsdpChannelHandler.onDatagram` and leave
  through `UdpDataChannel::sendTo`; the core runs unstarted
  (`forManagedChannel` + `startMaintenance`).
- **Socket branch (kept as the high-rate alternative)** — the
  self-owned `DatagramChannel` with a blocking receive virtual thread;
  the firehose A/B measured a consistent 6–13 % saturation-throughput
  lead (dedicated-vthread blocking receive = zero thread hops) with
  latency metrics tied.

Kernel constraint (probed, macOS/Darwin 25.6): a local unicast to
(hostIp, 1900) is delivered to ONE of the co-located :1900 sockets, so
a same-host M-SEARCH *response* round trip is a kernel-delivery
property, not a branch property (the 200 OK response logic is covered
at L1; group delivery reaches every joined :1900 socket). A device
answers matching M-SEARCH with 200 OK (UDA §1.5.2) in BOTH branches —
a registered `DeviceIdentity` set in the shared core.

### Device Model

- **Device types**: root devices, embedded devices, each with a UDN (Unique Device Name)
- **Service types**: each device exposes services with a Service Control Protocol Description (SCPD)
- **SCPDs**: XML documents listing actions and state variables per UPnP service
- Standard URNs: `urn:schemas-upnp-org:device:MediaServer:1`, `urn:schemas-upnp-org:service:ContentDirectory:1`, etc.

### Device Side (Host and Events)

The module implements the protocol in both directions. The `device`
package owns the device-side HTTP host (`UpnpDeviceHttpServer`): static
description/SCPD/content-byte resources, SOAP control dispatch with UPnP
fault mapping, and raw GENA verb routing to per-endpoint event servers.
The `gena` package's `GenaEventServer` is the server side of eventing —
SUBSCRIBE/UNSUBSCRIBE handling (SID issue/renewal, 412 on unknown SID)
plus HTTP NOTIFY delivery with per-subscription monotonic SEQ.
`MediaServerDevice`/`MediaRendererDevice` bring the host up in
`start()`, serve their services, and — with an injected `SsdpService` —
advertise the device and each service over SSDP (BYE-BYE on `stop()`);
without one they run host-only in local mode. Detail:
`iot/upnp/doc/ARCHITECTURE.md`.

### Media Server Architecture

- **ContentDirectory**: Browse/Search actions returning DIDL-Lite XML with item/container metadata
- **ConnectionManager**: GetProtocolInfo, PrepareForConnection for media format negotiation
- Content is organized as a hierarchical tree (containers and items with parent IDs)

### Media Renderer Architecture

- **AVTransport**: state machine (STOPPED -> PLAYING -> PAUSED_PLAYBACK, with TRANSITIONING intermediary states)
- **RenderingControl**: volume (0-100) and mute per channel (Master, LF, RF)
- SetAVTransportURI loads content, Play/Pause/Stop/Seek control playback

### Control Point Architecture

1. **Discovery**: SSDP M-SEARCH to find devices, listen for NOTIFY advertisements
2. **Description fetch**: HTTP GET device/service XML descriptions
3. **Action invocation**: SOAP POST to service control URLs
4. **Event subscription**: GENA SUBSCRIBE to service event URLs, receive NOTIFY callbacks

### Integration with Lego Flow

- Uses `service` module UDP transport (UdpDataChannel, MulticastDataChannel) for SSDP
- Uses `http` module server for hosting device descriptions, SOAP endpoints, and GENA callbacks
- Uses `web-services` module for XML content negotiation and endpoint routing

## IoT Protocols Layer

The IoT protocol modules are now organized under their respective category directories: `coap` under `iot/`, and `mqtt`/`xmpp` under `messaging/`. They use `service` for lifecycle/transport and `blocks` for data processing primitives. Unlike the HTTP-based protocols, these modules operate independently of the `http` module, using their own transport mechanisms (TCP for MQTT/XMPP, UDP for CoAP).

### MQTT Architecture

MQTT v3.1.1/v5.0 publish/subscribe messaging built on TCP transport from the `service` module. The broker manages a topic tree for message routing with wildcard matching, session persistence for offline clients, and QoS message flow state machines. The client supports auto-reconnect, keep-alive ping, and ordered message delivery. All 15 MQTT control packet types are handled by a binary packet codec.

### CoAP Architecture

CoAP (RFC 7252) constrained RESTful protocol built on UDP transport from the `service` module. Uses a message layer (CON/NON/ACK/RST) with reliability via retransmission and deduplication, and a request/response layer mapping REST methods (GET/PUT/POST/DELETE) onto compact binary messages. Observe (RFC 7641) adds server-push notifications for resource changes. Blockwise transfer (RFC 7959) enables large payloads over constrained links. Resource discovery via /.well-known/core with CoRE Link Format (RFC 6690).

### XMPP Architecture

XMPP (RFC 6120/6121) XML stream protocol built on TCP transport from the `service` module. The connection lifecycle flows through TLS negotiation, SASL authentication, and resource binding before stanza exchange. Three stanza types (message, presence, iq) carry all application data. IoT extensions (XEP-0323 sensor data, XEP-0325 control, XEP-0347 discovery) provide machine-to-machine communication over the XMPP fabric. Stream management (XEP-0198) adds reliable delivery with acknowledgement and session resumption.

## HTTP Proxy Architecture

The `http-proxy` module provides three proxy types built on the `http` module:

- **Forward Proxy** — client-side HTTP proxy with CONNECT tunneling support, Via/X-Forwarded-For header injection, configurable access control (allowlist/denylist), and bidirectional byte relay via virtual threads
- **Reverse Proxy** — server-side proxy with path-based routing, backend selection via pluggable load balancers (round-robin, least-connections), periodic health checking, WebSocket upgrade forwarding, and streaming response piping
- **Caching Proxy** — HTTP caching layer with Cache-Control, ETag, Last-Modified conditional request handling, LRU eviction, configurable TTL, and path inclusion/exclusion rules

All proxy types integrate with the HTTP module's `HttpRequestHandler` for seamless router integration.

## Auth Module Architecture

The `auth` module is a parent POM grouping all authentication-related sub-modules under a unified hierarchy:

```mermaid
graph TD
    auth["auth (parent POM)"]
    gssapi["gssapi (shared GSS-API / Kerberos / SPNEGO)"]
    httpauth["http-auth (parent POM)"]
    core["core (Auth framework, sessions, JWT)"]
    bd["basic-digest (HTTP Basic + Digest)"]
    oauth["oauth (OAuth 2.0, PKCE, OIDC)"]
    sso["sso (SSO, SAML)"]
    spnego["spnego (HTTP Negotiate)"]

    auth --> gssapi
    auth --> httpauth
    httpauth --> core
    httpauth --> bd
    httpauth --> oauth
    httpauth --> sso
    httpauth --> spnego
```

### GSSAPI Module (shared)

The `gssapi` module provides reusable GSS-API, Kerberos V5, and SPNEGO primitives consumed by multiple protocols:

- **SSH** — `GssApiAuth` uses `GssContextWrapper` for RFC 4462 "gssapi-with-mic" authentication
- **HTTP** — `NegotiateAuthScheme` (in `spnego`) uses `SpnegoTokenHandler` + `GssContextFactory` for RFC 4559 SPNEGO auth
- **XMPP** — future SASL GSSAPI mechanism
- **FTP** — future GSS-API authentication (RFC 2228)

Key classes: `GssOids` (OID constants), `GssConfig` (builder), `GssContextFactory`, `GssContextWrapper` (AutoCloseable wrapper around JDK `GSSContext`), `SpnegoTokenHandler` (ASN.1 DER encoding/decoding), `KerberosCredentialManager` (keytab/password login via `LoginContext`).

All crypto delegates to JDK's `org.ietf.jgss` and `javax.security.auth` — no third-party dependencies.

### HTTP Auth Sub-modules

- **core** — `AuthenticationScheme` SPI, `AuthSchemeRegistry`, `AuthFilter`/`AuthMiddleware` for HTTP pipeline integration, `SessionManager` with pluggable `SessionStore`, `JwtTokenProvider` (HS256/HS384/HS512/RS256 from scratch, no libraries)
- **basic-digest** — HTTP Basic (RFC 7617) with `BasicUserStore` SPI and hashed password storage, HTTP Digest (RFC 7616) with nonce management and replay protection
- **oauth** — OAuth 2.0 client (`OAuth2Client`) with PKCE (S256/plain), `OAuth2AuthorizationServer` with authorization code flow, OpenID Connect (`OpenIdConnectClient`, `IdToken`, `UserInfo`, `OidcDiscovery`), 7 provider templates (Google, GitHub, Microsoft, Facebook, Twitter, Apple, generic)
- **sso** — `SsoManager` for single sign-on with session bridging, `ReverseProxySso` for header-based authentication injection (X-Forwarded-User, X-Auth-Token), `SamlAssertionParser` for SAML 2.0 response/assertion XML parsing with signature and condition validation
- **spnego** — `NegotiateAuthScheme` implements `AuthenticationScheme` for HTTP Negotiate (RFC 4559), bridges to the shared `gssapi` module for SPNEGO token processing and GSS context establishment

The modular design allows consumers to depend on only the auth mechanisms they need (e.g., `http-auth-oauth` for OAuth without pulling in SAML/SSO/SPNEGO).

## Protocol Add-on Categories

### Messaging Category (messaging/)

Seven messaging protocol modules covering message brokers, event streaming, pub/sub, and real-time messaging:

- **Kafka** — Binary wire protocol with 60+ API keys, partition-based log, consumer groups, exactly-once semantics (idempotent + transactional), gzip compression
- **AMQP 1.0** — ISO 19464 framing (frames → sessions → links), type system encoding, delivery semantics (at-most-once, at-least-once, exactly-once), SASL
- **STOMP 1.2** — Simple text-based messaging with heartbeats, receipts, transactions, TCP + WebSocket adapters
- **NATS** — Cloud-native pub/sub with request/reply, queue groups, JetStream persistent streaming
- **MQTT** — IoT pub/sub with QoS 0/1/2, topic wildcards, retained messages
- **XMPP** — XML stream protocol with presence, messaging, IoT extensions
- **WAMP** — Invariant core (RPC + Pub/Sub) with WebSocket adapter

### RPC Category (rpc/)

- **gRPC** — HTTP/2 transport with protobuf binary wire format, 4 streaming modes (unary, server, client, bidi), deadlines, interceptors
- **GraphQL** — Schema/type system, query parsing, validation, execution engine, introspection, HTTP + WebSocket bindings

### Database Category (database/)

- **Redis** — RESP2/RESP3 protocol, all command categories (strings, lists, sets, sorted sets, hashes, streams), pub/sub, pipelining, transactions, cluster protocol
- **PostgreSQL** — Frontend/backend message protocol, authentication (MD5, SCRAM-SHA-256), simple/extended query protocol, prepared statements, COPY, LISTEN/NOTIFY
- **MySQL** — Handshake v10, auth plugins, COM_QUERY, COM_STMT_PREPARE, result sets, multi-resultset, SSL

### Email Category (email/)

- **SMTP** — EHLO, AUTH (PLAIN, LOGIN, CRAM-MD5), STARTTLS, MIME multipart (shared email/common), pipelining, DSN
- **IMAP** — FETCH, STORE, SEARCH, IDLE push notifications, CONDSTORE, COMPRESS, STARTTLS

### Network Category (network/)

Ten network protocol modules including shared BER/ASN.1 codec and cluster protocols:

- **DNS** — Binary packet format, all record types, EDNS0, DNSSEC validation, DoH, DoT, recursive resolver + authoritative server
- **LDAP** — BER codec (shared network/common), bind, search with filter expressions, extended operations; service-branch transport only (D-21)
- **SNMP** — BER codec (shared network/common), PDU types, USM security, VACM, MIB OID tree
- **Syslog** — RFC 5424 structured messages, UDP/TCP/TLS transports
- **Modbus** — Function codes for coils/registers, MBAP header framing, TCP transport
- **SSH** — Transport, kex, ciphers, auth, channels, SFTP, SCP
- **FTP** — Client + server, TLS, REST, implicit FTPS
- **Cluster Core** — Membership SPI, event model, health checking, consistent hashing (Ketama)
- **Cluster Discovery** — DNS-SD/mDNS zero-config peer discovery (RFC 6762/8305)

### Media Category (media/)

- **RTSP** — Streaming control (DESCRIBE, SETUP, PLAY, PAUSE, TEARDOWN), SDP negotiation (shared media/common), interleaved binary data
- **RTP/RTCP** — Real-time media transport with jitter buffer, RTCP interval calculation, SSRC collision detection
- **SIP** — VoIP signaling with dialog state machine, transaction layer, SDP offer/answer (shared media/common), registration

## TLS Strategy

TLS is implemented **per-module** using JDK's `javax.net.ssl.SSLEngine` — no shared TLS utilities module. Each protocol integrates TLS differently:

- **HTTP** — `SslFilter` as `DataFilter<byte[]>` wrapping entire connection
- **MQTT** — whole-connection TLS via `MqttTlsConfig` + SSLEngine handshake at connect
- **XMPP** — STARTTLS mid-stream upgrade via `TlsHandler` (stream restart after TLS)
- **FTP** — separate TLS for control channel (AUTH TLS) and data channels, CCC to clear control
- **HTTP/3** — `QuicTlsEngine` wrapping TLS 1.3 for QUIC CRYPTO frames with ALPN (h3)
- **SSH** — own key exchange and encryption (not TLS-based, per SSH-2 spec)

The integration points differ enough that a shared module would add coupling without reducing complexity.

## Extension Points

- **blocks**: custom DP<I,O> implementations, custom DF<T> filters
- **service**: custom Service implementations, custom Scope types, custom AccessControl, custom DataChannel (TCP/UDP), custom DatagramHandler
- **http**: HttpFeature interface for new feature categories, SecurityExtension / AppSecurityExtension for security
- **http2**: custom push policy, custom frame handler for extension frames, profile customization
- **http3**: custom QUIC configuration, connection migration policy, 0-RTT policy
- **websocket**: custom Endpoint handlers, custom ContentCodec
- **wamp**: WampTransport SPI for new transport bindings
- **upnp**: custom ContentDirectory providers, custom media renderer backends, custom device types, custom DLNA profiles
- **mqtt**: custom authenticator, custom topic filter, custom message interceptor, persistence backend SPI
- **coap**: custom resource handlers, custom content formats, custom observe policy, custom block size
- **xmpp**: custom stanza handlers, custom SASL mechanisms, custom XEP extensions, custom IoT data providers
- **http-proxy**: custom ProxyFilter, ProxyAccessControl, LoadBalancer, ProxyCacheStore, ProxyAuthenticator
- **gssapi**: custom GssConfig for different realms/KDCs, extensible for non-Kerberos GSS mechanisms
- **http-auth**: custom AuthenticationScheme, SessionStore, TokenProvider, OAuthProvider, BasicUserStore

## Module Documentation

> See also: [Root README](../README.md) | [Requirements](REQUIREMENTS.md)

### Architecture Documents by Module

#### Core
- [blocks](../blocks/doc/ARCHITECTURE.md)
- [service](../service/doc/ARCHITECTURE.md)

#### Web
- [http](../web/http/doc/ARCHITECTURE.md)
- [http2](../web/http2/doc/ARCHITECTURE.md)
- [http3](../web/http3/doc/ARCHITECTURE.md)
- [web-services](../web/web-services/doc/ARCHITECTURE.md)
- [http-proxy](../web/http-proxy/doc/ARCHITECTURE.md)

#### IoT
- [upnp](../iot/upnp/doc/ARCHITECTURE.md)
- [coap](../iot/coap/doc/ARCHITECTURE.md)

#### Auth
- [gssapi](../auth/gssapi/doc/ARCHITECTURE.md)
- [http-auth](../auth/http-auth/doc/ARCHITECTURE.md)
  - [core](../auth/http-auth/core/doc/ARCHITECTURE.md)
  - [basic-digest](../auth/http-auth/basic-digest/doc/ARCHITECTURE.md)
  - [oauth](../auth/http-auth/oauth/doc/ARCHITECTURE.md)
  - [sso](../auth/http-auth/sso/doc/ARCHITECTURE.md)
  - [spnego](../auth/http-auth/spnego/doc/ARCHITECTURE.md)

#### Messaging
- [kafka](../messaging/kafka/doc/ARCHITECTURE.md)
- [amqp](../messaging/amqp/doc/ARCHITECTURE.md)
- [stomp](../messaging/stomp/doc/ARCHITECTURE.md)
- [nats](../messaging/nats/doc/ARCHITECTURE.md)
- [mqtt](../messaging/mqtt/doc/ARCHITECTURE.md)
- [xmpp](../messaging/xmpp/doc/ARCHITECTURE.md)
- [wamp](../messaging/wamp/doc/ARCHITECTURE.md)

#### RPC
- [grpc](../rpc/grpc/doc/ARCHITECTURE.md)
- [graphql](../rpc/graphql/doc/ARCHITECTURE.md)

#### Database
- [redis](../database/redis/doc/ARCHITECTURE.md)
- [postgresql](../database/postgresql/doc/ARCHITECTURE.md)
- [mysql](../database/mysql/doc/ARCHITECTURE.md)

#### Email
- [smtp](../email/smtp/doc/ARCHITECTURE.md)
- [imap](../email/imap/doc/ARCHITECTURE.md)

#### Network
- [dns](../network/dns/doc/ARCHITECTURE.md)
- [ldap](../network/ldap/doc/ARCHITECTURE.md)
- [snmp](../network/snmp/doc/ARCHITECTURE.md)
- [syslog](../network/syslog/doc/ARCHITECTURE.md)
- [modbus](../network/modbus/doc/ARCHITECTURE.md)
- [ssh](../network/ssh/doc/ARCHITECTURE.md)
- [ftp](../network/ftp/doc/ARCHITECTURE.md)
- [terminals](../network/terminals/README.md)
- [terminals-base](../network/terminals/terminals-base/doc/ARCHITECTURE.md)
- [vt52](../network/terminals/vt52/doc/ARCHITECTURE.md)
- [vt100](../network/terminals/vt100/doc/ARCHITECTURE.md)
- [vt200](../network/terminals/vt200/doc/ARCHITECTURE.md)
- [vt400](../network/terminals/vt400/doc/ARCHITECTURE.md)
- [vt500](../network/terminals/vt500/doc/ARCHITECTURE.md)
- [ansi](../network/terminals/ansi/doc/ARCHITECTURE.md)
- [xterm](../network/terminals/xterm/doc/ARCHITECTURE.md)
- [telnet](../network/telnet/docs/COMPARISON.md) (comparison)
- [telnet-base](../network/telnet/telnet-base/doc/ARCHITECTURE.md)
- [telnet-negotiation](../network/telnet/telnet-negotiation/doc/ARCHITECTURE.md)
- [telnet-gateway](../network/telnet/telnet-gateway/doc/ARCHITECTURE.md)

#### Media
- [rtsp](../media/rtsp/doc/ARCHITECTURE.md)
- [rtp](../media/rtp/doc/ARCHITECTURE.md)
- [sip](../media/sip/doc/ARCHITECTURE.md)

---

#### Cluster
- [cluster-core](../network/cluster/core/doc/ARCHITECTURE.md)
- [cluster-discovery](../network/cluster/discovery/doc/ARCHITECTURE.md)
- [cluster-coordination](../service/cluster-coordination/doc/ARCHITECTURE.md)

## CI/CD Infrastructure

GitHub Actions (`.github/workflows/ci.yml`), build-once / test-per-platform: one job downloads all dependencies and compiles every module exactly once; the platform jobs restore the warm cache and run the test suites only (compilation FROM-CACHE, zero dependency downloads — the guard against Maven Central HTTP 429 bursts).

```mermaid
graph LR
    build_once["build-once<br/>compile once + warm cache<br/>+ JaCoCo agent"] --> split_a["Test a<br/>smtp anchor"]
    build_once --> split_b["Test b<br/>imap anchor"]
    build_once --> split_c["Test c<br/>ftp + the rest"]
    build_once --> ssh_tests["SSH Suite<br/>dedicated job"]
    build_once --> macos["Test macOS<br/>run-macos label"]
    build_once --> windows["Test Windows<br/>run-windows label"]
    split_a --> gate["Coverage Gate<br/>per-module floors"]
    split_b --> gate
    split_c --> gate
    ssh_tests --> gate
    split_a --> interop["Interop jobs<br/>run-interop label"]
    split_b --> interop
    split_c --> interop
    build_once --> interop
```

| Job | Runs | When |
|-----|------|------|
| `build-once` | ubuntu-24.04 | Always — downloads all dependencies, compiles every module (`classes testClasses` + serialized `resolveTestRuntime`), primes the OS-agnostic warm cache (`modules-2` + `build-cache-1` + wrapper) and the JaCoCo agent jar |
| `build-split` (a/b/c) | ubuntu-24.04 × 3 | Always — the full non-SSH suite as three disjoint parts, sized anchor-first on measured module wall (part wall = max(anchor, rest/workers)): a = smtp anchor, b = imap anchor, c = ftp + the remaining modules. Each part: RAM-clamped `--max-workers`, 429 exponential-backoff retry, 45-min hang watchdog |
| `ssh-tests` | ubuntu-24.04 | Always — `:lego-flow-ssh:test` only (a duration outlier that stalls past its deadlines under full-graph `--parallel` load) |
| `build-macos` / `build-windows` | macos-latest / windows-latest | On demand — `run-macos` / `run-windows` PR labels; single jobs (no split — the wall saving does not pay for an extra always-on runner on an on-demand platform) |
| `coverage-gate` | ubuntu-24.04 | Push to `master`/`productize`, or PR with `run-coverage` — report-only tasks over the `test.exec` files the test jobs upload (see Coverage Gate) |
| `interoperability-tests` | ubuntu-24.04 (Docker) | PR with `run-interop` — groups `interop-messaging-core` / `interop-kafka` / `interop-wamp`, per-group compose file, `failIfNoTests` guard |
| `ssh-interop` | ubuntu-24.04 (Docker) | PR with `run-interop` — the 4-cell lego-flow × OpenSSH/MINA matrix |

The ubuntu suite's per-part worker count is capped by the runner's physical RAM (~1 GB per worker over the daemon/OS floor, clamped to cores and [1, 6]); 429 retries use exponential backoff and only match the rate-limit signature (a real compile error fails immediately); a per-job hang watchdog SIGQUITs the Gradle JVMs after 45 minutes (thread dumps land in the build log) before hard-killing them. Test runs stream per-test progress with full failure stacks (gated on the `CI` env var; local runs stay quiet). `transport-eval` A/B evaluation tests are excluded from CI by default (`-PrunTransportEval` to include).

### Coverage Gate

The standard JaCoCo plugin attaches only with `-PenableCoverage=true` (normal PR builds pay zero instrumentation cost); the test jobs then upload their per-module `test.exec` files under ONE artifact PER UPLOADER (`coverage-exec-{a,b,c,ssh}` — upload-artifact v6 does NOT merge same-named multi-job uploads). The gate downloads the `coverage-exec-*` pattern (`merge-multiple: true`), restores `classes` FROM-CACHE, and runs report-only tasks: per-module LINE floor (80 % default, ratchet floors for the modules below 80 %, aggregate floor 80 %; `demos` out of scope; `-PcoverageFloorOverride` overrides all floors). Raising a module's floor lives in `build.gradle.kts` `coverageFloors` once its coverage climbs.

### Interoperability Test Infrastructure

The `interop-tests` module is **excluded from the normal build** (opt-in:
`-PskipInteropTests=false` / `-DskipInteropTests=false`) and runs on CI only
in dedicated jobs gated by the `run-interop` PR label. Its Gradle
configuration in the root `build.gradle.kts` mirrors `interop-tests/pom.xml`
(adding an interop test against a new module or reference library requires
updating both).

Tests are split into JUnit tag groups, each with its own Docker Compose file
(so groups never share containers): `interop-messaging-core`
(artemis/rabbitmq/mosquitto), `interop-kafka` (Kafka KRaft), `interop-wamp`
(crossbar), `interop-ssh`, `interop-web` (nginx), `interop-database`
(redis/postgres/mysql), `interop-email` (mailpit/dovecot), `interop-directory`
(openldap), `interop-filetransfer` (vsftpd/telnetd), `interop-messaging`
(nats/prosody), and `interop-infra` (rsyslog/californium/mediamtx+ffmpeg/asterisk).
Local-only verification tests without a CI group (dns, grpc, rtp, terminal, ssh)
carry `@Tag("interop-local-only")`.

The SSH scope (`ssh-interop` job) covers lego-flow in both roles against
both reference stacks:

| Cell | Client | Server |
|------|--------|--------|
| 1 | lego-flow | OpenSSH 8.9p1 (Docker, port 2222) |
| 2 | OpenSSH CLI (pubkey) | lego-flow (in-process) |
| 3 | lego-flow | Apache MINA SSHD (in-process) |
| 4 | Apache MINA SSHD | lego-flow (in-process) |

All other SSH combinations (MINA↔OpenSSH, the 48-cell cipher/kex matrix)
are local-only periodic verification. Full command table:
[interop-tests/doc/ci-groups.md](../interop-tests/doc/ci-groups.md).

### Benchmark Infrastructure

The `benchmarks` module provides JMH-based microbenchmarks for protocol throughput, latency, and serialization performance. Benchmarks run locally (`./gradlew :benchmarks:runBenchmarks` or the Maven shaded JAR) — they are not part of CI; results are diffed against `doc/COMPARISON.md` when evaluating a change.

## DP/DF Service Compliance

### Objective

Unify all protocol implementations under the **DP/DF (DataProcessor/DataFilter)** service pattern so that every server and client can compose within the same `ServicesManager` engine using `ChannelHandler` integration with `DataChannel`.

### Compliance Results

| Metric | Count | Percentage |
|--------|-------|------------|
| Total protocol modules audited | 23 | — |
| Protocol service wrappers created | 43 | — |
| Protocol channel handlers created | 36 | — |
| Server-side compliant protocols | 19 of 25 | **76%** (remaining are framework-native HTTP/WebSocket/WAMP) |
| Client-side compliant protocols | 15 of 15 | **100%** |
| Modules with both server AND client services | 14 | **61%** |

### Service Wrapper Pattern

Every new service follows this pattern:

```java
public final class XxxService extends AbstractService<ByteBuffer, ByteBuffer> {
    private volatile XxxUnderlying implementation;
    
    // Builder with name/priority/dependencies
    public static Builder builder(String host, int port) { ... }
    
    @Override protected void doConnect(ServiceContext ctx) {
        implementation = new XxxUnderlying(...);
        implementation.start();
    }
    
    @Override protected void doDisconnect(ServiceContext ctx) {
        if (implementation != null) {
            implementation.close();
        }
    }
    
    @Override protected ByteBuffer[] convertToOutput(Context ctx, ByteBuffer... input) {
        // Transform DP pipeline output for transport
    }
    
    @Override protected ByteBuffer[] convertToInput(Context ctx, ByteBuffer... output) {
        // Transform transport input for DP pipeline
    }
    
    public ChannelHandler createChannelHandler() {
        return new XxxChannelHandler(this);
    }
}
```

### Channel Handler Integration

Each `ChannelHandler` bridges `DataChannel` events to the protocol's underlying transport layer:

- **Server handlers** handle inbound connections, dispatch commands to the underlying implementation
- **Client handlers** manage outbound connections and response processing
- All handlers implement the `ChannelHandler` interface from the service module
- Data flows bidirectionally through `DataChannel.read()` / `DataChannel.write()` with ByteBuffer payloads

### Framework-Native Compliance

Some modules already use DP/DF natively and don't require wrapping:

| Module | How Compliant | Notes |
|--------|--------------|-------|
| HTTP/HTTP2 | Uses HttpService framework | Already extends AbstractService |
| WebSocket/WebServices | WebService extends AbstractService | Already uses the pattern |
| WAMP | WebSocketWampService adapter | Compliant via WebSocket transport |
| Redis Client | RedisClientService + handler | Only client-side (no server impl) |

### New Underlying Implementations Created

Several protocol modules required new underlying implementations to enable service wrapping:

- **XmppServer.java** — TCP listener with virtual-thread accept loop, uses XmppCodec for stanza decoding
- **SipServer.java** — Wraps SipRegistrar with TCP listener, uses SipCodec for message decoding
- **RtspServer.start()** — Added missing start() method with virtual-thread accept loop + executor shutdown
- **RtspClient standalone constructors** — Made serverRef nullable with null-safe send() fallback

### Multi-Protocol Composition Example

All compliant servers compose within a single ServicesManager:

```java
var services = new ServicesManager();
services.register(SshService.builder("localhost", 22).build());
services.register(DnsService.builder("0.0.0.0", 53).mode(DnsService.Mode.SERVER).build());
services.register(MqttBrokerService.builder("0.0.0.0", 1883).build());
services.register(PgServerService.builder(5432).build());
services.register(CoapServerService.builder().build());
// ... all compliant protocols in the same engine
services.startAll();
```

Similarly, all client services compose in a single manager:

```java
var services = new ServicesManager();
services.register(SmtpClientService.builder("smtp.example.com", 587).build());
services.register(NatsService.builder("nats-server", 4222).build());
services.register(RedisClientService.builder("localhost", 6379).build());
// ... all compliant client protocols
services.startAll();
```

### Architecture Diagram

```mermaid
graph TD
    subgraph "ServicesManager Engine"
        direction TB
        
        subgraph "Server Side - 19 protocols / 76%"
            S1["SSH Server"] 
            S2["DNS Server"]
            S3["MQTT Broker"]
            S4["SMTP Server"]
            S5["LDAP Server"]
            S6["PostgreSQL Server"]
            S7["FTP Server"]
            S8["Syslog Collector"]
            S9["NATS Server"]
            S10["STOMP Server"]
            S11["Modbus Server"]
            S12["CoAP Server"]
            S13["RTSP Server"]
            S14["SIP Server"]
            S15["XMPP Server"]
            S16["AMQP Container"]
            S17["SNMP Agent"]
            S18["IMAP Server"]
            S19["MySQL Server"]
        end
        
        subgraph "Client Side - 100%"
            C1["SSH Client"]
            C2["DNS Client"]
            C3["SMTP Client"]
            C4["LDAP Client"]
            C5["IMAP Client"]
            C6["NATS Client"]
            C7["STOMP Client"]
            C8["CoAP Client"]
            C9["RTSP Client"]
            C10["SIP Client"]
            C11["XMPP Client"]
            C12["AMQP Client"]
            C13["Modbus Client"]
            C14["FTP Client"]
            C15["Redis Client"]
        end
        
        subgraph "Framework-Native - Already Compliant"
            F1["HTTP/HTTP2"]
            F2["WebSocket/WAMP"]
        end
    end
    
    subgraph "DP/DF Pipeline"
        DP["DataProcessor<br/>ByteBuffer → ByteBuffer"]
        DF["DataFilter<br/>ByteBuffer validation"]
        CH["ChannelHandler<br/>Transport bridge"]
    end
    
    S1 --> CH --> DP
    C1 --> CH --> DP
    F1 --> DP
```

### Testing Strategy

All service wrappers include unit tests verifying:
- Builder pattern correctness (name, priority, dependencies)
- Service lifecycle (start/stop/idempotency)
- Disconnect safety (null-safe cleanup)
- ChannelHandler creation
- Record type assertions where applicable
- Integration tests for server connection handling and client connectivity

See `AGENTS.md` § Testing Guidelines for anti-patterns avoided in test design.

## Build System Dual Support (Maven + Gradle)

Both Maven (`pom.xml`) and Gradle (`build.gradle.kts` / `settings.gradle.kts`) are maintained in parallel with strict parity:

| Maven | Gradle | Purpose |
|-------|--------|---------|
| `mvn compile -P all -T 1C` | `./gradlew compileJava --parallel` | Compilation |
| `mvn test -pl benchmarks -am` | `./gradlew :benchmarks:test` | Testing |
| `java -jar benchmarks/target/...jar` | `./gradlew :benchmarks:runBenchmarks` | Benchmark execution |
| `-Dinterop.nginx.host=...` | `-Dinterop.nginx.host=...` or properties file | Interop config |

When project structure or dependencies change, both build systems must be updated simultaneously in the same commit.

## Benchmark Comparison Infrastructure

The project includes JMH-based benchmarks for comparing standalone protocol implementations against their DP/DF service-based wrappers. See `doc/COMPARISON.md` for detailed results and analysis.

### Benchmark Categories

| Category | Purpose | Location |
|----------|---------|----------|
| **Pipeline Overhead** | Measures raw DP/DF pipeline cost | `benchmarks/src/main/java/ssg/legoflow/benchmarks/service/PipelineOverheadBenchmark.java` |
| **Protocol Comparison** | Standalone vs service for each protocol | `benchmarks/src/main/java/ssg/legoflow/benchmarks/comparison/` |
| **Service Composition** | ServicesManager orchestration cost | `benchmarks/src/main/java/ssg/legoflow/benchmarks/service/ServiceCompositionBenchmark.java` |

### Key Findings

- **Pipeline overhead**: < 0.1 μs per operation — negligible relative to protocol codec costs
- **Filter chain**: Pass-through filters add ~0.0001 μs each — effectively free
- **Service lifecycle**: Linear scaling, ~11-27 ns per service for connect operations
- **Overall overhead**: Service wrappers add < 5% to HTTP/MQTT, < 20% for lightweight protocols

### Running Benchmarks

```bash
# Via Maven (produces shaded JAR)
mvn -pl benchmarks package -DskipTests -q
java -jar benchmarks/target/lego-flow-benchmarks-0.2.0-SNAPSHOT.jar ".*ComparisonBenchmark.*"

# Via Gradle
./gradlew :benchmarks:runBenchmarks --args=".*HttpComparisonBenchmark.*"
```


---

## Cluster Protocols

Multi-node clustering support across 8 phases, enabling deployment of Lego Flow services in clusters without external infrastructure (or with optional etcd).

**Phases 1–3:**
- **Phase 1** — Core abstractions: `ClusterNode`, `ClusterEvent`, `ClusterMembership`, `ClusterManager`, `ClusterConfig`, `ClusterStatus`, `ClusterTransport`, `ConsistentHashRing` (116 tests)
- **Phase 2** — DNS-SD/mDNS Discovery: `DnsSdDiscovery`, `DnsSdBrowser`, `MdnsResponder` (102 tests)
- **Phase 3** — etcd/Raft Coordination: `EtcdClient`, `EtcdKVStore`, `EtcdLease`, `EtcdLock`, `EtcdElection`, `EtcdWatcher`, `EtcdDiscovery`, `RaftLeaderElection` (168 tests)

**Phases 4–8:**
- **Phase 4** — gRPC Cluster Resolver + LB: `GrpcLoadBalancer`, `RoundRobinBalancer`, `LeastRequestBalancer`, `ConsistentHashBalancer`, `ClusterSubchannel` (8 tests)
- **Phase 5** — NATS Cluster Bus: `NatsClusterBus`, `NatsClusterHealthBus`, `NatsDistributedPubSub` (4 tests)
- **Phase 6** — Sticky Sessions: `StickySessionRouter`, `SessionCookieBuilder`, `StickySessionHasher`, `StickySessionFeature` (5 tests)
- **Phase 7** — Cache Coherence: `CacheCoherenceFeature`, `HttpCacheInvalidator`, `ClusterHealthMonitor` (4 tests)
- **Phase 8** — Integration Demos: 7 demo scenarios with 9 tests (runner + aggregate)

### New Modules

```mermaid
graph LR
    subgraph "Cluster (network/cluster/)"
        core["core<br/><small>membership, events, lifecycle</small>"]
        discovery["discovery<br/><small>DNS-SD/mDNS</small>"]
    end

    subgraph "Coordination (service/cluster-coordination/)"
        coordination["etcd client<br/><small>shared state, locks, election</small>"]
    end

    subgraph "Existing Modules (extended)"
        grpc["grpc<br/><small>+ cluster resolver, LB</small>"]
        nats["nats<br/><small>+ cluster bus</small>"]
        http["http<br/><small>+ sticky sessions</small>"]
        httpproxy["http-proxy<br/><small>+ health monitor</small>"]
        dns["dns<br/><small>reused for mDNS</small>"]
    end

    core --> discovery
    coordination --> core
    grpc --> core
    nats --> core
    http --> core
    httpproxy --> core
    discovery --> dns
```

### Module Layout

| Module | Artifact | Scope |
|--------|----------|-------|
| `network/cluster` | `lego-flow-cluster` (pom) | Aggregator for cluster protocols |
| `network/cluster/core` | `lego-flow-cluster-core` | `ClusterNode`, `ClusterEvent`, `ClusterMembership`, `ClusterManager`, `ConsistentHashRing` |
| `network/cluster/discovery` | `lego-flow-cluster-discovery` | DNS-SD/mDNS (RFC 6762/8305) |
| `service/cluster-coordination` | `lego-flow-cluster-coordination` | etcd client: shared state, leases, locks, leader election |

### Extended Existing Modules

| Module | Extension | Purpose |
|--------|-----------|---------|
| `rpc/grpc` | `cluster` subpackage | Cluster-aware resolver, client-side load balancing |
| `messaging/nats` | `cluster` subpackage | Cluster messaging bus, ordered invalidation |
| `web/http` | `cluster` subpackage | Sticky sessions, cache coherence |
| `web/http-proxy` | `cluster` subpackage | Health monitoring, cluster backend group |

### Protocol Selection

| Functionality | Primary | Alternative |
|---------------|---------|-------------|
| Discovery | DNS-SD/mDNS, etcd | gRPC resolver |
| Shared State | etcd (Raft) | Redis, ZooKeeper |
| Inter-Node RPC | gRPC (extended) | — |
| Cluster Messaging | NATS (extended) | Redis Pub/Sub |
| Workload Balancing | Consistent Hashing, Sticky Sessions | Round-robin, Least-Request |
| Cache Coherence | NATS invalidation bus | gRPC signals |

---

## Terminal Emulation & Telnet Protocol

Reusable terminal emulation framework with 8 terminal types and Telnet protocol bridge, designed for use in SSH, Telnet servers, CLI applications, and web-based terminal emulators.

### Terminal Emulation Architecture

```mermaid
graph TD
    subgraph "Terminal Types"
        TB["terminals-base<br/>Terminal, DisplayModel, Screen,<br/>Cursor, TermAttr, EscapeParser"]
        V52["vt52<br/>VT52 — ESC+letter commands"]
        V100["vt100<br/>VT100 — CSI, SGR 0-7, DEC"]
        V200["vt200<br/>VT200 — extends VT100"]
        V400["vt400<br/>VT400 — 4-window, ext SGR"]
        V500["vt500<br/>VT500 — DEC charsets, DCS"]
        ANS["ansi<br/>ANSI X3.64"]
        XT["xterm<br/>256/true color, mouse"]
    end

    subgraph "Telnet Protocol"
        TBN["telnet-base<br/>RFC 854 parser"]
        TN["telnet-negotiation<br/>Option handlers"]
        TG["telnet-gateway<br/>Protocol ↔ terminal bridge"]
    end

    TB --> V52
    TB --> V100
    V100 --> V200
    V200 --> V400
    V400 --> V500
    V100 --> ANS
    ANS --> XT
    TBN --> TN
    TBN --> TG
    TN --> TG
    TB --> TG
```

### Module Layout

| Module | Artifact | Scope |
|--------|----------|-------|
| `network/terminals` | `lego-flow-terminals` (pom) | Aggregator for terminal emulation |
| `network/terminals/terminals-base` | `lego-flow-terminals-base` | `Terminal`, `DisplayModel`, `Screen`, `Cursor`, `TermAttr`, `EscapeParser` |
| `network/terminals/vt52` | `lego-flow-vt52` | VT52 terminal (ESC+letter commands) |
| `network/terminals/vt100` | `lego-flow-vt100` | VT100 terminal (CSI, SGR, DEC private) |
| `network/terminals/vt200` | `lego-flow-vt200` | VT200 terminal (extends VT100) |
| `network/terminals/vt400` | `lego-flow-vt400` | VT400 terminal (4-window, extended SGR) |
| `network/terminals/vt500` | `lego-flow-vt500` | VT500 terminal (DEC charsets, DCS) |
| `network/terminals/ansi` | `lego-flow-ansi` | ANSI X3.64 terminal (standard CSI only) |
| `network/terminals/xterm` | `lego-flow-xterm` | XTERM terminal (256/true color, mouse, bracketed paste) |
| `network/telnet` | `lego-flow-telnet` (pom) | Aggregator for Telnet protocol |
| `network/telnet/telnet-base` | `lego-flow-telnet-base` | RFC 854 parser, connection, IAC escaping |
| `network/telnet/telnet-negotiation` | `lego-flow-telnet-negotiation` | RFC 855 option negotiation, TTYPE, NAWS, Speed |
| `network/telnet/telnet-gateway` | `lego-flow-telnet-gateway` | Protocol ↔ terminal bridge, event model |

### Key Design Decisions

- **Inheritance chain**: DEC lineage (VT100→VT200→VT400→VT500) shares a single inheritance chain; ANSI lineage (VT100→ANSI→XTERM) branches at VT100
- **Reusable terminal abstractions**: `Terminal` interface and `TerminalEvent` are protocol-agnostic, usable in SSH, Telnet, CLI, Swing, and web-based applications
- **EscapeParser in base**: Centralized escape sequence parsing in `terminals-base`, extended via method overriding in subclasses
- **Telnet gateway bridges protocol to terminal**: `TelnetGateway` strips IAC escapes, feeds terminal, re-encodes terminal output for Telnet transport
- **Event-driven**: Terminal emits `TerminalEvent` for feed operations; gateway emits `GatewayEvent` for protocol events

### Terminal Type Inheritance

| Terminal | Extends | Key Capabilities |
|----------|---------|-----------------|
| VT52 | base | ESC+letter commands, cursor address (ESC Y) |
| VT100 | base | CSI sequences, SGR 0-9, DEC private modes, cursor save/restore |
| VT200 | VT100 | SGR 52/55, PF key support |
| VT400 | VT200 | 4-window support, extended SGR, OSC 14 |
| VT500 | VT400 | DEC charsets (G0/G1, SO/SI), DCS, user-defined charset |
| ANSI | VT100 | Standard CSI/SGR only, filters DEC private modes |
| XTERM | ANSI | 256/true color, mouse tracking, bracketed paste, sync, cursor shape |

### Test Coverage

Per-module test counts and coverage: see each module's `AGENTS.md` (Test count line) and `doc/COMPLIANCE.md` — the per-module docs are the single source of truth.
