# FTP — Reference Specifications (local copies)

Local copies of the specifications implemented/validated by this module,
with the source URLs.

| File | Spec | Source URL |
|------|------|------------|
| [rfc959.txt](rfc959.txt) | RFC 959 — File Transfer Protocol (FTP). The ietf.org copy includes the errata appendix, which is where **FEAT** (feature discovery) and **EPSV** live — cited by `FtpClient.features()`/`supports()` and the interop FEAT gate | <https://www.ietf.org/rfc/rfc959.txt> |
| [rfc3659.txt](rfc3659.txt) | RFC 3659 — FTP Extensions for File Listing (MLST/MLSD). §2 defines the capability-discovery contract (a client discovers optional-command support via FEAT — the basis for gating the MLSD interop exercise on the reference's advertised set) | <https://www.ietf.org/rfc/rfc3659.txt> |
| [rfc2389.txt](rfc2389.txt) | RFC 2389 — Feature Negotiation Mechanism for FTP (FEAT: the feature-discovery command) | <https://www.ietf.org/rfc/rfc2389.txt> |
| [rfc2428.txt](rfc2428.txt) | RFC 2428 — FTP Extensions for IPv6 and NAT (EPRT/EPSV: the extended passive/active address formats) | <https://www.ietf.org/rfc/rfc2428.txt> |
| [rfc4217.txt](rfc4217.txt) | RFC 4217 — Securing FTP with TLS (FTPS: the `AUTH TLS` / `PBSZ` / `PROT` commands of `FtpsHandler`) | <https://www.ietf.org/rfc/rfc4217.txt> |

Key sections used in this module's design decisions:

- **RFC 959 §3.1 / §4.2 (PASV)** — in passive mode the client connects to
  the server's data port; the spec fixes no order between that data
  connection and the transfer command. vsftpd 3.0.5 (the interop reference)
  requires the data connection FIRST (it withholds 150 until the client is
  connected — verified live), which is why `FtpClient.transferData` opens
  the passive data connection before sending the transfer command (see
  `doc/ARCHITECTURE.md`, client data-connection ordering).
- **RFC 3659 §2** — optional commands are discovered through FEAT; servers
  that do not implement MLST/MLSD simply do not advertise them (vsftpd
  3.0.5: EPRT/EPSV/MDTM/PASV/REST/SIZE/TVFS only).
