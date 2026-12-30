
# Lego Flow Database — Database Protocol Modules

[![Java](https://img.shields.io/badge/Java-25+-orange.svg)](https://www.oracle.com/java/)
[![Maven](https://img.shields.io/badge/Maven-3.9+-blue.svg)](https://maven.apache.org/)
[![License](https://img.shields.io/badge/License-MIT-green.svg)]

Aggregator module for database protocol implementations in the Lego Flow framework.

## Sub-modules

| Module | Artifact | Description |
|--------|----------|-------------|
| [redis](redis/) | `lego-flow-redis` | Redis protocol client/codec |
| [postgresql](postgresql/) | `lego-flow-postgresql` | PostgreSQL v3 wire protocol |
| [mysql](mysql/) | `lego-flow-mysql` | MySQL client/server wire protocol |

## Demo Applications

Runnable demo applications live in the top-level [demos](../demos/) module
(each module's README carries the per-demo breakdown):

| Module | Demo applications (source) |
|--------|----------------------------|
| [redis](redis/) | [DemoRedisAll](../demos/src/main/java/ssg/legoflow/database/redis/demo/DemoRedisAll.java) · [all demos](../demos/src/main/java/ssg/legoflow/database/redis/demo/) |
| [postgresql](postgresql/) | [DemoPostgreSqlAll](../demos/src/main/java/ssg/legoflow/database/postgresql/demo/DemoPostgreSqlAll.java) |
| [mysql](mysql/) | [DemoMysqlAll](../demos/src/main/java/ssg/legoflow/database/mysql/demo/DemoMysqlAll.java) |

## Build Commands

```bash
# Build all database modules
mvn test -pl database/redis,database/postgresql,database/mysql -am

# Gradle
./gradlew :database:redis:test :database:postgresql:test :database:mysql:test
```
