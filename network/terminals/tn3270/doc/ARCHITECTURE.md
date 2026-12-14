# TN3270 Module — Architecture

## Module Purpose

The `tn3270` module implements the IBM 3270 terminal protocol over TN3270 (RFC 1576) as a `Terminal` implementation in the lego-flow terminals family. It is a **headless emulator core**: it consumes 3270 data stream bytes and produces rendered screen lines — no sockets, no Telnet option negotiation (the TN3270 Telnet option / gateway layer is a separate concern).

## Field-Structured Model

Unlike VT-style terminals (cursor-addressable cells), the 3270 screen is **field-structured**: the host sends records of fields, each with a length encoding and attribute bytes.

```mermaid
graph LR
    DS["3270 data stream bytes"] --> P["TN3270DataStreamParser"]
    P -->|field length 1-3 bytes<br/>(bit-7 continuation)| F["fields: length + attributes + data"]
    F --> A["TN3270FieldAttr<br/>(primary + secondary)"]
    F --> S["TN3270Screen<br/>(field-structured cells)"]
    K["32-byte keyboard area"] --> KM["TN3270KeyboardMap<br/>(virtual key <-> byte)"]
    T["TN3270Terminal (implements Terminal)"] --> P
    T --> S
    S --> R["render(): List of lines"]
```

## Key Design Decisions

- **Own parser, no `AbstractTerminal`** — `TN3270Terminal` implements `Terminal` directly: the 3270 data stream (field-length/attribute records, 5-bit charset) has no VT-escape-sequence structure, so the shared VT parser would not apply.
- **Screen sizes** — 24×80 (default), 24×132, 43×80, 43×132, 52×80 (lettermode), driven by `TerminalConfig`.
- **Raw character mode** — change-detection (CD) marker packing is a gateway-layer responsibility, not the emulator's (see [Compliance](COMPLIANCE.md) limitations).
- **Defensive parsing** — malformed data stream lengths/reserved control bytes are truncated or ignored rather than throwing, matching reference implementations (x3270, Open 3270).

## Dependencies

- `lego-flow-terminals-base` — `Terminal` interface, `TerminalConfig`, screen/attribute primitives
- `slf4j-api` — logging
