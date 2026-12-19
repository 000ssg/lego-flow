# Lego Flow Terminals — VT500

[![Java](https://img.shields.io/badge/Java-25+-orange.svg)](https://www.oracle.com/java/)
[![Maven](https://img.shields.io/badge/Maven-3.9+-blue.svg)](https://maven.apache.org/)
[![License](https://img.shields.io/badge/License-MIT-green.svg)]
[![Tests](https://img.shields.io/badge/Tests-44-brightgreen.svg)]()
[![Version](https://img.shields.io/badge/Version-0.1.0-blue.svg)]()

VT500 terminal emulator with advanced character set support.

## Features

- All VT400 features (inherited)
- DEC character set selection (SO/SI)
- G0/G1 character sets (ASCII, DEC Special, UK, French, German, etc.)
- User-defined character sets via DCS
- Alternate screen (DECSET 1049) — accepted but not implemented

## Compatibility

- **DEC VT500/VT510/VT520** — advanced workstation terminals
- DEC Special Character and Line Drawing Set
- International character sets (UK, French, French-Canadian, German, Scandinavian)

## Documentation

- [Architecture](doc/ARCHITECTURE.md) | [Requirements](doc/REQUIREMENTS.md) | [Compliance](doc/COMPLIANCE.md) | [Development Guide](AGENTS.md)
