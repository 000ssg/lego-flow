# Interop-Tests Module — Architecture

## Module Purpose

The **interop-tests** module validates Lego Flow protocol implementations against real reference server implementations. It provides confidence that the protocol codecs and client libraries work correctly with production-grade servers, not just in-process test doubles.

## Key Abstractions

```mermaid
graph TD
    subgraph "Interop Test Clients (one package per protocol)"
        CORE_T["MQTT, STOMP, AMQP<br/>(interop-messaging-core)"]
        KAFKA_T["Kafka (interop-kafka)"]
        WAMP_T["WAMP (interop-wamp)"]
        SSH_T["SSH (interop-ssh — 4 CI cells)"]
        REST_T["All remaining protocols<br/>(interop-rest — local only)"]
    end

    subgraph "Reference Services"
        C1[("artemis + rabbitmq + mosquitto<br/>docker-compose.core.yml")]
        C2[("cp-kafka<br/>docker-compose.kafka.yml")]
        C3[("crossbar<br/>docker-compose.wamp.yml")]
        C4[("OpenSSH 8.9p1 :2222<br/>docker/sshd")]
        REST_S[("local servers via system properties<br/>(e.g. nginx :8080)")]
    end

    CORE_T --> C1
    KAFKA_T --> C2
    WAMP_T --> C3
    SSH_T --> C4
    REST_T -.-> REST_S
```

## Docker Compose Infrastructure

Reference services are split into **per-group compose files** — each file
contains exactly that group's services, so groups never share containers and
can run on the same host without port conflicts:

| Compose file | Group | Services |
|--------------|-------|----------|
| `docker-compose.core.yml` | `interop-messaging-core` | artemis (AMQP, 5675/8161), rabbitmq (STOMP/AMQP, 5672/61613/15672), mosquitto (MQTT, 1883) |
| `docker-compose.kafka.yml` | `interop-kafka` | kafka (KRaft, 9092) |
| `docker-compose.wamp.yml` | `interop-wamp` | crossbar (WAMP router, 8081) |
| `docker-compose.ssh.yml` | `interop-ssh` (cell 1 + local MINA↔OpenSSH) | OpenSSH sshd 8.9p1 (2222), built from `docker/sshd` |

The `interop-rest` group (nginx, redis, postgres, nats, xmpp, openldap,
smtp, ftp, telnet, dns, ...) has no compose file — its reference servers
are provisioned separately for local runs and addressed via system
properties (`interop.<name>.host`/`.port`, defaults in
`interop-tests/pom.xml` and the root `build.gradle.kts`). The full group
strategy, CI job mapping, and the SSH cell table live in
[ci-groups.md](ci-groups.md).

## Data Flow

1. **Docker Compose** starts the group's services (each compose file carries its own health checks)
2. **JUnit @BeforeAll** establishes TCP connections to target services
3. **Test methods** execute protocol operations using Lego Flow client libraries
4. **AssertJ assertions** verify responses against expected values
5. **@AfterAll** closes connections and cleans up test artifacts

### HTTP Test Flow (SocketChannel-based, `HttpNginxInteropTest` — local-only nginx reference)
```mermaid
sequenceDiagram
    participant T as HttpNginxInteropTest
    participant C as SocketChannel
    participant Codec as HttpProtocolCodec
    participant N as nginx:8080

    T->>C: Open InetSocketAddress(localhost:8080)
    T->>T: Build HttpRequest(GET /health)
    T->>Codec: serializeRequest(request)
    T->>C: Write ByteBuffer bytes
    C->>N: TCP send HTTP request
    N-->>C: TCP receive HTTP response
    C-->>T: Read response bytes (8192 buffer)
    T->>Codec: parseResponse(bytes)
    T->>T: Assert HttpResponse.status == OK
```

### Database Test Flow (PgClient-based, local-only postgres reference)
```mermaid
sequenceDiagram
    participant T as PostgresqlInteropTest
    participant C as PgClient
    participant P as postgresql:5432

    T->>C: PgClient.connect(host, port, db, user, pass)
    T->>C: client.query("CREATE TABLE ...")
    C-->>P: Frontend startup + simple query protocol
    P-->>C: Backend authentication + ready for query
    C-->>T: PgResult with rows/columns
    T->>T: Assert rowCount, column values
    T->>C: client.query("DROP TABLE ...")
```

## Thread Safety Model

- Tests run single-threaded within each test method (no concurrent access to clients)
- Docker services may have multiple test methods running concurrently via Maven parallel execution
- Each PostgreSQL test creates and drops its own table (no cross-test contamination)

## Configuration System

### Maven Properties (via failsafe plugin)
```xml
<systemPropertyVariables>
    <interop.nginx.host>${INTEROP_NGINX_HOST:localhost}</interop.nginx.host>
    <interop.mosquitto.host>${INTEROP_MOSQUITTO_HOST:localhost}</interop.mosquitto.host>
    ...
</systemPropertyVariables>
```

### Gradle Properties (via systemProperty in Test task)
```kotlin
tasks.withType<Test> {
    systemProperty("interop.nginx.host", findProperty("interop.nginx.host") ?: "localhost")
    ...
}
```

## Extension Points

### Adding New Protocol Interop Tests
1. Add a Docker service to the protocol's group compose file (`interop-tests/docker-compose.<group>.yml`) with a health check — or add a new group with its own compose file (D13)
2. Create new test class under `ssg/legoflow/interop/<protocol>/`
3. Include the protocol module as test dependency in both Maven and Gradle configs
4. Add system properties for configurable host/port
5. Document the test in interop-tests/README.md

### Configuring Docker Services
- Ports: Modify port mappings in the group's `docker-compose.<group>.yml`
- Credentials: Update environment variables (POSTGRES_USER, POSTGRES_PASSWORD)
- Health checks: Adjust interval/retries per service

## CI Integration

In GitHub Actions (`.github/workflows/ci.yml`, enabled by the `run-interop`
PR label):
- `interoperability-tests` — matrix over the `interop-messaging-core`,
  `interop-kafka`, and `interop-wamp` groups; each job starts ONLY its
  group's per-group compose file, health-checks it, and tears it down after
- `ssh-interop` — the four SSH cells (OpenSSH container for cell 1,
  in-process for cells 2-4)
- `interop-rest` has no CI job — local-only
- Details: [ci-groups.md](ci-groups.md)
