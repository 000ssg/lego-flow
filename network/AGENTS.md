
# network — Module-Specific Notes

> **Project-wide conventions**: See [root AGENTS.md](../AGENTS.md) for requirements documentation, architecture practices, git commit rules, coding conventions, testing practices, JDK 25 features, and dual API design.
>
> This file only covers module-specific details not covered by the root guide.


## Module Overview

The `network` module is a parent POM (packaging=pom) that groups all network protocol sub-modules under a single build hierarchy.

## Module Structure

```
network/                         <- parent POM (lego-flow-network)
  common/                        <- BER/ASN.1 codec shared utilities
  dns/                           <- DNS protocol implementation
  ldap/                          <- LDAP v3 directory access
  snmp/                          <- SNMPv3 network management
  syslog/                        <- Syslog structured logging
  modbus/                        <- Modbus TCP industrial protocol
  ssh/                           <- SSH secure shell
  ftp/                           <- FTP file transfer
  cluster/                       <- Multi-node clustering (aggregator)
    core/                        <- Cluster membership, events, lifecycle
    discovery/                   <- DNS-SD/mDNS peer discovery
  terminals/                     <- Terminal emulators (aggregator)
    terminals-base/              <- Terminal SPI, TerminalConfig, TerminalFactory
    vt52/ vt100/ vt200/ vt400/ vt500/   <- VT-series emulators
    ansi/ xterm/                 <- ANSI / xterm emulators
    tn3270/ tn5250/              <- Mainframe terminal emulators
  telnet/                        <- Telnet protocol (aggregator)
    telnet-base/                 <- TelnetConnection, TelnetParser, commands, options
    telnet-negotiation/          <- OptionNegotiator + option handlers
    telnet-gateway/              <- TelnetGateway protocol ↔ terminal bridge (both transport branches)
```

## Parent Chain

```
lego-flow (root)
  -> lego-flow-network (network/pom.xml)
      -> lego-flow-network-common (network/common/pom.xml)
      -> lego-flow-dns (network/dns/pom.xml)
      -> lego-flow-ldap (network/ldap/pom.xml)
      -> lego-flow-snmp (network/snmp/pom.xml)
      -> lego-flow-syslog (network/syslog/pom.xml)
      -> lego-flow-modbus (network/modbus/pom.xml)
      -> lego-flow-ssh (network/ssh/pom.xml)
      -> lego-flow-ftp (network/ftp/pom.xml)
      -> lego-flow-cluster (network/cluster/pom.xml)
          -> lego-flow-cluster-core (network/cluster/core/pom.xml)
          -> lego-flow-cluster-discovery (network/cluster/discovery/pom.xml)
      -> lego-flow-terminals (network/terminals/pom.xml)
          -> lego-flow-terminals-base, lego-flow-vt52, lego-flow-vt100, lego-flow-vt200, lego-flow-vt400, lego-flow-vt500, lego-flow-ansi, lego-flow-xterm, lego-flow-tn3270, lego-flow-tn5250
      -> lego-flow-telnet (network/telnet/pom.xml)
          -> lego-flow-telnet-base, lego-flow-telnet-negotiation, lego-flow-telnet-gateway
```

## Test Counts

| Module | Test Files |
|--------|------------|
| common | 9 |
| dns | 53 |
| ldap | 23 |
| snmp | 27 |
| syslog | 19 |
| modbus | 15 |
| ssh | 99 |
| ftp | 30 |
| telnet-base | 5 |
| telnet-negotiation | 9 |
| telnet-gateway | 7 |
| terminals-base | 13 |
| terminals/vt52 | 1 |
| terminals/vt100 | 1 |
| terminals/vt200 | 1 |
| terminals/vt400 | 1 |
| terminals/vt500 | 1 |
| terminals/ansi | 1 |
| terminals/xterm | 2 |
| terminals/tn3270 | 5 |
| terminals/tn5250 | 3 |
| cluster/core | 13 |
| cluster/discovery | 12 |

## Build Commands

```bash
# Build all network modules
mvn test -pl network/common,network/dns,network/ldap,network/snmp,network/syslog,network/modbus,network/ssh,network/ftp,network/cluster -am

# Build single module
mvn test -pl network/dns -am
```
