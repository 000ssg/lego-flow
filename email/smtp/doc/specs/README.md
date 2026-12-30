# SMTP — Reference Specifications (local copies)

Local copies of the specifications the implementation is verified against,
with source URLs. Per the project doc/specs convention, these are the
canonical reference texts for protocol-accuracy work in this module.

| File | Specification | Source |
|------|---------------|--------|
| [rfc5321.txt](rfc5321.txt) | RFC 5321 — Simple Mail Transfer Protocol (the core protocol: ESMTP dialogue, queueing, relaying, delivery reporting) | https://www.rfc-editor.org/rfc/rfc5321.txt |
| [rfc3207.txt](rfc3207.txt) | RFC 3207 — SMTP Service Extension for TLS (STARTTLS) | https://www.rfc-editor.org/rfc/rfc3207.txt |
| [rfc4954.txt](rfc4954.txt) | RFC 4954 — SMTP Service Extension for Authentication (AUTH command, EHLO advertisement) | https://www.rfc-editor.org/rfc/rfc4954.txt |
| [rfc3030.txt](rfc3030.txt) | RFC 3030 — SMTP Service Extensions for Transmission of Large and Binary MIME Messages | https://www.rfc-editor.org/rfc/rfc3030.txt |
| [rfc1870.txt](rfc1870.txt) | RFC 1870 — SMTP Service Extension for Message Size Declaration | https://www.rfc-editor.org/rfc/rfc1870.txt |
| [rfc6152.txt](rfc6152.txt) | RFC 6152 — SMTP Service Extension for 8-bit MIME Transport | https://www.rfc-editor.org/rfc/rfc6152.txt |
| [rfc2920.txt](rfc2920.txt) | RFC 2920 — SMTP Service Extension for Command Pipelining | https://www.rfc-editor.org/rfc/rfc2920.txt |
| [rfc3461.txt](rfc3461.txt) | RFC 3461 — Simple Mail Transfer Protocol (SMTP) Service Extension for Delivery Status Notifications (DSNs) | https://www.rfc-editor.org/rfc/rfc3461.txt |
| [rfc3464.txt](rfc3464.txt) | RFC 3464 — An Extensible Message Format for Delivery Status Notifications | https://www.rfc-editor.org/rfc/rfc3464.txt |
| [rfc3463.txt](rfc3463.txt) | RFC 3463 — Enhanced Mail System Status Codes | https://www.rfc-editor.org/rfc/rfc3463.txt |
| [rfc2034.txt](rfc2034.txt) | RFC 2034 — SMTP Service Extension for Returning Enhanced Error Codes (RESP-2034) | https://www.rfc-editor.org/rfc/rfc2034.txt |
| [rfc6531.txt](rfc6531.txt) | RFC 6531 — SMTP Extension for Internationalized Email (SMTPUTF8) | https://www.rfc-editor.org/rfc/rfc6531.txt |
| [rfc4616.txt](rfc4616.txt) | RFC 4616 — The PLAIN Simple Authentication and Security Layer (SASL) Mechanism | https://www.rfc-editor.org/rfc/rfc4616.txt |
| [rfc2195.txt](rfc2195.txt) | RFC 2195 — IMAP/POP AUTHorize Extension for Simple Challenge/Response (the CR/SCRAM basis for AUTH) | https://www.rfc-editor.org/rfc/rfc2195.txt |

The SMTP transaction grammar (RFC 5321 §3/§4: the greeting, EHLO
advertisement, MAIL FROM/RCPT TO/DATA sequence, and the reply-code
taxonomy) is pinned against the RFC texts in the module's dialogue tests.
