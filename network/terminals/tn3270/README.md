# Lego Flow Terminals — TN3270

[![Java](https://img.shields.io/badge/Java-25+-orange.svg)](https://www.oracle.com/java/)
[![Maven](https://img.shields.io/badge/Maven-3.9+-blue.svg)](https://maven.apache.org/)
[![License](https://img.shields.io/badge/License-MIT-green.svg)]
[![Tests](https://img.shields.io/badge/Tests-121-brightgreen.svg)]()
[![Version](https://img.shields.io/badge/Version-0.1.0-blue.svg)]()

IBM 3270 terminal emulator over the TN3270 protocol (RFC 1576).

## Features

- Field-structured screen model (not cursor-addressable cells): 24×80, 24×132, 43×80, 43×132, 52×80 grids
- 32-byte keyboard area for 3270 virtual key codes (PF1–PF12, PA1–PA3, cursor/edit/navigation/assist keys)
- Field attributes: primary (normal, read-only, bold, underline, reverse, dark, flash, hole-punch) + secondary (intensity, italic, color backgrounds)
- 3270 data stream parser: field-length encoding (1–3 bytes, bit-7 continuation), field attributes, 5-bit character set mapping
- Control functions: PPI, RTS, TSS, ECD, UNDO, Flash Screen, RK, ATN
- Implements the `Terminal` interface from `terminals-base` (feed/render contract shared with all terminal types)

## Quick Start

```java
Terminal terminal = TN3270Terminal.create();   // 24×80 standard
terminal.feed(dataStreamBytes);
List<String> lines = terminal.render();
```

## Compatibility

- **TN3270 / IBM 3270** — RFC 1576 (TN3270 Enhanced Session Protocol)
- Field-structured data, 5-bit character encoding, 32-byte keyboard area
- TN3270E (RFC 2355) extensions (alternate screens, color cells, programmable keys) are not implemented — see [Compliance](doc/COMPLIANCE.md)

This module contains no demo applications.

## Documentation

- [Architecture](doc/ARCHITECTURE.md) | [Requirements](doc/REQUIREMENTS.md) | [Compliance](doc/COMPLIANCE.md) | [Development Guide](AGENTS.md)
