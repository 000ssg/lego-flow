# WAMP Specification — Local Copies

Local copies of the specification sections the `messaging/wamp` module
implements and the `interop-wamp` tests (vs. Crossbar) validate. Protocol
spec copies live in the protocol module, not in `interop-tests`.

## Originals (source of truth)

- **Canonical repository**: <https://github.com/wamp-proto/wamp-proto> —
  "The Web Application Messaging Protocol", the current WAMP 2.0 IETF draft
  (kramdown source).
- **Clone commit**: `6b39f053a6c05e19928cbe9cbf3f553dbe6615f5` (master,
  fetched 2026-12-22; `rfc/wamp.md` header: docName
  `draft-oberstet-hybi-crossbar-wamp-04`, date 2025-09-16).
- **Why a local copy**: wamp-proto.org (the rendered-spec site) is fully
  down as of 2026-12-22 (404 on all paths) — the GitHub repository is the
  canonical source. The copies below freeze "what was implemented based on
  WHAT" so a current-spec-vs-implementation diff can be computed later
  against a pinned document instead of a drifting one.
- **Per-file raw URLs** (substitute `<file>`):
  - `https://raw.githubusercontent.com/wamp-proto/wamp-proto/6b39f053a6c05e19928cbe9cbf3f553dbe6615f5/rfc/text/basic/<file>`
  - `https://raw.githubusercontent.com/wamp-proto/wamp-proto/6b39f053a6c05e19928cbe9cbf3f553dbe6615f5/rfc/text/advanced/<file>`

## File map

| Local | Upstream path | Content |
|-------|---------------|---------|
| `wamp.md` | `rfc/wamp.md` | Document front matter (docName, date) |
| `basic/introduction.md` | `rfc/text/basic/introduction.md` | Goals, terminology |
| `basic/building_blocks.md` | `rfc/text/basic/building_blocks.md` | Roles, request/response correlation rules |
| `basic/messages.md` | `rfc/text/basic/messages.md` | Message codes table (1–70) |
| `basic/publish_subscribe.md` | `rfc/text/basic/publish_subscribe.md` | PUBLISH/SUBSCRIBE/EVENT semantics |
| `basic/remote_procedure_call.md` | `rfc/text/basic/remote_procedure_call.md` | CALL/INVOCATION/YIELD/RESULT semantics |
| `basic/sessions.md` | `rfc/text/basic/sessions.md` | Session lifecycle (HELLO/WELCOME/GOODBYE/ABORT) |
| `basic/security_model.md` | `rfc/text/basic/security_model.md` | Basic security model |
| `basic/uri_reference.md` | `rfc/text/basic/uri_reference.md` | WAMP URI syntax |
| `advanced/messages.md` | `rfc/text/advanced/messages.md` | Extra messages — CHALLENGE (4), AUTHENTICATE (5), CANCEL (49), INTERRUPT (69) — with wire formats |

Not copied (available upstream in the same commit): the remaining advanced
sections (authentication_cra/cryptosign/dynamic/scram/ticket, progressive
call invocations/results, shared registration, e2e encryption, transports …)
and `catalog/src/*.fbs` (FlatBuffers type catalog — router admin API types,
not protocol messages).

## Spec facts used in implementation and tests (evidence anchors)

- **INVOCATION request ID**: "`Request` is a sequential ID in the _session
  scope_, incremented by the Dealer and used to correlate the *Callee's*
  response with the request" (`basic/remote_procedure_call.md`, §INVOCATION).
  The INVOCATION carries the DEALER's own sequential ID — not the caller's
  CALL ID. Crossbar assigns a fresh ID per forwarding by design.
- **Callee answers with YIELD**: `[YIELD, INVOCATION.Request|id,
  Options|dict, YIELD.Arguments|list]` (code 70). **RESULT (50) is
  router→caller only**: `[RESULT, CALL.Request|id, Details|dict,
  YIELD.Arguments|list]` — the dealer maps YIELD back to the original CALL
  and sends RESULT to the caller. A callee sending RESULT is a protocol
  violation: Crossbar 20.12.3's router dispatch raises
  `ProtocolError("Unexpected message Result")` and aborts the session
  (this was the root cause behind `WampInteropTest.testRpcCall` being
  disabled — recorded in `interop-tests/doc/plans/WIP.md` §8.10).
- **Message codes**: HELLO 1 / WELCOME 2 / ABORT 3 / CHALLENGE 4 /
  AUTHENTICATE 5 / GOODBYE 6 / ERROR 8 / PUBLISH 16 / PUBLISHED 17 /
  SUBSCRIBE 32 / SUBSCRIBED 33 / UNSUBSCRIBE 34 / UNSUBSCRIBED 35 / EVENT 36
  / CALL 48 / CANCEL 49 / RESULT 50 / REGISTER 64 / REGISTERED 65 /
  UNREGISTER 66 / UNREGISTERED 67 / INVOCATION 68 / INTERRUPT 69 / YIELD 70
  — matching `WampMessageType`.

## Spec version vs. implementation status

The message surface the module implements (codes, formats, request/response
correlation) matches draft-04 as pinned above. `doc/COMPLIANCE.md` claims
the advanced profile (CRA/ticket/cryptosign, progressive results, shared
registration, CANCEL/INTERRUPT, meta API); a section-by-section diff audit of
those advanced sections against this copy is the next step — this directory
is its baseline.
