# Lego Flow Terminals — TN5250

[![Java](https://img.shields.io/badge/Java-25+-orange.svg)](https://www.oracle.com/java/)
[![Maven](https://img.shields.io/badge/Maven-3.9+-blue.svg)](https://maven.apache.org/)
[![License](https://img.shields.io/badge/License-MIT-green.svg)]
[![Tests](https://img.shields.io/badge/Tests-75-brightgreen.svg)]()
[![Version](https://img.shields.io/badge/Version-0.1.0-blue.svg)]()

IBM 5250 terminal emulator over the TN5250 protocol (RFC 1662).

## Features

- Field-structured screen model: 24×80 (standard) and 52×80 (lettermode) grids
- 32-byte keyboard area for 5250 virtual key codes (PF, PA, cursor, edit, navigation keys)
- 5250 field attributes (single byte, 3 bits): emphasis, automatic skip, blank (protected)
- 5250 data stream: field length (1–2 bytes), field data, field attribute byte
- Implements the `Terminal` interface from `terminals-base` (feed/render contract shared with all terminal types)

## Quick Start

```java
Terminal terminal = TN5250Terminal.create();   // 24×80 standard
terminal.feed(dataStreamBytes);
List<String> lines = terminal.render();
```

## Compatibility

- **TN5250 / IBM 5250** — RFC 1662 (TN5250 Protocol), designed for IBM System/38 and later AS/400 (IBM i) systems
- 5250 escape sequences are a gateway concern (translated to structured field records before the emulator sees them); raw escape parsing is out of scope here
- Extended 5250 features (Unicode, alternate screens, 132-column modes, background colors) are not implemented — see [Compliance](doc/COMPLIANCE.md)

This module contains no demo applications.

## Documentation

- [Architecture](doc/ARCHITECTURE.md) | [Requirements](doc/REQUIREMENTS.md) | [Compliance](doc/COMPLIANCE.md) | [Development Guide](AGENTS.md)
