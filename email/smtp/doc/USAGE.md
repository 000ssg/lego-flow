# smtp — Usage

> Tier model: [root doc/USAGE.md](../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../AGENTS.md)

**Branch status**: both branches kept (WIP D-28) — 500 full send
transactions per run; the socket branch is sustained >10% better in
every run of every metric. The service branch
(`SmtpClientService`/`SmtpServerService`) remains the unified default.

## Entry Points

| Class | Role |
|-------|------|
| `SmtpClient` | `SmtpClient(SmtpClientConfig)` + `connect()`, `send(sender, recipients, message)`; `SmtpClientConfig.builder(host, port)` |
| `SmtpServer` | `SmtpServer(hostname, port)` + `start()`; `SmtpHandler`, `SmtpSession` |
| `MessageStore` / `InMemoryMessageStore` | Sink for accepted mail (accept/relay) |
| `SmtpAuthenticator` + mechanisms | AUTH: PLAIN, LOGIN, CRAM-MD5, XOAUTH2 |
| `SmtpCodec` / `SmtpCommand` / `SmtpReply` / `EnhancedStatusCode` | Line protocol + RFC 3463 status codes |
| `DotStuffing` | RFC 5321 §4.5.2 body escaping |
| `DsnGenerator` / `DeliveryStatus` | Delivery Status Notification |

## Scenarios

### Send a message

```java
var config = SmtpClientConfig.builder("127.0.0.1", port).build();
var client = new SmtpClient(config);
client.connect();
SmtpReply reply = client.send("alice@example.com",
        List.of("bob@example.com"), message);
```

The message is the email/common `MimeMessage` rendered to its RFC 5322
form; the client dot-stuffs the body and reads the enhanced status
from the final reply.

### Authenticated submission

Attach an authenticator to the config — `PlainAuth`, `LoginAuth`,
`CramMd5Auth`, or `XOAuth2Auth` — and the client performs the AUTH
exchange during the handshake when the server advertises the
mechanism in EHLO.

## Demos

In the `demos` module (`ssg.legoflow.email.smtp.demo`):
`SimpleSmtpDemo`, `AuthSmtpDemo`, `MultiRecipientDemo`, `DemoSmtpAll`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
