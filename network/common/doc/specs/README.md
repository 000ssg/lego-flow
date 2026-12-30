# Common (ASN.1) — Reference Specifications (pointer only)

Per the project doc/specs convention, this module pins its specification by
URL. The ITU-T ASN.1 specifications (X.680 — basic notation, X.690 —
BER/CER/DER encoding rules, 2021 revision) require a (free) ITU
registration to download, so no local copy is stored (the URL pins below
are the references).

| Specification | Version | Source |
|---------------|---------|--------|
| ITU-T X.680 — ASN.1: Specification of Basic Notation | 2021 revision | https://www.itu.int/rec/T-REC-X.680 |
| ITU-T X.690 — ASN.1 Encoding Rules: Specification of BER, CER and DER | 2021 revision | https://www.itu.int/rec/T-REC-X.690 |

The BER/DER encoding rules the module's codec tests pin (the
tag-length-value framing, the long-form length encoding of X.690 §8.1.3,
the context-specific and application tag classes) follow these texts.
