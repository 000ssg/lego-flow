# TN5250 — Requirements

Append-only, commit-based requirements tracking. Newest entries first.

## Commit: `68309b55` — Added terminal emulators and telnet support (2026-08-19)

### Background

The terminals family needed mainframe terminal support for the two IBM
emulation protocols: TN3270 (IBM 3270 / RFC 1576) and TN5250 (IBM 5250 /
RFC 1662).

### Requirements

1. Implement the 5250 screen model per RFC 1662: field-structured cells,
   32-byte keyboard area, standard (24×80) and lettermode (52×80) grids
2. Implement 5250 field attributes: single attribute byte with the
   emphasis, automatic-skip, and blank (protected) bits; reserved bits
   ignored
3. Implement the 5250 data stream: field length (1–2 bytes), field data,
   field attribute byte
4. Implement the 5250 keyboard area (PF, PA, cursor, edit, navigation keys)
5. Conform to the `Terminal` interface (feed/render) so the module slots
   into the terminals family and `TerminalFactory`
6. Scope: raw 5250 escape-sequence parsing, background colors, change
   detection, Unicode, alternate screens, and 132-column modes are
   gateway-layer or future work — documented in doc/COMPLIANCE.md with
   rationale

### Deliverables

- `TN5250Terminal`, `TN5250Screen`, `TN5250FieldAttr`
- Unit test suites for all three classes (75 tests)

## 2026-12-18: docs — volatile-content removal

- `AGENTS.md` — the "Total tests" line removed (the count lives in the `README.md` Tests badge).
