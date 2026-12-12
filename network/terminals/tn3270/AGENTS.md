# network / terminals / tn3270 — Module-Specific Notes

> **Project-wide conventions**: See [root AGENTS.md](../../../AGENTS.md).

## Module Purpose

IBM 3270 terminal emulator over TN3270 (RFC 1576). Unlike VT-style terminals, 3270 uses **field-structured data** (fields with length + attribute encoding) instead of cursor-addressable cells, a 32-byte keyboard area, and 5-bit character encoding in the data stream.

## Key Classes

- `TN3270Terminal` — implements `Terminal` (own parser; does NOT extend `AbstractTerminal`); `create()` / `create(TerminalConfig)` factories
- `TN3270Screen` — field-structured screen model (24×80, 24×132, 43×80, 43×132, 52×80)
- `TN3270FieldAttr` — primary (field type) + secondary (intensity/italic/background) attribute bytes
- `TN3270KeyboardMap` — 3270 virtual key ↔ data-stream byte mapping (PF/PA/cursor/edit/navigation/assist keys)
- `TN3270DataStreamParser` — parses the binary 3270 data stream (field length 1–3 bytes with bit-7 continuation, attribute bytes, 5-bit charset)

## Package

Single flat package `ssg.legoflow.network.terminals.tn3270` — all five classes, no sub-packages.

## Testing

- Unit tests only, in-memory (no network — the TN3270 Telnet option / gateway layer is out of scope here)
- `TN3270TerminalTest`, `TN3270ScreenTest`, `TN3270FieldAttrTest`, `TN3270KeyboardMapTest`, `TN3270DataStreamParserTest`
- Total tests: 121
