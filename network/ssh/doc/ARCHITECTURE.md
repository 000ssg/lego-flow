# SSH Module -- Architecture

## Module Purpose

Implements the SSH-2 protocol suite (RFC 4251-4256) providing secure remote shell access, file transfer (SFTP/SCP), and port forwarding. Built entirely on standard Java cryptography (JCA/JCE) with no third-party dependencies for crypto operations.

## Layered Architecture

```mermaid
graph TD
    C["SshClient"] --> Conn["SshConnection (channels)"]
    S["SshServer"] --> Conn
    Conn --> Trans["SshTransport (packets)"]
    Trans --> Crypto["Cipher | MAC | Compression"]
    Crypto --> Kex["Key Exchange | Host Keys"]
    Kex --> TCP["TCP Socket"]
```

### Transport Layer (`transport`)
- `SshVersion`: Version string exchange (SSH-2.0-legoflow_0.1)
- `SshMessageType`: Enum with all message type codes (1-100)
- `SshPacket`: Sealed interface with 30 inner record types for exhaustive pattern matching
- `SshTransportCodec`: Binary packet encoding/decoding with string, binary, name-list, boolean, uint32 helpers. Padding alignment follows the negotiated cipher: non-AEAD uses the RFC 4253 `(4 + packet_length) % block_size == 0` rule; AEAD ciphers align `packet_length` itself to the block size (OpenSSH `packet.c`: `need = packlen` when AAD is present), i.e. `packet_length % 16 == 0` for AES-GCM. Legacy (length-encrypted) packets are sized by `headerPacketLength(firstBlock)`: a throwaway probe cipher initialized from the LIVE decode cipher's current counter position (`BaseCtr.currentIv()`), not the base IV — from the second packet on the peer's counter has already advanced
- `SshTransport`: Full transport over blocking streams (`InputStream`/`OutputStream` + `AutoCloseable`) with cipher/MAC/compression layers, ReentrantLock thread safety — transport-agnostic: the socket branch passes socket streams, the service branch passes the `ByteTransportStreamAdapter` over the service pipeline

### Key Exchange (`kex`)
- `KexAlgorithm`: Interface with init(), localPublicValue(), computeSharedSecret(), computeExchangeHash()
- `KexInit`: KEXINIT message record with encode/decode and default algorithm preferences
- Implementations: DiffieHellmanGroup14 (2048-bit), DiffieHellmanGroup16 (4096-bit), EcdhSha2Nistp256/384/521, Curve25519Sha256

### Encryption (`cipher`)
- `SshCipher`: Interface with encrypt/decrypt, AEAD support (isAead(), authTagLength())
- `CipherFactory`: Registry mapping algorithm names to cipher instances
- `BaseCtr` (base for aes128/192/256-ctr): explicit counter state (`blocksSinceKeySetup`) — the counter is the LOW 64 bits of the 16-byte block (OpenSSL EVP convention, what OpenSSH and MINA use), and every encrypt/decrypt (re-)initializes the JCE `AES/CTR/NoPadding` engine from the advanced counter because SunJCE `doFinal()` resets the engine's counter to the IV. Decrypt returns an empty array (never null) for empty input — a 16-byte legacy packet has an empty "rest" half. `currentIv()` exposes the next block stateless for the legacy sizing probe
- AES-GCM uses the 12-byte KEX-derived IV with a big-endian 64-bit counter in the last 8 bytes incremented per packet (nonce n = `IV[0..3] || be64(be64(IV[4..11]) + n)`, matching OpenSSL 3.x `getivgen`); ChaCha20-Poly1305 uses the dual-key scheme with the packet sequence number as the ChaCha nonce (OpenSSH `POKE_U64`/`GET_U32` byte-swapped halves in state[14]/[15]) — pinned by golden vectors in `ChaCha20Poly1305GoldenTest`

### MAC (`mac`)
- `SshMac`: Interface with constant-time verify() default method
- Encrypt-then-MAC variants compute MAC over encrypted data (seq ‖ len ‖ ciphertext); legacy variants compute MAC over seq ‖ cleartext packet
- Sequence number prepended to data for MAC computation

### Client (`client`)
- `SshClientConfig`: Builder with preferred algorithm lists; the default host-key list contains ONLY algorithms the client can actually verify (`HostKeyAlgorithm.create`: ssh-ed25519, rsa-sha2-512, rsa-sha2-256) — ECDSA must not be advertised because the client would negotiate a key type it cannot verify
- `KexInit.clientKexInit(...)`: builds the KEXINIT from the configured lists (null → standard defaults), so pinned ciphers/MACs in `SshClientConfig` are honored end-to-end; `SshClient.connect()` uses it (never a hardcoded default KEXINIT)

### Host Keys (`hostkey`)
- `HostKeyAlgorithm`: Interface for sign/verify/encode
- `SshKeyPair`: Key pair holder with generate(), sign(), publicKeyBlob()
- `SshPublicKey`: Authorized keys format parsing, SHA-256 fingerprint
- `KnownHosts`: Known hosts file with verify (OK/NOT_FOUND/CHANGED)

### Authentication (`auth`)
- `AuthMethod`: Interface with encodeRequest() for client-side auth
- `AuthResult`: Sealed interface (Success | Failure | Continuation)
- `AuthContext`: Server-side with PasswordValidator/PublicKeyValidator functional interfaces

### Connection Layer (`connection`)
- `SshChannel`: Abstract base with data queues, EOF/close, flow control
- `WindowManager`: Thread-safe window tracking with AtomicLong; blocking remote-window wait via ReentrantLock/Condition (signaled by WINDOW_ADJUST)
- `SessionChannel`: PTY, shell, exec, subsystem requests
- `DirectTcpIpChannel` / `ForwardedTcpIpChannel`: Port forwarding

### SFTP (`sftp`)
- `SftpPacket`: Sealed interface with 25 record types
- `SftpCodec`: Full encode/decode with switch expression pattern matching
- `SftpClient`: High-level operations (open, read, write, stat, mkdir, etc.)
- `SftpServer`: Filesystem-backed handler using RandomAccessFile and NIO

### SCP (`scp`)
- `ScpClient`: Upload/download files and directories via session channels
- `ScpServer`: Sink (receive) and source (send) handlers

## Transport Branches

The protocol core (`SshTransport` + `SshClient`/`SshServer`) is transport-
agnostic and is driven by two branches:

```mermaid
graph LR
    subgraph Socket branch
        S1[Socket / ServerSocket] --> S2[SshTransport in/out streams]
    end
    subgraph Service branch
        C1[SocketChannel / ServerSocketChannel<br/>non-blocking, selector-driven] --> C2[TcpDataChannel / ServerDataChannel]
        C2 --> C3[PipelineByteTransport ring buffer]
        C3 --> C4[ByteTransportStreamAdapter<br/>blocking stream view]
        C4 --> C5[SshTransport in/out streams]
    end
    S2 --> P[Protocol core: KEX, auth, connection, channels]
    C5 --> P
```

- **Socket branch**: `SshClient.connect(host, port)` / `SshServer.bind` —
  direct blocking sockets. The interop-verified surface (48/48 matrix;
  frozen formulae FREEZE-F1..F13).
- **Service branch**: `SshClientService` / `SshServerService` — the service
  owns the socket lifecycle; the selector drives the channel into the
  pipeline ring buffer; the adapter exposes it as blocking streams on
  virtual threads. `SshServer`'s external-accept surface
  (`startExternalAccept`/`handleExternalConnection`) is used so the server
  owns no socket.

**Both branches are kept** (enforce_dpdf decision, PLAN.md §2 rule): on the
A/B evaluation workload (300×256 B + 30×64 KB stdin-echo exchanges per run,
5 runs, local mac 2026-12-05) the service branch measured 15.7% lower
throughput (742 vs 880 exchanges/s median) and +0.99 ms p99 latency — the
per-hop ring+semaphore cost of the decoupled pipeline. The delta exceeds
the 10% keep-both threshold, so the direct-socket branch is a justified
alternative; evidence and the measurement harness (`TransportEvaluationTest`,
tag `transport-eval`) live in `doc/plans/enforce_dpdf/WIP.md`.

## Design Patterns

- **Sealed interfaces**: SshPacket (30 permits), SftpPacket (25 permits), AuthResult (3 permits)
- **Records**: All packet types, KexInit, KexResult, AuthBanner, ChannelRequest, NameEntry
- **Factory pattern**: CipherFactory, MacFactory, HostKeyFactory
- **Builder pattern**: SshClientConfig.Builder, SshServerConfig.Builder
- **Functional interfaces**: ShellFactory, CommandFactory, ForwardingFilter, PasswordValidator, PublicKeyValidator

## Thread Safety Model

- `SshTransport`: ReentrantLock for send/receive synchronization
- `WindowManager`: AtomicLong for window counters; ReentrantLock/Condition for blocking remote-window waits
- `SshConnection`: ConcurrentHashMap for channel registry
- `SshServer`: AtomicBoolean for running state, AtomicInteger for connection count, virtual thread per connection
- `AuthContext`: ReentrantLock for failure counting

## Extension Points

- Custom `HostKeyAlgorithm` implementations for additional key types
- Custom `AuthMethod` implementations for additional auth mechanisms
- `ShellFactory` / `CommandFactory` for server-side command handling
- `ForwardingFilter` for port forwarding policy
- `PasswordValidator` / `PublicKeyValidator` for server-side auth decisions

---

## Related Documentation

- [Module README](../README.md) | [Requirements](REQUIREMENTS.md) | [Compliance](COMPLIANCE.md)
- [Root Architecture](../doc/ARCHITECTURE.md) | [Root README](../../README.md)

---

**Last Updated**: 2026-12-05
