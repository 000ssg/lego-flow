
# Lego Flow RPC — Remote Procedure Call Modules

[![Java](https://img.shields.io/badge/Java-25+-orange.svg)](https://www.oracle.com/java/)
[![Maven](https://img.shields.io/badge/Maven-3.9+-blue.svg)](https://maven.apache.org/)
[![License](https://img.shields.io/badge/License-MIT-green.svg)]

Aggregator module for RPC and query protocol implementations in the Lego Flow framework.

## Sub-modules

| Module | Artifact | Description |
|--------|----------|-------------|
| [grpc](grpc/) | `lego-flow-grpc` | gRPC protocol (Google RPC) |
| [graphql](graphql/) | `lego-flow-graphql` | GraphQL query language |

## Demo Applications

Runnable demo applications live in the top-level [demos](../demos/) module
(each module's README carries the per-demo breakdown):

| Module | Demo applications (source) |
|--------|----------------------------|
| [grpc](grpc/) | [DemoGrpcAll](../demos/src/main/java/ssg/legoflow/rpc/grpc/demo/DemoGrpcAll.java) · [all demos](../demos/src/main/java/ssg/legoflow/rpc/grpc/demo/) |
| [graphql](graphql/) | [DemoGraphqlAll](../demos/src/main/java/ssg/legoflow/rpc/graphql/demo/DemoGraphqlAll.java) · [all demos](../demos/src/main/java/ssg/legoflow/rpc/graphql/demo/) |

## Build Commands

```bash
# Build all RPC modules
mvn test -pl rpc/grpc,rpc/graphql -am

# Gradle
./gradlew :rpc:grpc:test :rpc:graphql:test
```
