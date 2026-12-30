# Interop-Tests Module — Architecture

## Module Purpose

The **interop-tests** module validates Lego Flow protocol implementations against real reference server implementations. It provides confidence that the protocol codecs and client libraries work correctly with production-grade servers, not just in-process test doubles.

## Key Abstractions

```mermaid
graph TD
    subgraph "Interop Tests (one package per protocol)"
        WEB_T["HTTP/1.1+proxy+auth+h2c (interop-web)<br/>HTTP/3+QUIC (interop-http3)"]
        MSG_T["MQTT, STOMP, AMQP (interop-messaging-core)<br/>Kafka, WAMP, NATS, XMPP"]
        DATA_T["Redis, PostgreSQL, MySQL (interop-database)<br/>GraphQL (interop-rpc), gRPC (interop-grpc)"]
        OPS_T["SMTP, IMAP (interop-email)<br/>LDAP (interop-directory)<br/>FTP, Telnet (interop-filetransfer)<br/>Modbus (interop-iot)"]
        INFRA_T["Syslog, CoAP, RTSP, RTP, SIP,<br/>SNMP, DNS (interop-infra)"]
        IOT_T["UPnP (interop-upnp — host-net netns)"]
        SSH_T["SSH (interop-ssh — 4 CI cells)"]
    end

    subgraph "Reference Services (one compose file per group)"
        W1[("nginx + caddy<br/>docker-compose.web.yml")]
        W2[("aioquic + caddy-h3<br/>docker-compose.http3.yml")]
        M1[("artemis + rabbitmq + mosquitto<br/>docker-compose.core.yml")]
        M2[("kafka · crossbar · nats+prosody<br/>-kafka/-wamp/-messaging.yml")]
        D1[("redis + postgres + mysql<br/>docker-compose.database.yml")]
        D2[("graphql (yoga+graphql-ws)<br/>docker-compose.rpc.yml")]
        D3[("grpcio 1.62.1<br/>docker-compose.grpc.yml")]
        O1[("mailpit + dovecot · openldap<br/>vsftpd + telnetd · pymodbus<br/>-email/-directory/-filetransfer/-iot.yml")]
        I1[("rsyslog, californium, mediamtx+ffmpeg,<br/>ffmpeg-rtp, asterisk, net-snmp, bind9<br/>docker-compose.infra.yml")]
        U1[("miniupnpd + upnpclient<br/>docker-compose.upnp.yml")]
        S1[("OpenSSH 8.9p1 :2222<br/>docker-compose.ssh.yml")]
    end

    WEB_T --> W1
    WEB_T --> W2
    MSG_T --> M1
    MSG_T --> M2
    DATA_T --> D1
    DATA_T --> D2
    DATA_T --> D3
    OPS_T --> O1
    INFRA_T --> I1
    IOT_T --> U1
    SSH_T --> S1
```

## Docker Compose Infrastructure

Reference services are split into **per-group compose files** — each file
contains exactly that group's services, so groups never share containers and
can run on the same host without port conflicts:

The canonical group → compose-file → services table (16 files) is in
[ci-groups.md, "Service isolation"](ci-groups.md#service-isolation) —
kept current by the docs sync rule in `AGENTS.md`; this document does
not carry a second copy.

Local-only verification tests without a CI group (the assumption-gated
SSH cells `SshOpenSShInteropTest`/`SshAesGcmInteropTest`, the terminal
emulator suites, the legacy in-memory gRPC class) carry
`@Tag("interop-local-only")` and are addressed via system properties
(`interop.<name>.host`/`.port`, defaults in `interop-tests/pom.xml` and
the root `build.gradle.kts`). The full group strategy, CI job mapping,
and the SSH cell table live in [ci-groups.md](ci-groups.md).

## Data Flow

1. **Docker Compose** starts the group's services (each compose file carries its own health checks)
2. **JUnit @BeforeAll** establishes TCP connections to target services
3. **Test methods** execute protocol operations using Lego Flow client libraries
4. **AssertJ assertions** verify responses against expected values
5. **@AfterAll** closes connections and cleans up test artifacts

### HTTP Test Flow (SocketChannel-based, `HttpNginxInteropTest` — nginx, `interop-web` group)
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

### Database Test Flow (PgClient-based, postgres — `interop-database` group)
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
5. Update `doc/ci-groups.md` AND `doc/COMPATIBILITY.md` in the same commit (docs sync rule, `AGENTS.md`), and the README's service list if a new group was added

### Configuring Docker Services
- Ports: Modify port mappings in the group's `docker-compose.<group>.yml`
- Credentials: Update environment variables (POSTGRES_USER, POSTGRES_PASSWORD)
- Health checks: Adjust interval/retries per service

## CI Integration

In GitHub Actions (`.github/workflows/ci.yml`, enabled by the `run-interop`
PR label):
- `interoperability-tests` — one job per group for every group EXCEPT
  `interop-ssh` (15 groups: messaging-core, kafka, wamp, web, http3,
  database, email, directory, filetransfer, messaging, iot, rpc, grpc,
  upnp, infra); each job starts ONLY its group's compose file, runs the
  gate (healthy AND, where declared, the published leg probed from the
  host), and tears the containers down after
- `ssh-interop` — the four SSH cells (OpenSSH container for cell 1,
  in-process for cells 2-4)
- Details: [ci-groups.md](ci-groups.md)
