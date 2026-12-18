# Lego Flow Terminals — Base

[![Java](https://img.shields.io/badge/Java-25+-orange.svg)](https://www.oracle.com/java/)
[![Maven](https://img.shields.io/badge/Maven-3.9+-blue.svg)](https://maven.apache.org/)
[![License](https://img.shields.io/badge/License-MIT-green.svg)]
[![Tests](https://img.shields.io/badge/Tests-176-brightgreen.svg)]()
[![Version](https://img.shields.io/badge/Version-0.1.0-blue.svg)]()

Core terminal emulation abstractions: display model, screen buffer, cursor, text attributes, escape sequence parser, and the `Terminal` interface.

## Features

- `Terminal` interface — unified contract for all terminal emulators
- `AbstractTerminal` — base implementation with escape parsing, control chars, CSI handling, events
- `DisplayModel` — mutable display state: screen, cursor, attributes, scroll region, title
- `Screen` — 2D character buffer with scroll region, insert/delete line/char operations
- `Cursor` — position tracking with relative and absolute movement
- `TermAttr` — text attributes: SGR codes, 8-color, 256-color, true RGB color, bold, dim, italic, underline, blink, reverse, hidden, strikethrough
- `EscapeParser` — state machine for ESC, CSI, DCS, OSC sequences with subparameter (colon) support
- `CSIParams` — parameter list with sentinels, final byte, intermediates, subparameter-aware
- `TerminalConfig` — configuration: dimensions, scroll history, colors, title, wrap mode, origin mode
- `KeyTranslator` — convert raw key codes to terminal-specific escape sequences
- `TerminalFactory` — registry-based terminal type lookup
- `TerminalEventListener` — callback for display changes, cursor movement, title changes

## Quick Start

```java
// Create a terminal
TerminalConfig config = TerminalConfig.builder()
        .rows(24).cols(80).build();
Terminal terminal = TerminalFactory.create("vt100", config);

// Feed data
terminal.feed("\u001B[31mHello\u001B[0m\n".getBytes());

// Render output
List<String> lines = terminal.render();

// Listen for events
terminal.addEventListener(event -> {
    switch (event) {
        case TerminalEvent.CursorEvent c -> System.out.println("cursor: " + c.row() + "," + c.col());
        case TerminalEvent.LineEvent l -> System.out.println("line " + l.row() + " " + l.action());
        case TerminalEvent.ClearEvent c -> /* redraw */;
        default -> {}
    }
});
```

## Architecture

```
- Terminal (interface)
    - AbstractTerminal — escape parser, control chars, CSI, events
    - VT100Terminal — VT100 protocol + DEC private modes + SGR
        - VT200Terminal — video reverse (SGR 52/55)
            - VT400Terminal — 4-window, extended SGR
                - VT500Terminal — DEC charsets
        - ANSITerminal — ANSI X3.64 (no DEC private)
            - XTERMTerminal — 256/true color, mouse, bracketed paste
    - VT52Terminal — independent, ESC+letter commands
    - TerminalFactory — registry lookup by type string
    - TerminalConfig — immutable configuration
```

## Documentation

- [Architecture](doc/ARCHITECTURE.md) — design decisions, data flow, escape parser state machine
- [Requirements](doc/REQUIREMENTS.md) — technical requirements and commit history
- [Compliance](doc/COMPLIANCE.md) — protocol compliance matrix
- [Development Guide](AGENTS.md) — coding conventions for this module
