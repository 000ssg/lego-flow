
# Lego Flow Web — Web Protocol Modules

[![Java](https://img.shields.io/badge/Java-25+-orange.svg)](https://www.oracle.com/java/)
[![Maven](https://img.shields.io/badge/Maven-3.9+-blue.svg)](https://maven.apache.org/)
[![License](https://img.shields.io/badge/License-MIT-green.svg)]

Aggregator module for HTTP/HTTPS and web service implementations in the Lego Flow framework.

## Sub-modules

| Module | Artifact | Description |
|--------|----------|-------------|
| [http](http/) | `lego-flow-http` | HTTP/HTTPS protocol |
| [http2](http2/) | `lego-flow-http2` | HTTP/2 protocol |
| [http3](http3/) | `lego-flow-http3` | HTTP/3 (QUIC) protocol |
| [web-services](web-services/) | `lego-flow-web-services` | Web service components |
| [http-proxy](http-proxy/) | `lego-flow-http-proxy` | Forward/reverse HTTP proxy |

## Demo Applications

Runnable demo applications live in the top-level [demos](../demos/) module
(each module's README carries the per-demo breakdown):

| Module | Demo applications (source) |
|--------|----------------------------|
| [http](http/) | [DemoHttpAll](../demos/src/main/java/ssg/legoflow/http/demo/DemoHttpAll.java) · [all demos](../demos/src/main/java/ssg/legoflow/http/demo/) |
| [http2](http2/) | [DemoHttp2All](../demos/src/main/java/ssg/legoflow/http2/demo/DemoHttp2All.java) · [all demos](../demos/src/main/java/ssg/legoflow/http2/demo/) |
| [http3](http3/) | [DemoHttp3All](../demos/src/main/java/ssg/legoflow/http3/demo/DemoHttp3All.java) · [all demos](../demos/src/main/java/ssg/legoflow/http3/demo/) |
| [web-services](web-services/) | [DemoWebServicesAll](../demos/src/main/java/ssg/legoflow/ws/demo/DemoWebServicesAll.java) · [all demos](../demos/src/main/java/ssg/legoflow/ws/demo/) |
| [http-proxy](http-proxy/) | [DemoHttpProxyAll](../demos/src/main/java/ssg/legoflow/http/proxy/demo/DemoHttpProxyAll.java) · [all demos](../demos/src/main/java/ssg/legoflow/http/proxy/demo/) |

## Build Commands

```bash
# Build all web modules
mvn test -pl web/http,web/http2,web/http3,web/web-services,web/http-proxy -am

# Gradle
./gradlew :web:http:test :web:http2:test
```
