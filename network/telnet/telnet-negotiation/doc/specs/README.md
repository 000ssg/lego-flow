# Telnet (option negotiation) — Reference Specifications (local copies)

Local copies of the specifications the implementation is verified against,
with source URLs. Per the project doc/specs convention, these are the
canonical reference texts for protocol-accuracy work in this module.

| File | Specification | Source |
|------|---------------|--------|
| [rfc855.txt](rfc855.txt) | RFC 855 — TELNET OPTION SPECIFICATIONS (option number assignments) | https://www.rfc-editor.org/rfc/rfc855.txt |
| [rfc856.txt](rfc856.txt) | RFC 856 — TELNET BINARY TRANSMISSION (option 0) | https://www.rfc-editor.org/rfc/rfc856.txt |
| [rfc857.txt](rfc857.txt) | RFC 857 — TELNET ECHO OPTION (option 1) | https://www.rfc-editor.org/rfc/rfc857.txt |
| [rfc858.txt](rfc858.txt) | RFC 858 — TELNET SUPPRESS GO AHEAD OPTION (option 3) | https://www.rfc-editor.org/rfc/rfc858.txt |
| [rfc859.txt](rfc859.txt) | RFC 859 — TELNET STATUS OPTION (option 6) | https://www.rfc-editor.org/rfc/rfc859.txt |
| [rfc860.txt](rfc860.txt) | RFC 860 — TELNET TIMING MARK OPTION (option 6) | https://www.rfc-editor.org/rfc/rfc860.txt |
| [rfc1073.txt](rfc1073.txt) | RFC 1073 — Telnet Window Size Option (NAWS, option 31) | https://www.rfc-editor.org/rfc/rfc1073.txt |
| [rfc1079.txt](rfc1079.txt) | RFC 1079 — Telnet Terminal Speed Option (option 32) | https://www.rfc-editor.org/rfc/rfc1079.txt |
| [rfc1091.txt](rfc1091.txt) | RFC 1091 — Telnet Terminal-Type Option (TTYPE, option 24) | https://www.rfc-editor.org/rfc/rfc1091.txt |
| [rfc1143.txt](rfc1143.txt) | RFC 1143 — The Q Method of Implementing TELNET Option Negotiation (option 3, the Q-method sequencing) | https://www.rfc-editor.org/rfc/rfc1143.txt |
| [rfc1408.txt](rfc1408.txt) | RFC 1408 — Telnet Environment Option (NEW-ENVIRONMENT, option 39) | https://www.rfc-editor.org/rfc/rfc1408.txt |

The per-option subnegotiation payloads (the SB/SE sub-blocks of RFC 854 —
NAWS's 4-byte terminal-size sub-block, TTYPE's IS/SEND subcommands,
NEW-ENVIRONMENT's variable list) are pinned against these texts in the
module's option codec tests.
