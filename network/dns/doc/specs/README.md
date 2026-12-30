# DNS — Reference Specifications (local copies)

Local copies of the specifications the implementation is verified against, with
source URLs. Per the project doc/specs convention, these are the canonical
reference texts for protocol-accuracy work in this module — an implementation
claim is verified against (a) the spec text here, (b) the reference
implementation (ISC bind9 9.20, the nameserver the production deployments this
interop validates against), and (c) live exchanges.

| File | Specification | Source |
|------|---------------|--------|
| [rfc1034.txt](rfc1034.txt) | RFC 1034 — Domain Names: Concepts and Facilities (name space) | https://www.rfc-editor.org/rfc/rfc1034.txt |
| [rfc1035.txt](rfc1035.txt) | RFC 1035 — Domain Names: Implementation and Specification (wire format, §4.1.1 header, §4.2.2 TCP framing, §4.3 response semantics, §5 transactions) | https://www.rfc-editor.org/rfc/rfc1035.txt |
| [rfc2181.txt](rfc2181.txt) | RFC 2181 — Clarifications to the DNS Specification (CNAME chasing, alias rules) | https://www.rfc-editor.org/rfc/rfc2181.txt |
| [rfc2782.txt](rfc2782.txt) | RFC 2782 — DNS SRV RRs (service location) | https://www.rfc-editor.org/rfc/rfc2782.txt |
| [rfc3403.txt](rfc3403.txt) | RFC 3403 — The DNS NAPTR Record (URI rewriting) | https://www.rfc-editor.org/rfc/rfc3403.txt |
| [rfc3596.txt](rfc3596.txt) | RFC 3596 — DNS IPv6 Address (AAAA) Records | https://www.rfc-editor.org/rfc/rfc3596.txt |
| [rfc4033.txt](rfc4033.txt) | RFC 4033 — DNS Security Introduction and Concepts | https://www.rfc-editor.org/rfc/rfc4033.txt |
| [rfc4034.txt](rfc4034.txt) | RFC 4034 — Resource Records for DNSSEC (DNSKEY, RRSIG wire formats) | https://www.rfc-editor.org/rfc/rfc4034.txt |
| [rfc4035.txt](rfc4035.txt) | RFC 4035 — The DNS Security Extensions (RRSIG verification, §6.2 canonical form) | https://www.rfc-editor.org/rfc/rfc4035.txt |
| [rfc5155.txt](rfc5155.txt) | RFC 5155 — NSEC3 (hashed-owner next-hash, type bit maps) | https://www.rfc-editor.org/rfc/rfc5155.txt |
| [rfc6698.txt](rfc6698.txt) | RFC 6698 — CAA Resource Record | https://www.rfc-editor.org/rfc/rfc6698.txt |
| [rfc6891.txt](rfc6891.txt) | RFC 6891 — EDNS0 (OPT pseudo-record, UDP payload size) | https://www.rfc-editor.org/rfc/rfc6891.txt |
| [rfc7858.txt](rfc7858.txt) | RFC 7858 — DNS over TLS | https://www.rfc-editor.org/rfc/rfc7858.txt |
| [rfc8484.txt](rfc8484.txt) | RFC 8484 — DNS over HTTPS | https://www.rfc-editor.org/rfc/rfc8484.txt |

## Key verified wire facts (frozen with the interop effort)

- **Header** (RFC 1035 §4.1.1): 12 bytes — ID(2), flags(2), QD/AN/NS/AR counts(2 each);
  TC is bit 0x0200 of the flags word.
- **Truncation contract** (RFC 1035 §4.2.2 / §4.3.2): a server whose UDP response
  exceeds 512 octets (without EDNS0) truncates the datagram and sets TC. bind9 cuts
  the datagram MID-RECORD — the tail is undecodable as a whole message, but the
  intact 12-byte header carries TC. A client MUST recover TC from the header and
  retry over TCP; the full `DnsCodec.decode` is NOT the detection path
  (verified live against bind9 9.20, `DnsInteropTest.testTruncatedUdpResponseFallsBackToTcp`).
- **TCP framing** (RFC 1035 §4.2.2): 2-byte big-endian length prefix, one
  request/response per connection; the server closes after the response (a clean
  EOF, not an error).
- **CNAME chasing** (RFC 2181 §6): the CNAME answer is followed by the target's
  records in the answer section (verified: `alias` → CNAME + A in one answer set).
- **NXDOMAIN / NODATA** (RFC 1035 §4.3.2 / RFC 2308): a missing name within the
  zone is NXDOMAIN; a name with records of another type is NOERROR with an empty
  answer; both carry the zone SOA in the authority section (verified: bind9 serves
  the SOA there and the client parses it).
- **EDNS0** (RFC 6891): OPT in the additional section declares the UDP buffer;
  a query with `OptRecord.of(4096, …)` is answered in full over UDP where the
  same answer truncates without EDNS (verified live).
