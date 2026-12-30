
# iot — Module-Specific Notes

> **Project-wide conventions**: See [root AGENTS.md](../AGENTS.md) for
> requirements documentation, architecture practices, git commit rules,
> coding conventions, testing practices, JDK 25 features, and dual API design.
>
> This file only covers module-specific details not covered by the root guide.


## Module Overview

The `iot` module is a parent POM (packaging=pom) that groups all IoT protocol
sub-modules under a single build hierarchy.

## Module Structure

```
iot/                             <- parent POM (lego-flow-iot)
  upnp/                          <- UPnP/DLNA (SSDP, SOAP, GENA, media server/renderer, control point)
  coap/                          <- CoAP (RFC 7252, observe, blockwise transfer)
```

## Parent Chain

```
lego-flow (root)
  -> lego-flow-iot (iot/pom.xml)
      -> lego-flow-upnp (iot/upnp/pom.xml)
      -> lego-flow-coap (iot/coap/pom.xml)
```

## Build Commands

```bash
# Build all iot modules
mvn test -pl iot/upnp,iot/coap -am

# Build single module
mvn test -pl iot/upnp -am
```
