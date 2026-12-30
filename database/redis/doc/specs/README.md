# Redis — Reference Specifications (local copies)

Local copies of the specifications the implementation is verified against,
with source URLs. Per the project doc/specs convention, these are the
canonical reference texts for protocol-accuracy work in this module.

| File | Specification | Source |
|------|---------------|--------|
| [redis-protocol-spec.md](redis-protocol-spec.md) | Redis Serialization Protocol (RESP) v2 + v3 — the Redis protocol specification (pinned at redis/docs commit `1bf86d970dc215d14aea59058fff194c10742dc9`) | https://redis.io/docs/latest/develop/reference/protocol-spec/ |

The RESP types are pinned against the spec text in the module's codec
tests: simple strings (`+`), errors (`-`), integers (`:`), bulk strings
(`$`, including the `$-1` null), arrays (`*`, including `*-1`), and the
RESP 3 extensions (maps `%`, sets `~`, doubles `,`, booleans `t`/`f`,
null `_`, verbatim strings `=`). The command reference (redis.io,
version-tracked online manual) is pinned by URL, not cached.
