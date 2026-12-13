# coap — Usage

> Tier model: [root doc/USAGE.md](../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../AGENTS.md)

**Branch status**: service = module default (WIP D-30); the socket
branch is kept as the measured high-rate alternative for datagram
flooding workloads.

## Entry Points

| Class | Role |
|-------|------|
| `CoapClient` | `new CoapClient(host[, port])`; `get/post/put/delete`, `observe(uri, handler)`; reliability (confirmable + retransmit) built in |
| `CoapServer` | `new CoapServer([CoapServerConfig])` + `start()`; per-uri resource handlers |
| `CoapMessage` / `CoapCode` / `CoapOption` / `CoapOptionRegistry` | RFC 7252 message model + option registry |
| `BlockTransfer` / `BlockOption` | RFC 9146 block-wise transfer (S/SZ/X/Z) |
| `ObserveRegistry` / `CoapObserveHandler` | RFC 7641 observe relations (server registry, client callback) |
| `CoapDiscovery` / `LinkFormatParser` | RFC 6690 link format for `.well-known/core` |
| Service layer | `CoapClientService`/`CoapServerService` + channel handlers |

## Scenarios

### REST exchange

```java
var server = new CoapServer();
server.start();
var client = new CoapClient("127.0.0.1", port);
CoapResponse response = client.get("/resource");
client.post("/resource", payload, contentFormat);
```

### Observe a resource

`client.observe(uri, handler)` opens an RFC 7641 observe relation —
the handler receives each notified representation, and the server's
`ObserveRegistry` tracks the relation until the client cancels.

## Demos

In the `demos` module (`ssg.legoflow.coap.demo`): `SimpleServerDemo`,
`CoapRestDemo`, `ObserveDemo`, `BlockTransferDemo`,
`CoapReliabilityDemo`, `DiscoveryDemo`, `IoTGatewayDemo`, `DemoCoapAll`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
