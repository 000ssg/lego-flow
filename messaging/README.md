
# Lego Flow Messaging — Messaging Protocol Modules

[![Java](https://img.shields.io/badge/Java-25+-orange.svg)](https://www.oracle.com/java/)
[![Maven](https://img.shields.io/badge/Maven-3.9+-blue.svg)](https://maven.apache.org/)
[![License](https://img.shields.io/badge/License-MIT-green.svg)]

Aggregator module for messaging protocol implementations in the Lego Flow framework.

## Sub-modules

| Module | Artifact | Description |
|--------|----------|-------------|
| [kafka](kafka/) | `lego-flow-kafka` | Apache Kafka wire protocol |
| [amqp](amqp/) | `lego-flow-amqp` | AMQP 1.0 (ISO 19464) |
| [stomp](stomp/) | `lego-flow-stomp` | STOMP messaging |
| [nats](nats/) | `lego-flow-nats` | NATS cloud-native messaging |
| [mqtt](mqtt/) | `lego-flow-mqtt` | MQTT messaging |
| [xmpp](xmpp/) | `lego-flow-xmpp` | XMPP with IoT extensions |
| [wamp](wamp/) | `lego-flow-wamp` | WAMP — Web Application Messaging |

## Demo Applications

Runnable demo applications live in the top-level [demos](../demos/) module
(each module's README carries the per-demo breakdown):

| Module | Demo applications (source) |
|--------|----------------------------|
| [kafka](kafka/) | [DemoKafkaAll](../demos/src/main/java/ssg/legoflow/messaging/kafka/demo/DemoKafkaAll.java) · [all demos](../demos/src/main/java/ssg/legoflow/messaging/kafka/demo/) |
| [amqp](amqp/) | [DemoAmqpAll](../demos/src/main/java/ssg/legoflow/messaging/amqp/demo/DemoAmqpAll.java) · [all demos](../demos/src/main/java/ssg/legoflow/messaging/amqp/demo/) |
| [stomp](stomp/) | [DemoStompAll](../demos/src/main/java/ssg/legoflow/messaging/stomp/demo/DemoStompAll.java) · [all demos](../demos/src/main/java/ssg/legoflow/messaging/stomp/demo/) |
| [nats](nats/) | [DemoNatsAll](../demos/src/main/java/ssg/legoflow/messaging/nats/demo/DemoNatsAll.java) · [all demos](../demos/src/main/java/ssg/legoflow/messaging/nats/demo/) |
| [mqtt](mqtt/) | [DemoMqttAll](../demos/src/main/java/ssg/legoflow/messaging/mqtt/demo/DemoMqttAll.java) · [all demos](../demos/src/main/java/ssg/legoflow/messaging/mqtt/demo/) |
| [xmpp](xmpp/) | [DemoXmppAll](../demos/src/main/java/ssg/legoflow/xmpp/demo/DemoXmppAll.java) · [all demos](../demos/src/main/java/ssg/legoflow/xmpp/demo/) |
| [wamp](wamp/) | [DemoWampAll](../demos/src/main/java/ssg/legoflow/wamp/demo/base/DemoWampAll.java) · [all demos](../demos/src/main/java/ssg/legoflow/wamp/demo/) |

## Build Commands

```bash
# Build all messaging modules
mvn test -pl messaging/kafka,messaging/amqp,messaging/stomp,messaging/nats,messaging/mqtt,messaging/xmpp,messaging/wamp -am

# Gradle
./gradlew :messaging:kafka:test :messaging:amqp:test
```
