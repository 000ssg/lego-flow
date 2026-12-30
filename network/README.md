
# Lego Flow Network — Network Protocol Modules

[![Java](https://img.shields.io/badge/Java-25+-orange.svg)](https://www.oracle.com/java/)
[![Maven](https://img.shields.io/badge/Maven-3.9+-blue.svg)](https://maven.apache.org/)
[![License](https://img.shields.io/badge/License-MIT-green.svg)]

Aggregator module for network protocol implementations in the Lego Flow framework.

## Sub-modules

| Module | Artifact | Description |
|--------|----------|-------------|
| [common](common/) | `lego-flow-network-common` | BER/ASN.1 codec utilities |
| [dns](dns/) | `lego-flow-dns` | DNS protocol (RFC 1034/1035) |
| [ldap](ldap/) | `lego-flow-ldap` | LDAP v3 (RFC 4511) |
| [snmp](snmp/) | `lego-flow-snmp` | SNMPv3 (RFC 3411-3418) |
| [syslog](syslog/) | `lego-flow-syslog` | Syslog (RFC 5424) |
| [modbus](modbus/) | `lego-flow-modbus` | Modbus TCP |
| [ssh](ssh/) | `lego-flow-ssh` | SSH (RFC 4251-4256) |
| [ftp](ftp/) | `lego-flow-ftp` | FTP (RFC 959) |
| [cluster](cluster/) | `lego-flow-cluster` | Multi-node clustering (aggregator: `core` membership/events/hashing, `discovery` DNS-SD/mDNS) |
| [terminals](terminals/) | `lego-flow-terminals` | Terminal emulators (aggregator: `terminals-base` SPI + VT52, VT100, VT200, VT400, VT500, ANSI, XTERM, TN3270, TN5250) |
| [telnet](telnet/) | `lego-flow-telnet` | Telnet (RFC 854) (aggregator: `telnet-base`, `telnet-negotiation`, `telnet-gateway`) |

## Demo Applications

Runnable demo applications live in the top-level [demos](../demos/) module
(each module's README carries the per-demo breakdown):

| Module | Demo applications (source) |
|--------|----------------------------|
| [common](common/) | [DemoNetworkCommonAll](../demos/src/main/java/ssg/legoflow/network/common/demo/DemoNetworkCommonAll.java) |
| [dns](dns/) | [DemoDnsAll](../demos/src/main/java/ssg/legoflow/network/dns/demo/DemoDnsAll.java) · [all demos](../demos/src/main/java/ssg/legoflow/network/dns/demo/) |
| [ldap](ldap/) | [DemoLdapAll](../demos/src/main/java/ssg/legoflow/network/ldap/demo/DemoLdapAll.java) |
| [snmp](snmp/) | [DemoSnmpAll](../demos/src/main/java/ssg/legoflow/network/snmp/demo/DemoSnmpAll.java) |
| [syslog](syslog/) | [DemoSyslogAll](../demos/src/main/java/ssg/legoflow/network/syslog/demo/DemoSyslogAll.java) |
| [modbus](modbus/) | [DemoModbusAll](../demos/src/main/java/ssg/legoflow/network/modbus/demo/DemoModbusAll.java) |
| [ssh](ssh/) | [DemoSshAll](../demos/src/main/java/ssg/legoflow/ssh/demo/DemoSshAll.java) · [all demos](../demos/src/main/java/ssg/legoflow/ssh/demo/) |
| [ftp](ftp/) | [DemoFtpAll](../demos/src/main/java/ssg/legoflow/ftp/demo/DemoFtpAll.java) · [all demos](../demos/src/main/java/ssg/legoflow/ftp/demo/) |
| [terminals](terminals/) | [TerminalDemo](../demos/src/main/java/ssg/legoflow/network/terminals/base/demo/TerminalDemo.java) · [all emulator demos](../demos/src/main/java/ssg/legoflow/network/terminals/) |
| [telnet](telnet/) | [TelnetDemo](../demos/src/main/java/ssg/legoflow/network/telnet/base/demo/TelnetDemo.java) · [NegotiationDemo](../demos/src/main/java/ssg/legoflow/network/telnet/negotiation/demo/NegotiationDemo.java) · [GatewayDemo](../demos/src/main/java/ssg/legoflow/network/telnet/gateway/demo/GatewayDemo.java) |

## Build Commands

```bash
# Build all network modules
mvn test -pl network/common,network/dns,network/ldap,network/snmp,network/syslog,network/modbus,network/ssh,network/ftp,network/cluster,network/terminals,network/telnet -am

# Gradle
./gradlew :lego-flow-dns:test :lego-flow-ssh:test
```
