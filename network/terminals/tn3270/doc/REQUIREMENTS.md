# TN3270 — Requirements

Append-only, commit-based requirements tracking. Newest entries first.

## Commit: `68309b55` — Added terminal emulators and telnet support (2026-08-19)

### Background

The terminals family needed mainframe terminal support for the two IBM
emulation protocols: TN3270 (IBM 3270 / RFC 1576) and TN5250 (IBM 5250 /
RFC 1662).

### Requirements

1. Implement the 3270 screen model per RFC 1576: field-structured cells,
   32-byte keyboard area, the standard grids (24×80, 24×132, 43×80,
   43×132, 52×80)
2. Implement 3270 field attributes: primary (normal, read-only, bold,
   underline, reverse, dark, flash, hole-punch) and secondary (intensity,
   italic, color backgrounds)
3. Implement the 3270 data stream parser: field length 1–3 bytes with
   bit-7 continuation, field attribute bytes, 5-bit character set
   mapping (0x80–0xBF)
4. Implement the 3270 keyboard map (PF1–PF12, PA1–PA3, cursor, edit,
   navigation, assist keys) over the 32-byte keyboard area
5. Implement control functions: PPI, RTS, TSS, ECD, UNDO, Flash Screen,
   RK, ATN
6. Conform to the `Terminal` interface (feed/render) so the module slots
   into the terminals family and `TerminalFactory`
7. Scope: change-detection packing, cell-by-cell addressing, and TN3270E
   (RFC 2355) features are gateway-layer or future work — documented in
   doc/COMPLIANCE.md with rationale

### Deliverables

- `TN3270Terminal`, `TN3270Screen`, `TN3270FieldAttr`,
  `TN3270KeyboardMap`, `TN3270DataStreamParser`
- Unit test suites for all five classes (121 tests)

## 2026-12-18: docs — volatile-content removal

- `AGENTS.md` — the "Total tests" line removed (the count lives in the `README.md` Tests badge).
