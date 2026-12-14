# web/web-services — Usage

> Tier model: [root doc/USAGE.md](../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../AGENTS.md)

**Branch status**: service-only — SOAP/REST service exposure on top of
the web/http core; the XML side is `XmlCodec`.

## Entry Points

| Class | Role |
|-------|------|
| `WebService` | One exposed service: descriptor, operations, endpoint binding |
| `WebServiceRegistry` | Registry of exposed services; WSDL generation input |
| `WebServiceDescriptor` | Operation/parameter metadata for introspection + WSDL |
| `EndpointInvoker` | Resolves an incoming request to an operation and invokes it |
| `WebServiceFilter` | Pre/post request interception (auth, logging) |
| `XmlCodec` / `ResponseMapper` | SOAP envelope (de)serialization, response mapping |
| `WebServiceContext` | Per-request context (transport metadata, headers) |

## Scenarios

### Expose a Java object as a service

Register a `WebService` with a `WebServiceDescriptor` describing its
operations; the `EndpointInvoker` maps inbound SOAP/REST requests to
method calls and the `XmlCodec` renders the envelope. A
`WebServiceFilter` chain adds auth/logging without touching the service.

### WSDL/introspection

The registry derives the service description from the descriptors — the
same metadata that drives invocation drives the generated description,
so a registered service is always introspectable.

## Demos

The `demos` web category runs service-exposure scenarios over the
web/http server; see the module README for the endpoint wiring.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
