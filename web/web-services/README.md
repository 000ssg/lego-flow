
# Lego Flow Web Services — Web Service Components for HTTP

[![Java](https://img.shields.io/badge/Java-25+-orange.svg)](https://www.oracle.com/java/)
[![Maven](https://img.shields.io/badge/Build-Maven-blue.svg)]()
[![License](https://img.shields.io/badge/License-MIT-green.svg)]()
[![Tests](https://img.shields.io/badge/Tests-114-brightgreen.svg)]()

Web service components that plug into the HTTP module, providing endpoint routing, content negotiation, and request/response mapping with JSON and XML codecs.

## Features

- **Web Service Registry** — discover, register, and look up services by name or descriptor
- **Endpoint Routing** — map HTTP method + path patterns to endpoint invokers
- **Content Negotiation** — `ContentNegotiator` with q-factor parsing, specificity tiebreaking, and wildcard handling; selects best codec from Accept/Content-Type headers
- **JSON/XML Codecs** — pluggable serialization/deserialization for JSON and XML
- **Request/Response Mapping** — transform HTTP messages to/from domain objects
- **Filters** — chainable cross-cutting concerns (auth, logging, CORS, rate limiting)
- **Async Wrappers** — `AsyncWebService`, `AsyncWebServiceRegistry`, `AsyncEndpointInvoker` returning `CompletableFuture<T>` via virtual threads
- **Dual API** — sync + async, procedural + functional styles

## Quick Start

### Hello World Service

```java
public class HelloWorldService implements WebService {
    private final WebServiceDescriptor descriptor =
        new WebServiceDescriptor("/hello", Set.of(HttpMethod.GET));

    @Override
    public WebServiceDescriptor getDescriptor() { return descriptor; }

    @Override
    public HttpResponse handle(WebServiceContext ctx, HttpRequest request) {
        return HttpResponse.of(HttpStatus.OK, "Hello, World!");
    }
}

var registry = new WebServiceRegistry();
registry.register(new HelloWorldService());
registry.installRoutes(router);   // routes into an HttpRouter
```

### Todo API

```java
var descriptor = new WebServiceDescriptor("/todos",
    Set.of(HttpMethod.GET, HttpMethod.POST, HttpMethod.PUT, HttpMethod.DELETE));

var jsonCodec = new JsonCodec();
var responseMapper = new ResponseMapper();

// handle(ctx, request): switch on request.getMethod(), decode the body with
// jsonCodec.decode(request.getBodyAsString()), reply with
// responseMapper.json(HttpStatus.OK, jsonCodec.encodeList(items))
```

## Build

```bash
# Compile (includes dependencies: blocks, service, http)
mvn compile -pl web-services -am

# Run tests
mvn test -pl web-services
```

## Module Dependencies

```
blocks → service → http → web-services
```

## Documentation

- [Architecture](doc/ARCHITECTURE.md) | [Requirements](doc/REQUIREMENTS.md) | [Compliance](doc/COMPLIANCE.md)
- [Web Module README](../README.md) | [Root README](../../README.md) | [Root Architecture](../../doc/ARCHITECTURE.md)
