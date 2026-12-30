# Modbus — Reference Specifications (pointer only)

Per the project doc/specs convention, this module pins its specification by
URL. The Modbus Organization's specification pages are behind a Web
Application Firewall that blocks non-browser automated fetches (verified:
the request is refused with a WAF block page, and there is no archive
snapshot of the document), so no local copy is stored (the URL pins below
are the references).

| Specification | Version | Source |
|---------------|---------|--------|
| Modbus Application Protocol Specification | V1.1b3 (April 2012) | https://modbus.org/specs/Modbus_Application_Protocol_V1_1b3.pdf |
| Modbus Messaging on TCP/IP — Implementation Guide | V1.0b (October 2006) | https://modbus.org/specs/modbus_TCP.pdf |

The MBAP header (7 bytes: transaction id, protocol id, length, unit id)
and the PDU layout (function code + data, the exception-response
convention of function code OR 0x80) are pinned against the specification
texts in the module's codec tests.
