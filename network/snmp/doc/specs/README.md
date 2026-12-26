# SNMP — Reference Specifications (local copies)

Local copies of the specifications the implementation is verified against, with
source URLs. Per the project doc/specs convention, these are the canonical
reference texts for protocol-accuracy work in this module — an implementation
claim is verified against (a) the spec text here, (b) the reference
implementation's source (net-snmp 5.9.4), and (c) live wire captures.

| File | Specification | Source |
|------|---------------|--------|
| [rfc1901.txt](rfc1901.txt) | RFC 1901 — SNMP (v1/v2c message/PDU format, error semantics) | https://www.rfc-editor.org/rfc/rfc1901.txt |
| [rfc1902.txt](rfc1902.txt) | RFC 1902 — SNMPv2 Management Protocol (MIB structure) | https://www.rfc-editor.org/rfc/rfc1902.txt |
| [rfc1905.txt](rfc1905.txt) | RFC 1905 — SNMPv2 Management Statistics MIB | https://www.rfc-editor.org/rfc/rfc1905.txt |
| [rfc3412.txt](rfc3412.txt) | RFC 3412 — SNMPv3 message framework (incl. §4.3 ScopedPduData CHOICE) | https://www.rfc-editor.org/rfc/rfc3412.txt |
| [rfc3414.txt](rfc3414.txt) | RFC 3414 — USM security model (key derivation A.2, A.4 encoding sample) | https://www.rfc-editor.org/rfc/rfc3414.txt |
| [rfc3416.txt](rfc3416.txt) | RFC 3416 — SNMPv3 protocol operations (incl. the Report PDU, tag [8]) | https://www.rfc-editor.org/rfc/rfc3416.txt |
| [rfc3417.txt](rfc3417.txt) | RFC 3417 — View-Based Access Control Model (VACM) | https://www.rfc-editor.org/rfc/rfc3417.txt |
| [rfc3826.txt](rfc3826.txt) | RFC 3826 — AES-128 privacy protocol (usmAesCfb128Protocol, CFB128) | https://www.rfc-editor.org/rfc/rfc3826.txt |

## Key verified wire facts (frozen with the interop effort)

- **PDU layout** (RFC 1901 §3.3): a PDU is a context-tagged SEQUENCE whose
  content is the DIRECT concatenation of the field TLVs — no inner SEQUENCE.
- **ScopedPduData CHOICE** (RFC 3412 §4.3): with privacy the v3 msgData field is
  the bare ciphertext OCTET STRING (the whole ScopedPdu encrypted); without
  privacy it is the ScopedPdu SEQUENCE.
- **USM security parameters** (RFC 3414 §2.4/A.4): a 6-element SEQUENCE —
  engineId, boots, time, userName, authParams, privParams. No protocol OIDs on
  the wire.
- **AES privacy** (RFC 3826): CFB128 (usmAesCfb128Protocol, OID
  1.3.6.1.6.3.10.1.2.4) — JCA's default `AES/CFB` is CFB8 and produces a
  different ciphertext of the same length.
- **REPORT PDU** (RFC 3416, tag [8]): varbind values are Counter32 in
  net-snmp's reports (`snmpv3_make_report`), not Opaque.
