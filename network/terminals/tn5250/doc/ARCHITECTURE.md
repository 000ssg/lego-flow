# TN5250 Module — Architecture

## Module Purpose

The `tn5250` module implements the IBM 5250 terminal protocol over TN5250 (RFC 1662) as a `Terminal` implementation in the lego-flow terminals family — the 5250 counterpart of the `tn3270` module. It is a **headless emulator core**: it consumes structured 5250 field data and produces rendered screen lines — no sockets, no Telnet option negotiation, no raw 5250 escape-sequence parsing (a gateway concern).

## Field-Structured Model

```mermaid
graph LR
    DS["5250 field data stream"] --> P["terminal data-stream parsing<br/>(field length 1-2 bytes + attributes)"]
    P --> F["fields: length + attribute + data"]
    F --> A["TN5250FieldAttr<br/>(1 byte, 3 bits)"]
    F --> S["TN5250Screen<br/>(field-structured cells)"]
    K["32-byte keyboard area"] --> S
    T["TN5250Terminal (implements Terminal)"] --> P
    T --> S
    S --> R["render(): List of lines"]
```

## Key Design Decisions

- **Own parser, no `AbstractTerminal`** — `TN5250Terminal` implements `Terminal` directly: 5250 field data is not VT escape-sequence structured.
- **Simpler attributes than 3270** — a single attribute byte with 3 bits (emphasis, automatic skip, blank/protected) versus 3270's two attribute bytes; unknown/reserved bits are ignored.
- **Screen sizes** — 24×80 (default) and 52×80 (lettermode), driven by `TerminalConfig`.
- **Gateway separation** — raw 5250 escape sequences are translated to structured field records by the TN5250 gateway before the emulator; change-detection tracking is likewise a gateway responsibility (see [Compliance](COMPLIANCE.md) limitations).

## Dependencies

- `lego-flow-terminals-base` — `Terminal` interface, `TerminalConfig`, screen/attribute primitives
- `slf4j-api` — logging
