
# Lego Flow — Composable Data Processing Framework

[![Java](https://img.shields.io/badge/Java-25+-orange.svg)](https://www.oracle.com/java/)
[![Maven](https://img.shields.io/badge/Maven-3.9+-blue.svg)](https://maven.apache.org/)
[![License](https://img.shields.io/badge/License-MIT-green.svg)]
[![Tests](https://img.shields.io/badge/Tests-16121-brightgreen.svg)]()
[![Version](https://img.shields.io/badge/Version-0.2.0-SNAPSHOT-blue.svg)]()

A composable data processing framework for Java built on JDK 25, providing layered abstractions from low-level data blocks to high-level protocol implementations.

## Table of Contents

- [Architecture](#architecture)
- [Modules](#modules)
- [JDK 25 Features](#jdk-25-features)
- [Performance Optimizations](#performance)
- [Dual API Design](#dual-api-design)
- [Quick Start](#quick-start)
- [Building & Running](#building-and-running)
- [Testing](#testing)
- [Benchmarking](#benchmarking)
- [Interoperability Testing](#interoperability)
- [Documentation](#documentation)
- [Installation](#installation)
- [Roadmap](#roadmap)
- [License](#license)
- [Authors](#authors)

---

<a id="architecture"></a>
## Architecture

```mermaid
graph TD
    subgraph "Web Protocols (web/)"
        ws["web-services"]
        http["http<br/><small>RFC 2616, SSL, WebSocket</small>"]
        http2["http2<br/><small>RFC 9113, HPACK</small>"]
        http3["http3<br/><small>RFC 9114, QUIC, QPACK</small>"]
        proxy["http-proxy<br/><small>forward/reverse/caching</small>"]
        auth["auth<br/><small>Basic, Digest, OAuth, SSO, SPNEGO</small>"]
    end

    subgraph "Messaging (messaging/)"
        wamp["wamp<br/><small>WAMP: RPC + Pub/Sub</small>"]
        mqtt["mqtt<br/><small>MQTT v3.1.1/v5.0</small>"]
        xmpp["xmpp<br/><small>XMPP RFC 6120/6121</small>"]
        kafka["kafka<br/><small>Apache Kafka</small>"]
        amqp["amqp<br/><small>AMQP 1.0</small>"]
        stomp["stomp<br/><small>STOMP 1.2</small>"]
        nats["nats<br/><small>NATS + JetStream</small>"]
    end

    subgraph "RPC (rpc/)"
        grpc["grpc<br/><small>HTTP/2 + protobuf</small>"]
        graphql["graphql<br/><small>Query language</small>"]
    end

    subgraph "Database (database/)"
        redis["redis<br/><small>RESP2/RESP3</small>"]
        postgresql["postgresql<br/><small>v3 wire protocol</small>"]
        mysql["mysql<br/><small>client/server</small>"]
    end

    subgraph "Email (email/)"
        smtp["smtp<br/><small>RFC 5321</small>"]
        imap["imap<br/><small>IMAP4rev2</small>"]
    end

    subgraph "Network (network/)"
        dns["dns<br/><small>RFC 1034/1035 + DNSSEC</small>"]
        ldap["ldap<br/><small>LDAP v3</small>"]
        snmp["snmp<br/><small>SNMP v3</small>"]
        syslog["syslog<br/><small>RFC 5424</small>"]
        modbus["modbus<br/><small>Modbus TCP</small>"]
        terminals["terminals<br/><small>VT52, VT100-500, ANSI, XTERM</small>"]
        telnet["telnet<br/><small>RFC 854, option negotiation</small>"]
        ssh["ssh<br/><small>SSH-2 RFC 4251-4256</small>"]
        ftp["ftp<br/><small>FTP/FTPS RFC 959</small>"]
    end

    subgraph "Cluster (network/cluster/ + service/)"
        clustercore["cluster/core<br/><small>membership, events, hashing</small>"]
        clusterdisc["cluster/discovery<br/><small>DNS-SD/mDNS</small>"]
        coord["coordination<br/><small>etcd: state, locks, election</small>"]
    end

    subgraph "IoT (iot/)"
        upnp["upnp<br/><small>UPnP/DLNA</small>"]
        coap["coap<br/><small>CoAP RFC 7252</small>"]
    end

    subgraph "Media (media/)"
        rtsp["rtsp<br/><small>RTSP 2.0</small>"]
        rtp["rtp<br/><small>RTP/RTCP</small>"]
        sip["sip<br/><small>SIP RFC 3261</small>"]
    end

    subgraph "Service Layer"
        service["service<br/><small>lifecycle, scopes, users, roles, channels, UDP</small>"]
    end

    subgraph "Foundation"
        blocks["blocks<br/><small>DP&lt;I,O&gt;, DF&lt;T&gt;, Context, State, Statistics</small>"]
    end

    wamp --> ws
    wamp --> http
    upnp --> ws
    upnp --> http
    ws --> http
    http2 --> http
    http3 --> http
    proxy --> http
    auth --> http
    grpc --> http2
    graphql --> http
    stomp --> http
    dns --> http
    http --> service
    mqtt --> service
    coap --> service
    xmpp --> service
    ssh --> service
    ftp --> service
    service --> blocks
```

### Dependency Graph

```mermaid
flowchart LR
    blocks --> service
    service --> http
    http --> http2
    http --> http3
    http --> ws[web-services]
    http --> proxy[http-proxy]
    http --> auth
    http --> wamp
    ws --> wamp
    http --> upnp
    service --> upnp
    ws --> upnp
    service --> mqtt
    service --> coap
    service --> xmpp
    service --> ssh
    service --> ftp
    http2 --> grpc
    http --> graphql
    http --> stomp
    http --> dns[dns DoH]
    service --> kafka
    service --> amqp
    service --> nats
    service --> redis
    service --> postgresql
    service --> mysql
    service --> smtp
    service --> imap
    service --> dns2[dns]
    service --> ldap
    service --> snmp
    service --> syslog
    service --> modbus
    service --> terminals
    service --> telnet
    service --> clustercore[cluster/core]
    clustercore --> clusterdisc[cluster/discovery]
    clusterdisc --> dns2
    service --> coord[cluster-coordination]
    coord --> clustercore
    clustercore --> grpc
    clustercore --> nats
    clustercore --> http
    service --> rtsp
    service --> rtp
    service --> sip
```

---

<a id="modules"></a>
## Modules

| Category | Module | Artifact | Description |
|----------|--------|----------|-------------|
| **core** | blocks | lego-flow-blocks | Core data processing: `DP<I,O>` processors, `DF<T>` filters, Context, State, Statistics |
| **core** | service | lego-flow-service | Service-oriented framework: lifecycle, scoped contexts, users/roles, channel management |
| **core** | acl | lego-flow-acl | Access control & certificate management: domain-scoped users, groups, roles, named access rules, certificates, SASL/TLS utilities |
| **web** | http | lego-flow-http | HTTP/1.1 (RFC 2616): pluggable features, SSL/HSTS, WebSocket, response caching, static content |
| **web** | http2 | lego-flow-http2 | HTTP/2 (RFC 9113): binary framing, HPACK, stream multiplexing, flow control, server push |
| **web** | http3 | lego-flow-http3 | HTTP/3 (RFC 9114): QUIC transport (RFC 9000), QPACK compression, 0-RTT, connection migration |
| **web** | web-services | lego-flow-web-services | Web service endpoints: routing, content negotiation, request/response mapping |
| **web** | http-proxy | lego-flow-http-proxy | HTTP forward/reverse/caching proxy (RFC 7230 §5.7): CONNECT, load balancing, health checks |
| **iot** | upnp | lego-flow-upnp | UPnP/DLNA: SSDP discovery, SOAP control, GENA eventing, media server/renderer, control point |
| **iot** | coap | lego-flow-coap | CoAP (RFC 7252): constrained REST, observe (RFC 7641), blockwise transfer (RFC 7959) |
| **auth** | gssapi | lego-flow-gssapi | GSS-API / Kerberos V5 / SPNEGO primitives (RFC 2743, RFC 4178) |
| **auth** | http-auth | lego-flow-http-auth-* | HTTP authentication: core, Basic/Digest, OAuth 2.0/OIDC, SSO/SAML, SPNEGO |
| **messaging** | kafka | lego-flow-kafka | Apache Kafka wire protocol: produce, fetch, consumer groups, exactly-once |
| **messaging** | amqp | lego-flow-amqp | AMQP 1.0 (ISO 19464): frames, sessions, links, delivery semantics |
| **messaging** | stomp | lego-flow-stomp | STOMP 1.2: text messaging over TCP/WebSocket |
| **messaging** | nats | lego-flow-nats | NATS: pub/sub, request/reply, JetStream persistent streaming |
| **messaging** | mqtt | lego-flow-mqtt | MQTT v3.1.1/v5.0: pub/sub, QoS 0/1/2, topic wildcards, broker + client |
| **messaging** | xmpp | lego-flow-xmpp | XMPP (RFC 6120/6121): presence, messaging, roster + IoT extensions |
| **messaging** | wamp | lego-flow-wamp | WAMP: invariant core (RPC + Pub/Sub) + WebSocket adapter |
| **rpc** | grpc | lego-flow-grpc | gRPC: HTTP/2 transport, protobuf wire format, 4 streaming modes |
| **rpc** | graphql | lego-flow-graphql | GraphQL: schema, query/mutation/subscription, validation, introspection |
| **database** | redis | lego-flow-redis | Redis RESP2/RESP3: commands, pub/sub, streams, pipelining, cluster |
| **database** | postgresql | lego-flow-postgresql | PostgreSQL v3: extended query protocol, COPY, LISTEN/NOTIFY |
| **database** | mysql | lego-flow-mysql | MySQL: client/server protocol, prepared statements, auth plugins |
| **email** | smtp | lego-flow-smtp | SMTP (RFC 5321): AUTH, STARTTLS, MIME, pipelining, DSN |
| **email** | imap | lego-flow-imap | IMAP4rev2 (RFC 9051): FETCH, SEARCH, IDLE, CONDSTORE |
| **network** | dns | lego-flow-dns | DNS (RFC 1034/1035): all record types, DNSSEC, DoH, DoT |
| **network** | ldap | lego-flow-ldap | LDAP v3 (RFC 4511): BER codec, search, bind, STARTTLS |
| **network** | snmp | lego-flow-snmp | SNMP v3 (RFC 3411-3418): USM security, traps, bulk operations |
| **network** | syslog | lego-flow-syslog | Syslog (RFC 5424): structured messages, UDP/TCP/TLS transport |
| **network** | modbus | lego-flow-modbus | Modbus TCP: function codes, MBAP framing, client + server |
| **network** | terminals | lego-flow-terminals-* | Terminal emulation: VT52, VT100-500, ANSI, XTERM, display model, escape parser |
| **network** | telnet | lego-flow-telnet-* | Telnet protocol (RFC 854): parser, option negotiation (RFC 855), gateway |
| **network** | ssh | lego-flow-ssh | SSH-2 (RFC 4251-4256): transport, auth, channels, SFTP, SCP |
| **network** | ftp | lego-flow-ftp | FTP/FTPS (RFC 959, RFC 4217): client + server, TLS |
| **network** | cluster/core | lego-flow-cluster-core | Cluster membership, events, lifecycle, consistent hashing |
| **network** | cluster/discovery | lego-flow-cluster-discovery | DNS-SD/mDNS (RFC 6762/8305) service discovery |
| **service** | cluster-coordination | lego-flow-cluster-coordination | etcd v3: shared state, leases, locks, leader election |
| **media** | rtsp | lego-flow-rtsp | RTSP 2.0 (RFC 7826): streaming control, SDP negotiation |
| **media** | rtp | lego-flow-rtp | RTP/RTCP (RFC 3550): real-time transport, jitter buffer, SSRC management |
| **media** | sip | lego-flow-sip | SIP (RFC 3261): VoIP signaling, dialog state machine, registration |
| **infra** | demos | lego-flow-demos | Demo classes for each protocol (excluded from install/deploy) |
| **infra** | benchmarks | lego-flow-benchmarks | JMH microbenchmarks: HTTP throughput, MQTT latency, auth, codec serialization |
| **infra** | interop-tests | lego-flow-interop-tests | Protocol interoperability tests against real servers (Docker Compose) |

---

<a id="jdk-25-features"></a>
## JDK 25 Features

Lego Flow targets JDK 25 and builds on the stable language features below
(usage verified in the source tree):

| JDK | Feature | Usage in Lego Flow |
|-----|---------|-------------------|
| 21 | **Virtual Threads** (JEP 444) | All server accept loops and per-session threads; `SelectableChannelManager` connection/processing pools — `Executors.newVirtualThreadPerTaskExecutor()` throughout |
| 21 | **Pattern Matching for switch** (JEP 441) | Message dispatch over sealed hierarchies — `WampSerializer`'s `switch` over `WampMessage` subtypes (`case WampMessage.Hello m ->`); int-code switches in protocol codecs (Kafka `ApiVersionsCodec`) |
| 17+ | **Sealed Types + Exhaustive Switch** | 45 sealed interfaces across the protocol message hierarchies (`WampMessage`, `PgMessage`, `RespType`, search criteria, …) with compiler-verified exhaustive dispatch |
| 25 | **Foreign Function & Memory API** (JEP 454→) | Potential zero-copy buffer handling in DataProcessor for high-performance I/O |

Features introduced in JDK 22–25 — Structured Concurrency (JEP 480), Scoped
Values (JEP 481), Stream Gatherers (JEP 485), unnamed variables (JEP 456) —
are not yet used in production code paths: context propagation is done by
explicit `Context` passing (the DP/DF design), and service startup is a
sequential dependency-ordered loop in `AbstractServicesManager.startAll()`.

---

---

<a id="performance"></a>
## Performance Optimizations

Lego Flow applies several performance optimizations across all protocol modules:

### Buffer Pooling

A unified `BufferPool` utility (in the `service` module) provides high-performance,
thread-safe buffer pooling across all protocol codecs. This eliminates repeated
`ByteBuffer.allocate()` calls during encode/decode operations, achieving **35-50%
reduction in memory allocations** as proven in SIP/RTP benchmarks.

**Key characteristics:**
- Thread-safe via `ConcurrentLinkedQueue` (lock-free, no contention)
- Configurable pool size limits per-protocol
- Automatic buffer recycling when pool space is available
- Metrics: hit ratio, total gets, allocations, pool size
- Smart sizing: zero-capacity requests return empty buffers; small requests use default 1024-byte capacity

**Applied to 30+ protocol codecs:**
SIP, RTP, Redis, MQTT, STOMP, DNS, MySQL, PostgreSQL, AMQP, Kafka, SSH, gRPC,
HTTP/2, HTTP/3, WebSocket, LDAP, SNMP, Syslog, Modbus, CoAP, RTSP, XMPP, and more.

### Virtual Thread Architecture

All server implementations use **virtual threads** via `Executors.newVirtualThreadPerTaskExecutor()`
(JEP 444), enabling **20-30% CPU usage improvement** and dramatically better resource
utilization compared to fixed thread pools.

**Virtual thread usage across:**
- All server accept loops (HTTP, HTTPS, WebSocket)
- All database server handlers (MySQL, PostgreSQL, Redis)
- All messaging brokers (Kafka, AMQP, MQTT, STOMP, NATS, XMPP, WAMP)
- All network protocol servers (SSH, FTP, LDAP, SNMP, Syslog, Modbus, DNS)
- All media servers (SIP, RTP, RTSP)
- All IoT servers (CoAP, UPnP/DLNA)
- `SelectableChannelManager` event loop and dispatch
- Health checker scheduled tasks (via `Thread.ofVirtual()`)

### Thread Management

- **`SelectableChannelManager`**: Virtual thread pools for connection handling and message processing, single virtual selector thread
- **Individual servers**: Each uses `Executors.newVirtualThreadPerTaskExecutor()` for accept loops
- **Health checking**: Uses `ScheduledExecutorService` with virtual thread factory

### DP/DF Pattern Consistency

All protocol modules follow the `DP<I,O>` (DataProcessor) and `DF<T>` (DataFilter) abstractions
from the `blocks` module, providing:
- Uniform filter chains via `List<DataFilter<T>>` (thread-safe `CopyOnWriteArrayList` in `AbstractDataProcessor`)
- Consistent state management with `ProcessorState` and `StateListener`
- Built-in statistics collection via `ProcessorStatistics`
- Scoped contexts (`ApplicationScope`, `SessionScope`, `RequestScope`) carried on the `Context` object and propagated by passing it through the pipeline

### Transport Path Optimizations

The service transport path (selector loop ↔ protocol cores) is measured with the
JMH suite (`benchmarks`) and a per-protocol A/B `TransportEvaluationTest` suite:
- **Inline outbound drain** — writable events dispatch on the selector thread, no
  virtual-thread task hop
- **No-timeout data select** — unbounded `select()` plus a 1 s backstop wakeup
  scheduler; cross-thread registration sites wake the selector explicitly (no
  poll-window tail)
- **Wait-free inbound handoff** — the inbound ring signals its reader with a
  volatile flag + `LockSupport` park (no AQS semaphore)
- **Pooled send-copy** — outbound copies return to the shared `BufferPool`
- **Statistics fast path** — `ProcessorStatistics` records through a per-direction
  resolved counter pair and falls back to the full map when multiple types appear
- **Single-item DP/DF forms** — `consumeSingle`/`submitSingle` build the
  single-element array in one place


<a id="dual-api-design"></a>
## Dual API Design

Starting from the **service** module upward, all public APIs expose both synchronous and asynchronous variants in procedural and functional styles:

### Sync vs Async (wrapper pattern)
```java
// Procedural sync
service.consume(ctx, data);

// Procedural async (lightweight wrapper, runs on virtual thread)
CompletableFuture<Void> f = asyncService.consume(ctx, data);
```

### Procedural vs Functional (combined in same interfaces)
```java
// Procedural
service.consume(ctx, data);
manager.start("myService");

// Functional (lambda-friendly, composable)
pipeline.map(transform).filter(predicate).forEach(handler);
router.route("/api/users").method(GET).handle(ctx -> respond(ctx));

// Service defined entirely with lambdas
var svc = ServiceBuilder.<String, Integer>create("parser")
    .onConsume((ctx, data) -> Integer.parseInt(data))
    .onSubmit((ctx, num) -> String.valueOf(num))
    .build();
```

---

<a id="quick-start"></a>
## Quick Start

### Prerequisites
- **Java 25+**
- **Maven 3.9+** or **Gradle 9.5+** (wrapper included)

### Build with Maven
```bash
mvn clean install
```

> **Tip:** Use `-T 1C` for parallel builds (one thread per CPU core):
> ```bash
> mvn -T 1C clean install
> ```


To build a subset of modules, restrict the reactor with `-pl`/`-am`
(Maven) or address a specific project (Gradle, below).

### Build with Gradle
```bash
./gradlew build
```

Gradle builds with parallel execution (up to 10 workers) and build caching enabled by default.

### Build a specific module
```bash
# Maven
mvn compile -pl blocks -am

# Gradle
./gradlew :lego-flow-blocks:build
```

---

<a id="building-and-running"></a>
## Building & Running

### Maven
```bash
# Build all modules
mvn clean install

# Parallel build (one thread per CPU core)
mvn -T 1C clean install

# Run all tests
mvn test

# Build specific module with dependencies
mvn compile -pl service -am

# Run tests for a specific module
mvn test -pl blocks
```

### Gradle
```bash
# Build all modules (parallel, up to 10 workers)
./gradlew build

# Run all tests
./gradlew test

# Build specific module
./gradlew :lego-flow-service:build

# Run tests for a specific module
./gradlew :lego-flow-blocks:test
```

---

<a id="testing"></a>
## Testing

Each module includes:
- **Unit tests** for individual components
- **Functional demo tests** exercising real usage patterns from simplest to complex
- **API style tests** covering procedural sync, procedural async, functional sync, functional async
- **Interoperability integration tests** validating protocols against real servers (requires Docker)

Current test count: **16,121** across 61 source modules — 55 protocol leaves
in 9 categories, plus core (blocks, service, acl, cluster-coordination),
demos, and benchmarks

---

<a id="benchmarking"></a>
## Benchmarking

The `benchmarks/` module contains JMH-based microbenchmarks for protocol throughput, latency, and serialization performance.

### Maven
```bash
# Build benchmarks
mvn package -pl benchmarks -am -DskipTests

# Run all benchmarks
java -jar benchmarks/target/lego-flow-benchmarks-0.2.0-SNAPSHOT.jar

# Run specific category
java -jar benchmarks/target/lego-flow-benchmarks-0.2.0-SNAPSHOT.jar ".*HttpThroughputBenchmark.*"
```

### Gradle
```bash
# Build and run all benchmarks
./gradlew :benchmarks:runBenchmarks

# Run specific benchmark category
./gradlew :benchmarks:runBenchmarks --args=".*HttpThroughputBenchmark.*"

# Run with custom JVM args (mirrors Maven execution)
./gradlew :benchmarks:runBenchmarks --args="-rf json -wi 2 -w 5s -i 3 -f 1"
```

### Benchmark Categories

| Package | Benchmarks |
|---------|------------|
| `http` | `HttpThroughputBenchmark` — request/response serialization, roundtrip performance |
| `messaging` | `MqttLatencyBenchmark` — packet encoding/decoding for QoS 0/1/2 |
| `auth` | `AuthHandshakeBenchmark` — Basic auth validation against user store |
| `codec` | `CodecSerializationBenchmark` — HTTP vs RESP codec serialization/deserialization |
| `service` | `PipelineOverhead`, `SelectWakeup`, `ServiceComposition`, `SslFilter`, `TransportHandoff` — the service transport path |
| `blocks` | `DpDfOverheadBenchmark` — DP/DF invocation overhead |
| `comparison` | A/B protocol suites: CoAP, DNS, HTTP, MQTT, Redis, SMTP |
| root | `BufferPoolingBenchmark` — `BufferPool` throughput |

See [benchmarks/README.md](benchmarks/README.md) for details.

---

<a id="interoperability"></a>
## Interoperability Testing

The `interop-tests/` module validates protocol implementations against real reference servers.
Each interop group has its **own** Docker Compose file — start only the group you are running
(see [interop-tests/doc/ci-groups.md](interop-tests/doc/ci-groups.md)):

| Group | Compose file |
|-------|--------------|
| `interop-messaging-core` | `interop-tests/docker-compose.core.yml` (artemis, rabbitmq, mosquitto) |
| `interop-kafka` | `interop-tests/docker-compose.kafka.yml` (kafka) |
| `interop-wamp` | `interop-tests/docker-compose.wamp.yml` (crossbar) |
| `interop-ssh` | cells 2–4 in-process; cell 1 uses the `interop-tests/docker/sshd` OpenSSH image (port 2222) |
| `interop-web` | `interop-tests/docker-compose.web.yml` (nginx) |
| `interop-database` | `interop-tests/docker-compose.database.yml` (redis, postgres, mysql) |
| `interop-email` | `interop-tests/docker-compose.email.yml` (mailpit, dovecot) |
| `interop-directory` | `interop-tests/docker-compose.directory.yml` (openldap) |
| `interop-filetransfer` | `interop-tests/docker-compose.filetransfer.yml` (vsftpd, telnetd) |
| `interop-messaging` | `interop-tests/docker-compose.messaging.yml` (nats, prosody) |
| `interop-infra` | `interop-tests/docker-compose.infra.yml` (rsyslog, californium, mediamtx+ffmpeg, asterisk) |

Local-only verification tests without a CI group (dns, grpc, rtp, terminal, ssh) carry
`@Tag("interop-local-only")` and run in unfiltered local full-suite runs only.

### Maven
```bash
# Start one group's reference servers (e.g. core = artemis, rabbitmq, mosquitto)
docker compose -f interop-tests/docker-compose.core.yml up -d

# Verify that group's services are healthy
docker compose -f interop-tests/docker-compose.core.yml ps

# Run that group's interop tests (tests are skipped by default)
mvn verify -pl interop-tests -am -DskipInteropTests=false -Dinterop.group=interop-messaging-core

# Stop that group's reference servers when done
docker compose -f interop-tests/docker-compose.core.yml down
```

### Gradle
```bash
# Run all interoperability tests (Docker services must be running)
# Note: Tests are skipped by default; use -PskipInteropTests=false to enable
./gradlew :interop-tests:test -PskipInteropTests=false

# Run a single group
./gradlew :interop-tests:test -PskipInteropTests=false -Pinterop.group=interop-messaging-core

# Run specific test class
./gradlew :interop-tests:test -PskipInteropTests=false --tests "ssg.legoflow.interop.http.HttpNginxInteropTest"

# Run with custom server addresses (Gradle properties are forwarded to the test JVM)
./gradlew :interop-tests:test -PskipInteropTests=false -Pinterop.nginx.host=myhost -Pinterop.nginx.port=80 -Pinterop.mosquitto.host=mqtt.local -Pinterop.mosquitto.port=1883

# Verify results: check test report
open interop-tests/build/reports/tests/test/index.html
```

### Test Coverage

The suite covers 33 test classes and ~279 tests across HTTP, MQTT, AMQP,
STOMP, Kafka, WAMP, DNS, Redis, PostgreSQL, MySQL, LDAP, SMTP, FTP, IMAP,
NATS, XMPP, Telnet, terminal emulators, CoAP, gRPC, RTP, RTSP, SIP, and
Syslog — plus the SSH interop cells (CI: 30 + 4 + 4 + 5; local-only: 21 + 1).
Group scope, reference services, and run commands:
[interop-tests/README.md](interop-tests/README.md) and
[interop-tests/doc/ci-groups.md](interop-tests/doc/ci-groups.md).

---

<a id="roadmap"></a>
## Roadmap

v0.1.0 released. The framework covers 40+ protocol modules across 9 categories.
The 0.2.0 development cycle focuses on protocol completeness, stability, and production readiness.

### Cluster Protocols (0.2.0 — ✅ Complete)

Multi-node clustering support for deploying Lego Flow services across multiple nodes:

| Phase | Capability | Protocol | Status |
|-------|-----------|----------|--------|
| 1 | Core abstractions | ClusterNode, ClusterEvent, ClusterMembership | ✅ Done |
| 2 | Zero-config discovery | DNS-SD/mDNS (RFC 6762/8305) | ✅ Done |
| 3 | Shared state + election | etcd v3 client (Raft-backed) | ✅ Done |
| 4 | Client-side RPC load balancing | gRPC cluster resolver + balancers | ✅ Done |
| 5 | Cluster messaging bus | NATS pub/sub + ordered invalidation | ✅ Done |
| 6 | Data partitioning + sticky sessions | Consistent Hashing (Ketama) + HTTP sticky sessions | ✅ Done |
| 7 | Cache coherence | Cross-node cache invalidation | ✅ Done |
| 8 | Integration demos | End-to-end cluster scenarios | ✅ Done |

---

<a id="documentation"></a>
## Documentation

> Root documentation: [Architecture](doc/ARCHITECTURE.md) | [Requirements](doc/REQUIREMENTS.md) | [Protocol Implementation Guidelines](doc/PROTOCOL-GUIDELINES.md) | [DP/DF Compliance](doc/COMPARISON.md) | [Benchmark Comparison](doc/COMPARISON.md)

### Module Documentation

#### Core
- **blocks/** — [README](blocks/README.md) | [Architecture](blocks/doc/ARCHITECTURE.md) | [Requirements](blocks/doc/REQUIREMENTS.md)
- **service/** — [README](service/README.md) | [Architecture](service/doc/ARCHITECTURE.md) | [Requirements](service/doc/REQUIREMENTS.md) | [Compliance](service/doc/COMPLIANCE.md)

#### Web (web/)
- **http/** — [README](web/http/README.md) | [Architecture](web/http/doc/ARCHITECTURE.md) | [Requirements](web/http/doc/REQUIREMENTS.md) | [Compliance](web/http/doc/COMPLIANCE.md)
- **http2/** — [README](web/http2/README.md) | [Architecture](web/http2/doc/ARCHITECTURE.md) | [Requirements](web/http2/doc/REQUIREMENTS.md) | [Compliance](web/http2/doc/COMPLIANCE.md)
- **http3/** — [README](web/http3/README.md) | [Architecture](web/http3/doc/ARCHITECTURE.md) | [Requirements](web/http3/doc/REQUIREMENTS.md) | [Compliance](web/http3/doc/COMPLIANCE.md)
- **web-services/** — [README](web/web-services/README.md) | [Architecture](web/web-services/doc/ARCHITECTURE.md) | [Requirements](web/web-services/doc/REQUIREMENTS.md) | [Compliance](web/web-services/doc/COMPLIANCE.md)
- **http-proxy/** — [README](web/http-proxy/README.md) | [Architecture](web/http-proxy/doc/ARCHITECTURE.md) | [Requirements](web/http-proxy/doc/REQUIREMENTS.md) | [Compliance](web/http-proxy/doc/COMPLIANCE.md)

#### IoT (iot/)
- **upnp/** — [README](iot/upnp/README.md) | [Architecture](iot/upnp/doc/ARCHITECTURE.md) | [Requirements](iot/upnp/doc/REQUIREMENTS.md) | [Compliance](iot/upnp/doc/COMPLIANCE.md)
- **coap/** — [README](iot/coap/README.md) | [Architecture](iot/coap/doc/ARCHITECTURE.md) | [Requirements](iot/coap/doc/REQUIREMENTS.md) | [Compliance](iot/coap/doc/COMPLIANCE.md)

#### Auth (auth/)
- **gssapi/** — [README](auth/gssapi/README.md) | [Architecture](auth/gssapi/doc/ARCHITECTURE.md) | [Requirements](auth/gssapi/doc/REQUIREMENTS.md) | [Compliance](auth/gssapi/doc/COMPLIANCE.md)
- **http-auth/**
  - **core/** — [README](auth/http-auth/core/README.md) | [Architecture](auth/http-auth/core/doc/ARCHITECTURE.md) | [Requirements](auth/http-auth/core/doc/REQUIREMENTS.md) | [Compliance](auth/http-auth/core/doc/COMPLIANCE.md)
  - **basic-digest/** — [README](auth/http-auth/basic-digest/README.md) | [Architecture](auth/http-auth/basic-digest/doc/ARCHITECTURE.md) | [Requirements](auth/http-auth/basic-digest/doc/REQUIREMENTS.md) | [Compliance](auth/http-auth/basic-digest/doc/COMPLIANCE.md)
  - **oauth/** — [README](auth/http-auth/oauth/README.md) | [Architecture](auth/http-auth/oauth/doc/ARCHITECTURE.md) | [Requirements](auth/http-auth/oauth/doc/REQUIREMENTS.md) | [Compliance](auth/http-auth/oauth/doc/COMPLIANCE.md)
  - **sso/** — [README](auth/http-auth/sso/README.md) | [Architecture](auth/http-auth/sso/doc/ARCHITECTURE.md) | [Requirements](auth/http-auth/sso/doc/REQUIREMENTS.md) | [Compliance](auth/http-auth/sso/doc/COMPLIANCE.md)
  - **spnego/** — [README](auth/http-auth/spnego/README.md) | [Architecture](auth/http-auth/spnego/doc/ARCHITECTURE.md) | [Requirements](auth/http-auth/spnego/doc/REQUIREMENTS.md) | [Compliance](auth/http-auth/spnego/doc/COMPLIANCE.md)

#### Messaging (messaging/)
- **kafka/** — [README](messaging/kafka/README.md) | [Architecture](messaging/kafka/doc/ARCHITECTURE.md) | [Requirements](messaging/kafka/doc/REQUIREMENTS.md) | [Compliance](messaging/kafka/doc/COMPLIANCE.md)
- **amqp/** — [README](messaging/amqp/README.md) | [Architecture](messaging/amqp/doc/ARCHITECTURE.md) | [Requirements](messaging/amqp/doc/REQUIREMENTS.md) | [Compliance](messaging/amqp/doc/COMPLIANCE.md)
- **stomp/** — [README](messaging/stomp/README.md) | [Architecture](messaging/stomp/doc/ARCHITECTURE.md) | [Requirements](messaging/stomp/doc/REQUIREMENTS.md) | [Compliance](messaging/stomp/doc/COMPLIANCE.md)
- **nats/** — [README](messaging/nats/README.md) | [Architecture](messaging/nats/doc/ARCHITECTURE.md) | [Requirements](messaging/nats/doc/REQUIREMENTS.md) | [Compliance](messaging/nats/doc/COMPLIANCE.md)
- **mqtt/** — [README](messaging/mqtt/README.md) | [Architecture](messaging/mqtt/doc/ARCHITECTURE.md) | [Requirements](messaging/mqtt/doc/REQUIREMENTS.md) | [Compliance](messaging/mqtt/doc/COMPLIANCE.md)
- **xmpp/** — [README](messaging/xmpp/README.md) | [Architecture](messaging/xmpp/doc/ARCHITECTURE.md) | [Requirements](messaging/xmpp/doc/REQUIREMENTS.md) | [Compliance](messaging/xmpp/doc/COMPLIANCE.md)
- **wamp/** — [README](messaging/wamp/README.md) | [Architecture](messaging/wamp/doc/ARCHITECTURE.md) | [Requirements](messaging/wamp/doc/REQUIREMENTS.md) | [Compliance](messaging/wamp/doc/COMPLIANCE.md)

#### RPC (rpc/)
- **grpc/** — [README](rpc/grpc/README.md) | [Architecture](rpc/grpc/doc/ARCHITECTURE.md) | [Requirements](rpc/grpc/doc/REQUIREMENTS.md) | [Compliance](rpc/grpc/COMPLIANCE.md)
- **graphql/** — [README](rpc/graphql/README.md) | [Architecture](rpc/graphql/doc/ARCHITECTURE.md) | [Requirements](rpc/graphql/doc/REQUIREMENTS.md) | [Compliance](rpc/graphql/doc/COMPLIANCE.md)

#### Database (database/)
- **redis/** — [README](database/redis/README.md) | [Architecture](database/redis/doc/ARCHITECTURE.md) | [Requirements](database/redis/doc/REQUIREMENTS.md) | [Compliance](database/redis/doc/COMPLIANCE.md)
- **postgresql/** — [README](database/postgresql/README.md) | [Architecture](database/postgresql/doc/ARCHITECTURE.md) | [Requirements](database/postgresql/doc/REQUIREMENTS.md) | [Compliance](database/postgresql/doc/COMPLIANCE.md)
- **mysql/** — [README](database/mysql/README.md) | [Architecture](database/mysql/doc/ARCHITECTURE.md) | [Requirements](database/mysql/doc/REQUIREMENTS.md) | [Compliance](database/mysql/doc/COMPLIANCE.md)

#### Email (email/)
- **smtp/** — [README](email/smtp/README.md) | [Architecture](email/smtp/doc/ARCHITECTURE.md) | [Requirements](email/smtp/doc/REQUIREMENTS.md) | [Compliance](email/smtp/doc/COMPLIANCE.md)
- **imap/** — [README](email/imap/README.md) | [Architecture](email/imap/doc/ARCHITECTURE.md) | [Requirements](email/imap/doc/REQUIREMENTS.md) | [Compliance](email/imap/doc/COMPLIANCE.md)

#### Network (network/)
- **dns/** — [README](network/dns/README.md) | [Architecture](network/dns/doc/ARCHITECTURE.md) | [Requirements](network/dns/doc/REQUIREMENTS.md) | [Compliance](network/dns/doc/COMPLIANCE.md)
- **ldap/** — [README](network/ldap/README.md) | [Architecture](network/ldap/doc/ARCHITECTURE.md) | [Requirements](network/ldap/doc/REQUIREMENTS.md) | [Compliance](network/ldap/doc/COMPLIANCE.md)
- **snmp/** — [README](network/snmp/README.md) | [Architecture](network/snmp/doc/ARCHITECTURE.md) | [Requirements](network/snmp/doc/REQUIREMENTS.md) | [Compliance](network/snmp/doc/COMPLIANCE.md)
- **syslog/** — [README](network/syslog/README.md) | [Architecture](network/syslog/doc/ARCHITECTURE.md) | [Requirements](network/syslog/doc/REQUIREMENTS.md) | [Compliance](network/syslog/doc/COMPLIANCE.md)
- **terminals/** — [README](network/terminals/README.md)
  - **terminals-base/** — [README](network/terminals/terminals-base/README.md) | [Architecture](network/terminals/terminals-base/doc/ARCHITECTURE.md) | [Requirements](network/terminals/terminals-base/doc/REQUIREMENTS.md) | [Compliance](network/terminals/terminals-base/doc/COMPLIANCE.md)
  - **vt52/** — [README](network/terminals/vt52/README.md) | [Architecture](network/terminals/vt52/doc/ARCHITECTURE.md) | [Requirements](network/terminals/vt52/doc/REQUIREMENTS.md) | [Compliance](network/terminals/vt52/doc/COMPLIANCE.md)
  - **vt100/** — [README](network/terminals/vt100/README.md) | [Architecture](network/terminals/vt100/doc/ARCHITECTURE.md) | [Requirements](network/terminals/vt100/doc/REQUIREMENTS.md) | [Compliance](network/terminals/vt100/doc/COMPLIANCE.md)
  - **vt200/** — [README](network/terminals/vt200/README.md) | [Architecture](network/terminals/vt200/doc/ARCHITECTURE.md) | [Requirements](network/terminals/vt200/doc/REQUIREMENTS.md) | [Compliance](network/terminals/vt200/doc/COMPLIANCE.md)
  - **vt400/** — [README](network/terminals/vt400/README.md) | [Architecture](network/terminals/vt400/doc/ARCHITECTURE.md) | [Requirements](network/terminals/vt400/doc/REQUIREMENTS.md) | [Compliance](network/terminals/vt400/doc/COMPLIANCE.md)
  - **vt500/** — [README](network/terminals/vt500/README.md) | [Architecture](network/terminals/vt500/doc/ARCHITECTURE.md) | [Requirements](network/terminals/vt500/doc/REQUIREMENTS.md) | [Compliance](network/terminals/vt500/doc/COMPLIANCE.md)
  - **ansi/** — [README](network/terminals/ansi/README.md) | [Architecture](network/terminals/ansi/doc/ARCHITECTURE.md) | [Requirements](network/terminals/ansi/doc/REQUIREMENTS.md) | [Compliance](network/terminals/ansi/doc/COMPLIANCE.md)
  - **xterm/** — [README](network/terminals/xterm/README.md) | [Architecture](network/terminals/xterm/doc/ARCHITECTURE.md) | [Requirements](network/terminals/xterm/doc/REQUIREMENTS.md) | [Compliance](network/terminals/xterm/doc/COMPLIANCE.md)
- **telnet/** — [README](network/telnet/README.md)
  - **telnet-base/** — [README](network/telnet/telnet-base/README.md) | [Architecture](network/telnet/telnet-base/doc/ARCHITECTURE.md) | [Requirements](network/telnet/telnet-base/doc/REQUIREMENTS.md) | [Compliance](network/telnet/telnet-base/doc/COMPLIANCE.md)
  - **telnet-negotiation/** — [README](network/telnet/telnet-negotiation/README.md) | [Architecture](network/telnet/telnet-negotiation/doc/ARCHITECTURE.md) | [Requirements](network/telnet/telnet-negotiation/doc/REQUIREMENTS.md) | [Compliance](network/telnet/telnet-negotiation/doc/COMPLIANCE.md)
  - **telnet-gateway/** — [README](network/telnet/telnet-gateway/README.md) | [Architecture](network/telnet/telnet-gateway/doc/ARCHITECTURE.md) | [Requirements](network/telnet/telnet-gateway/doc/REQUIREMENTS.md) | [Compliance](network/telnet/telnet-gateway/doc/COMPLIANCE.md)
- **modbus/** — [README](network/modbus/README.md) | [Architecture](network/modbus/doc/ARCHITECTURE.md) | [Requirements](network/modbus/doc/REQUIREMENTS.md) | [Compliance](network/modbus/doc/COMPLIANCE.md)
- **ssh/** — [README](network/ssh/README.md) | [Architecture](network/ssh/doc/ARCHITECTURE.md) | [Requirements](network/ssh/doc/REQUIREMENTS.md) | [Compliance](network/ssh/doc/COMPLIANCE.md)
- **ftp/** — [README](network/ftp/README.md) | [Architecture](network/ftp/doc/ARCHITECTURE.md) | [Requirements](network/ftp/doc/REQUIREMENTS.md) | [Compliance](network/ftp/doc/COMPLIANCE.md)

#### Media (media/)
- **rtsp/** — [README](media/rtsp/README.md) | [Architecture](media/rtsp/doc/ARCHITECTURE.md) | [Requirements](media/rtsp/doc/REQUIREMENTS.md) | [Compliance](media/rtsp/doc/COMPLIANCE.md)
- **rtp/** — [README](media/rtp/README.md) | [Architecture](media/rtp/doc/ARCHITECTURE.md) | [Requirements](media/rtp/doc/REQUIREMENTS.md) | [Compliance](media/rtp/doc/COMPLIANCE.md)
- **sip/** — [README](media/sip/README.md) | [Architecture](media/sip/doc/ARCHITECTURE.md) | [Requirements](media/sip/doc/REQUIREMENTS.md) | [Compliance](media/sip/doc/COMPLIANCE.md)

#### Infrastructure
- **demos/** — [Architecture](demos/doc/ARCHITECTURE.md) | [Requirements](demos/doc/REQUIREMENTS.md)
- **benchmarks/** — [README](benchmarks/README.md) | [Architecture](benchmarks/doc/ARCHITECTURE.md) | [Requirements](benchmarks/doc/REQUIREMENTS.md)
- **interop-tests/** — [README](interop-tests/README.md) | [Architecture](interop-tests/doc/ARCHITECTURE.md) | [Requirements](interop-tests/doc/REQUIREMENTS.md)

---


> **Root documentation:** [Architecture](doc/ARCHITECTURE.md) | [Requirements](doc/REQUIREMENTS.md) | [Benchmark Comparison](doc/COMPARISON.md) | [Protocol Compliance](doc/COMPLIANCE.md) | [Performance Improvements](doc/PERFORMANCE_IMPROVEMENTS.md) | [Release Procedure](doc/RELEASE_PROCEDURE.md)

---

<a id="installation"></a>
## Installation

Lego Flow is published to [GitHub Packages](https://maven.pkg.github.com/000ssg/lego-flow).

### Repository Configuration

**Maven** (`~/.m2/settings.xml` or project `pom.xml`):
```xml
<repositories>
    <repository>
        <id>github-000ssg-lego-flow</id>
        <url>https://maven.pkg.github.com/000ssg/lego-flow</url>
    </repository>
</repositories>
```

Authentication is required. Set up credentials in `~/.m2/settings.xml`:
```xml
<servers>
    <server>
        <id>github-000ssg-lego-flow</id>
        <username>YOUR_GITHUB_USERNAME</username>
        <password>YOUR_PAT_TOKEN</password>
    </server>
</servers>
```

**Gradle** (`build.gradle.kts`):
```kotlin
repositories {
    maven {
        url = uri("https://maven.pkg.github.com/000ssg/lego-flow")
        credentials {
            username = "YOUR_GITHUB_USERNAME"  // or system environment variable
            password = "YOUR_PAT_TOKEN"         // Personal Access Token with read:packages scope
        }
    }
}
```

### Adding Dependencies

All published artifacts use the `lego-flow-*` prefix (groupId: `ssg`). Choose the modules you need:

| Artifact | Description |
|---|---|
| `ssg:lego-flow-blocks:0.2.0-SNAPSHOT` | Core abstractions: DataProcessor, DataFilter, Context, pipelines |
| `ssg:lego-flow-service:0.2.0-SNAPSHOT` | Service lifecycle, channel management, scoped contexts, NIO channels |

**Maven:**
```xml
<dependency>
    <groupId>ssg</groupId>
    <artifactId>lego-flow-blocks</artifactId>
    <version>0.2.0-SNAPSHOT</version>
</dependency>
<dependency>
    <groupId>ssg</groupId>
    <artifactId>lego-flow-service</artifactId>
    <version>0.2.0-SNAPSHOT</version>
</dependency>
```

**Gradle (Kotlin DSL):**
```kotlin
dependencies {
    implementation("ssg:lego-flow-blocks:0.2.0-SNAPSHOT")
    implementation("ssg:lego-flow-service:0.2.0-SNAPSHOT")
}
```

> **Note:** Protocol-specific modules (HTTP, MQTT, PostgreSQL, etc.) are also available. See [Modules](#modules) for the full list. Artifact naming follows the pattern `lego-flow-<module-name>`.

---

<a id="license"></a>
## License

MIT

---

<a id="authors"></a>
## Authors

- **Sergey Sidorov**
- **AI assistant** — AI pair programmer
