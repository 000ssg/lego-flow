# network / terminals / vt200 — Module-Specific Notes

> **Project-wide conventions**: See [root AGENTS.md](../../../AGENTS.md).

## Module Purpose

VT200 terminal emulator. Extends VT100 with video reverse (SGR 52/55).

## Key Class

- `VT200Terminal` — extends VT100Terminal, intercepts SGR 52/55

## Testing

- Test video reverse toggle
- Test inheritance of VT100 features

