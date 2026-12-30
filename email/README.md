
# Lego Flow Email — Email Protocol Modules

[![Java](https://img.shields.io/badge/Java-25+-orange.svg)](https://www.oracle.com/java/)
[![Maven](https://img.shields.io/badge/Maven-3.9+-blue.svg)](https://maven.apache.org/)
[![License](https://img.shields.io/badge/License-MIT-green.svg)]

Aggregator module for email protocol implementations in the Lego Flow framework.

## Sub-modules

| Module | Artifact | Description |
|--------|----------|-------------|
| [common](common/) | `lego-flow-email-common` | MIME parsing (RFC 2045-2049) |
| [smtp](smtp/) | `lego-flow-smtp` | SMTP protocol (RFC 5321) |
| [imap](imap/) | `lego-flow-imap` | IMAP4rev2 (RFC 9051) |

## Demo Applications

Runnable demo applications live in the top-level [demos](../demos/) module
(each module's README carries the per-demo breakdown):

| Module | Demo applications (source) |
|--------|----------------------------|
| [common](common/) | [DemoEmailCommonAll](../demos/src/main/java/ssg/legoflow/email/common/demo/DemoEmailCommonAll.java) |
| [smtp](smtp/) | [DemoSmtpAll](../demos/src/main/java/ssg/legoflow/email/smtp/demo/DemoSmtpAll.java) · [all demos](../demos/src/main/java/ssg/legoflow/email/smtp/demo/) |
| [imap](imap/) | [DemoImapAll](../demos/src/main/java/ssg/legoflow/email/imap/demo/DemoImapAll.java) |

## Build Commands

```bash
# Build all email modules
mvn test -pl email/common,email/smtp,email/imap -am

# Gradle
./gradlew :email:common:test :email:smtp:test :email:imap:test
```
