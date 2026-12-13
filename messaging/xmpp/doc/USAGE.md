# xmpp — Usage

> Tier model: [root doc/USAGE.md](../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../AGENTS.md)

**Branch status**: service-only — the server core is headless (streams
handed in via the transport); the client authenticates over the stream
lifecycle (`XmppStream` open → feature negotiation → SASL → resource
binding).

## Entry Points

| Class | Role |
|-------|------|
| `XmppClient` | Connect, authenticate, send/receive stanzas, presence, roster |
| `XmppServer` | Headless: stream handling, stanza dispatch to registered handlers, resource binding |
| `XmppStream` | XML stream lifecycle: open, feature negotiation, close |
| `Roster` / `PresenceManager` | Contact list state machine; broadcast / directed presence, probes |
| `MucRoomManager` | XEP-0045: join/leave, occupant tracking, messages, nick/role/affiliation |
| `SensorManager` / `ControlManager` / `DiscoveryManager` | IoT extensions: XEP-0323 / XEP-0325 / XEP-0347 |

## Scenarios

### MUC room with moderation

```java
var room = new MucRoomManager(JID.parse("alice@demo.local"));
room.join(JID.parse("room@conference.demo.local"), "alice");
room.sendMessage(JID.parse("room@conference.demo.local"),
        new MucMessage("m1", JID.parse("bob@demo.local"),
                JID.parse("room@conference.demo.local"), "hello", Instant.now()));
room.setRole(JID.parse("room@conference.demo.local"), "carol", MucOccupant.Role.MODERATOR);
```

### IoT sensor publishing (XEP-0323)

Register a sensor, publish measurements — the client-side
`SensorManager` formats the stanzas; the server side stores the latest
reading per sensor.

## Demos

In the `demos` module (`ssg.legoflow.xmpp.demo`): `SimpleChatDemo`,
`PresenceDemo`, `RosterDemo`, `MucRoomDemo`, `IoTSensorDemo`,
`IoTControlDemo`, `IoTDiscoveryDemo`, `SmartHomeDemo`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
