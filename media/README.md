
# Lego Flow Media — Media Protocol Modules

[![Java](https://img.shields.io/badge/Java-25+-orange.svg)](https://www.oracle.com/java/)
[![Maven](https://img.shields.io/badge/Maven-3.9+-blue.svg)](https://maven.apache.org/)
[![License](https://img.shields.io/badge/License-MIT-green.svg)]

Aggregator module for media and streaming protocol implementations in the Lego Flow framework.

## Sub-modules

| Module | Artifact | Description |
|--------|----------|-------------|
| [common](common/) | `lego-flow-media-common` | SDP parser (RFC 4566) |
| [rtsp](rtsp/) | `lego-flow-rtsp` | RTSP (RFC 7826) |
| [rtp](rtp/) | `lego-flow-rtp` | RTP (RFC 3550) |
| [sip](sip/) | `lego-flow-sip` | SIP (RFC 3261) |

## Demo Applications

Runnable demo applications live in the top-level [demos](../demos/) module
(each module's README carries the per-demo breakdown):

| Module | Demo applications (source) |
|--------|----------------------------|
| [common](common/) | [DemoSdpAll](../demos/src/main/java/ssg/legoflow/media/common/demo/DemoSdpAll.java) |
| [rtsp](rtsp/) | [DemoRtspAll](../demos/src/main/java/ssg/legoflow/media/rtsp/demo/DemoRtspAll.java) · [all demos](../demos/src/main/java/ssg/legoflow/media/rtsp/demo/) |
| [rtp](rtp/) | [DemoRtpAll](../demos/src/main/java/ssg/legoflow/media/rtp/demo/DemoRtpAll.java) |
| [sip](sip/) | [DemoSipAll](../demos/src/main/java/ssg/legoflow/media/sip/demo/DemoSipAll.java) |

## Build Commands

```bash
# Build all media modules
mvn test -pl media/common,media/rtsp,media/rtp,media/sip -am

# Gradle
./gradlew :lego-flow-media-common:test :lego-flow-rtsp:test
```
