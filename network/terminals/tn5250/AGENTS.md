# network / terminals / tn5250 — Module-Specific Notes

> **Project-wide conventions**: See [root AGENTS.md](../../../AGENTS.md).

## Module Purpose

IBM 5250 terminal emulator over TN5250 (RFC 1662). Like TN3270, 5250 is **field-oriented** (fields with length + attribute encoding) rather than cursor-addressable cells, but with a simpler single-byte attribute encoding (3 bits: emphasis, auto-skip, blank).

## Key Classes

- `TN5250Terminal` — implements `Terminal` (own parser; does NOT extend `AbstractTerminal`); `create()` / `create(TerminalConfig)` factories
- `TN5250Screen` — field-structured screen model (24×80 standard, 52×80 lettermode)
- `TN5250FieldAttr` — single attribute byte: emphasis (0x01), automatic skip (0x02), blank/protected (0x04)

## Package

Single flat package `ssg.legoflow.network.terminals.tn5250` — all three classes, no sub-packages.

## Testing

- Unit tests only, in-memory (no network — the TN5250 Telnet option / gateway layer is out of scope here)
- `TN5250TerminalTest`, `TN5250ScreenTest`, `TN5250FieldAttrTest`
- Total tests: 75
