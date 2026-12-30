
# Lego Flow IoT — Internet of Things Protocol Modules

[![Java](https://img.shields.io/badge/Java-25+-orange.svg)](https://www.oracle.com/java/)
[![Maven](https://img.shields.io/badge/Maven-3.9+-blue.svg)](https://maven.apache.org/)
[![License](https://img.shields.io/badge/License-MIT-green.svg)]

Aggregator module for IoT protocol implementations in the Lego Flow framework.

## Sub-modules

| Module | Artifact | Description |
|--------|----------|-------------|
| [upnp](upnp/) | `lego-flow-upnp` | UPnP/DLNA: SSDP discovery, SOAP control, GENA eventing, media server/renderer, control point |
| [coap](coap/) | `lego-flow-coap` | CoAP (RFC 7252): constrained REST, observe (RFC 7641), blockwise transfer (RFC 7959) |

## Demo Applications

Runnable demo applications live in the top-level [demos](../demos/) module
(each module's README carries the per-demo breakdown):

| Module | Demo applications (source) |
|--------|----------------------------|
| [upnp](upnp/) | [SimpleMediaServerDemo](../demos/src/main/java/ssg/legoflow/upnp/demo/SimpleMediaServerDemo.java) · [MediaControllerDemo](../demos/src/main/java/ssg/legoflow/upnp/demo/MediaControllerDemo.java) · [all demos](../demos/src/main/java/ssg/legoflow/upnp/demo/) |
| [coap](coap/) | [DemoCoapAll](../demos/src/main/java/ssg/legoflow/coap/demo/DemoCoapAll.java) · [all demos](../demos/src/main/java/ssg/legoflow/coap/demo/) |

## Build Commands

```bash
# Build all iot modules
mvn test -pl iot/upnp,iot/coap -am

# Gradle
./gradlew :lego-flow-upnp:test :lego-flow-coap:test
```
