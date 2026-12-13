# email/common — Usage

> Tier model: [root doc/USAGE.md](../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../AGENTS.md)

**Branch status**: shared library — the MIME model both mail protocols
build on; it owns no transport.

## Entry Points

| Class | Role |
|-------|------|
| `MimeMessage` / `MimeParser` / `MimeWriter` | RFC 5322/2045 message model, parse + serialize |
| `MimeMessageBuilder` | `MimeMessageBuilder.create().from(…).to(…).cc(…).bcc(…)` + subject/body/part builders |
| `MimePart` / `MimeMultipart` / `MultipartBuilder` | Attachments, nested multipart (mixed/alternative/related) |
| `EmailAddress` / `AddressParser` / `Mailbox` / `AddressGroup` | Address parsing (RFC 5322 display-name + comment) |
| `ContentType` / `ContentDisposition` / `ContentTransferEncoding` | MIME header model |
| `Base64Codec` / `QuotedPrintableCodec` / `EncodedWordCodec` / `CharsetUtils` | Encodings + RFC 2047 encoded words |
| `MessageId` / `DateTimeParser` / `HeaderField` | Header helpers |

## Scenarios

### Build a MIME message

```java
var message = MimeMessageBuilder.create()
        .from("Alice", "alice@example.com")
        .to("bob@example.com")
        .subject("hello")
        .build();
```

The same `MimeMessage` is what the smtp client sends and the imap
store holds — protocol modules serialize it (RFC 5322 for SMTP,
literal framing for IMAP) rather than re-modeling it.

## Demos

In the `demos` module (`ssg.legoflow.email.common.demo`):
`DemoEmailCommonAll`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
