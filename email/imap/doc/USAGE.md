# imap — Usage

> Tier model: [root doc/USAGE.md](../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../AGENTS.md)

**Branch status**: both branches kept (WIP D-29) — 500 single-message
FETCHes per run with verified data; the socket branch is sustained
>10% better in every run of every metric. The service branch
(`ImapClientService`/`ImapServerService`) remains the unified default.

## Entry Points

| Class | Role |
|-------|------|
| `ImapClient` | `ImapClient(ImapClientConfig)` + `connect()`; `select`, `fetch`, `list`, `store`, `append`, `search`, `idle`; `ImapClientConfig.builder(host, port)` |
| `ImapServer` | `ImapServer(host, port, MailStore)` + `start()`; `ImapSession`, `NamespaceConfig` |
| `MailStore` / `InMemoryMailStore` | Mailbox tree + stored messages; `MessageIndex` for fast seq/uid lookup |
| `FolderView` / `FetchResult` | Client-side views of a selected mailbox |
| `SearchEngine` / `SortEngine` | RFC 3501/5032 server-side search + sort |
| `ConditionalStore` / `ModSequence` | RFC 7162 CONDSTORE |
| `IdleManager` / `IdleNotifier` | RFC 2177 IDLE (client loop, server push) |
| `ImapCodec` / `ImapLiteral` / `SearchCriteria` | Line protocol, literal framing, search AST |

## Scenarios

### Select and fetch

```java
var config = ImapClientConfig.builder("127.0.0.1", port).build();
var client = new ImapClient(config);
client.connect();
FolderView inbox = client.select("INBOX");
List<FetchResult> fetched = client.fetch("1", "RFC822");
```

### Real-time updates

`client.idle(...)` parks on the connection; the server's
`IdleNotifier` pushes `EXISTS`/`RECENT`/`EXPUNGE` untagged responses,
so a client sees new mail without polling.

## Demos

In the `demos` module (`ssg.legoflow.email.imap.demo`): `ImapDemo`,
`DemoImapAll`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
