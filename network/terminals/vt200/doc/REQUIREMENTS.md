# VT200 Terminal — Requirements

## Requirements

### VT200 Extensions
1. SGR 52 — video reverse on
2. SGR 55 — video reverse off
3. All VT100 features inherited

## Test Coverage
- Total tests: 6

### Cost Estimate
| Metric | Value |
|--------|-------|
| Background agents | 1 (terminal-framework agent) |
| Agent tokens | ~20K |
| Agent tool calls | ~15 |
| Agent wall time | ~10 min |
| Files created/modified | 5 |
| Lines added/removed | +120 / -0 |
| Tests added | 6 (total: 6) |

---

**Last Updated**: 2026-08-17

## 2026-12-18: docs — code-vs-doc verification sweep

- `AGENTS.md` / `README.md` / `doc/ARCHITECTURE.md` — all "function key support (PF1–PF3, PL1–PL6)" claims removed; `VT200Terminal` intercepts only the SGR 52/55 video-reverse sequences.
