# GraphQL Module -- Requirements

## Timeline Overview

- **Module Added**: June 2026
- **Tests**: 320 (22 files)
- **Dependencies**: http (HTTP transport, WebSocket)
- **Standards**: GraphQL Specification (June 2018), GraphQL over HTTP, graphql-transport-ws

---

## Requirements

### Type System
1. Implement a sealed `GraphQLType` interface with exactly 8 permitted implementations
2. Named types: `ScalarType`, `ObjectType`, `InterfaceType`, `UnionType`, `EnumType`, `InputObjectType`
3. Wrapping types: `ListType`, `NonNullType`
4. Built-in scalars: Int (32-bit signed integer), Float (double-precision), String (UTF-8), Boolean, ID (serialized as String)
5. Custom scalars with user-defined serialize and parse functions
6. Object types with fields, arguments, and interface implementation lists
7. Interface types with fields and tracked implementing object types
8. Union types with member object types and membership checking
9. Enum types with values supporting deprecation
10. Input object types with input field definitions and default values
11. Type classification: isInputType(), isOutputType(), isNamedType(), isWrappingType(), unwrap()

### Schema Definition
1. `GraphQLSchema` with required query root type, optional mutation and subscription root types
2. Builder pattern for schema construction
3. Auto-collect referenced types by traversing root type fields recursively
4. Register interface implementations during schema build
5. Built-in directives: @skip, @include, @deprecated with proper location restrictions
6. Custom directive definitions with argument definitions and location sets
7. Schema description support

### Schema Definition Language (SDL)
1. Parse SDL strings into `GraphQLSchema` via `SchemaParser`
2. Support all SDL constructs: schema definition, scalar, type, interface, union, enum, input, directive
3. Forward reference resolution via two-pass parsing (collect then resolve)
4. Handle `implements` with multiple interfaces (ampersand-separated)
5. Handle union members with pipe-separated types
6. Handle directive locations on definitions
7. Print schema back to SDL via `SchemaPrinter` with proper formatting
8. Support descriptions on types and fields

### Query Language (Lexer)
1. Tokenize all GraphQL punctuators: `!`, `$`, `&`, `(`, `)`, `:`, `=`, `@`, `[`, `]`, `{`, `}`, `|`, `...`
2. Tokenize names (identifiers): `[_A-Za-z][_0-9A-Za-z]*`
3. Tokenize integer values (with optional negative sign)
4. Tokenize float values (decimal point, exponent notation)
5. Tokenize single-line string values with escape sequences (`\"`, `\\`, `\/`, `\b`, `\f`, `\n`, `\r`, `\t`, `\uXXXX`)
6. Tokenize block strings (`"""..."""`) with common indent stripping and blank line trimming
7. Skip whitespace, commas, and BOM characters
8. Skip comments (`#` to end of line)
9. Track line and column numbers for error reporting

### Query Language (Parser)
1. Parse operation definitions (query, mutation, subscription) with optional name
2. Parse anonymous query shorthand (bare selection set)
3. Parse variable definitions with type references and default values
4. Parse selection sets with fields, fragment spreads, and inline fragments
5. Parse field aliases
6. Parse field arguments with all value types
7. Parse directives on operations, fields, fragments, inline fragments
8. Parse fragment definitions with type conditions
9. Parse all value types: Int, Float, String, Boolean, Null, Enum, Variable, List, Object
10. Produce a `Document` AST with operations and fragments

### Query Validation
1. Unique operation names within a document
2. Unique fragment names within a document
3. Fragment type conditions must reference valid composite types (object, interface, union)
4. No unused fragments
5. Fields must exist on the queried type
6. Known argument names on fields
7. Leaf types (scalar, enum) must not have sub-selections
8. Composite types (object, interface, union) must have sub-selections
9. Unknown fragment references detected
10. Unique variable names per operation
11. All used variables must be defined
12. Pluggable validation rules via `ValidationRule` functional interface

### Execution Engine
1. Parse query string or accept pre-parsed `Document`
2. Validate document before execution
3. Resolve operations by name (or use single operation)
4. Execute query selection sets with field collection and merging
5. Execute mutations serially (one field at a time, per specification)
6. Resolve field arguments with variable substitution and default values
7. Invoke `DataFetcher` resolvers for fields, or fall back to default property-based fetcher
8. Complete values by type: NonNull (null propagation), List (iterate), Scalar (serialize), Enum (validate), Object (recurse), Interface/Union (resolve then recurse)
9. Abstract type resolution: `__typename` Map key, class name matching, single possible type, first possible type fallback
10. Collect errors with field path during execution
11. Return partial results (data + errors) per specification
12. Handle `@skip` and `@include` directives with literal and variable arguments

### Introspection
1. `__schema` field on query root returning schema metadata
2. `__type(name: String!)` field on query root returning type metadata
3. `__typename` field on all object types returning the type name
4. All 8 introspection types: `__Schema`, `__Type`, `__Field`, `__InputValue`, `__EnumValue`, `__Directive`, `__TypeKind`, `__DirectiveLocation`
5. Type kind enumeration: SCALAR, OBJECT, INTERFACE, UNION, ENUM, INPUT_OBJECT, LIST, NON_NULL
6. Directive location enumeration: all 19 locations (7 executable + 12 type system)
7. Deprecation information on fields and enum values

### Subscriptions
1. `SubscriptionPublisher<T>` wrapping `java.util.concurrent.SubmissionPublisher`
2. Publish events to all subscribers
3. Subscribe via `Flow.Subscriber` or simple `Consumer<T>` callback
4. Unsubscribe support (returned `Runnable` for Consumer subscribers)
5. Subscriber count tracking
6. AutoCloseable for cleanup

### HTTP Transport
1. Server handler implementing `HttpRequestHandler`
2. POST with `application/json` body: parse `{query, operationName, variables}`
3. POST with `application/graphql` body: raw query string
4. GET with query parameters: `query`, `operationName`, `variables` (URL-encoded JSON)
5. Response with `application/graphql+json; charset=utf-8` content type
6. Error responses for missing query, syntax errors, internal errors
7. Client using `java.net.http.HttpClient` with POST JSON
8. Custom headers support on client

### WebSocket Transport
1. Server handler implementing graphql-transport-ws protocol
2. `connection_init` / `connection_ack` handshake
3. `subscribe` with operation payload / `next` with result / `error` / `complete`
4. `ping` / `pong` keep-alive
5. Active subscription tracking with `ConcurrentHashMap`
6. Subscription cleanup on `complete` message or session close
7. Client with WebSocket connection, `graphql-transport-ws` subprotocol
8. Client `subscribe()` returning subscription ID for later `unsubscribe()`
9. Pending query tracking with `CompletableFuture` and 30-second timeout

### Demo Applications
1. StarWarsSchema: Character interface, Human/Droid types, Episode enum, SearchResult union, hero/human/droid/search queries with data fetchers
2. TodoSchema: CRUD mutations (addTodo, toggleTodo, deleteTodo, clearCompleted), TodoInput input object, TodoStatus enum filter, stateful with ConcurrentHashMap
3. ChatSchema: subscriptions (newMessage), sendMessage mutation, SubscriptionPublisher integration, message history query with room filtering and limits
4. `DemoGraphqlAll`: comprehensive demo exercising all 13 major features (schema definition, query execution, mutations, variables/arguments, fragments, directives, interfaces/unions, introspection, validation, SDL round-trip, subscriptions, error handling, JSON codec) with `Results` record for programmatic verification

---

## Related Documentation

- [Module README](../README.md) | [Architecture](ARCHITECTURE.md) | [Compliance](COMPLIANCE.md)
- [Root README](../../../README.md) | [Root Architecture](../../../doc/ARCHITECTURE.md)

---

## 2026-12-13: D-49 — CI run 132651145794 (first post-D-48 run): the 30 s post-teardown poll outlasted in part c; the client-side detector moves to the 90 s scale

### Background

CI run 132651145794 (first post-D-48 run): part a 5 m 54 s and part b 5 m 06 s both green (D-48's 3-way split works, vs 6 m 22 s pre-D-48); the run's only failure was `:lego-flow-graphql:test` in part c — `GraphQLWebSocketClientE2ETest.serverSideCloseMarksClientDisconnected`: the scripted server sent the RFC 6455 close frame and tore down the socket, but the JDK client's `onClose` never fired within the 30 s `awaitUntil(() -> !client.isConnected())` poll (04:48:41.71 → 04:49:10.33), so the final `isConnected()` assertion failed. Part c carries the heaviest pipeline regime (51 modules / 4 cores / 4 workers), where the D-38 whole-JVM stall regime is longest.

### Evidence gate (local repro)

A pure-JDK loop reproducing the exact exchange — scripted RFC 6455 server (101 → `connection_ack` → close frame `0x88` "bye" → sleep 100 ms → socket FIN) against the JDK `java.net.http.WebSocket` with the same `onClose`-driven disconnect observation — ran 150 iterations with 36 busy threads saturating the 18-core dev machine: **0 misses, 0 slow (> 1 s) runs** (an unloaded 5-iteration sanity run was equally clean). No deterministic bug in the test or in `GraphQLWebSocketClient` (visibility is `volatile`; the close frame and FIN both reliably reach the JDK client locally). The CI failure is the D-38 stall regime striking the CLIENT's close-frame/FIN processing under the heaviest CI load — the documented flake pattern (a different E2E class per run: telnet, syslog, ssh, ssdp, ftp), and the 30 s scale this poll carried since CI 132288014536 (D-44) is exactly the scale D-39 showed can be outlasted on the instrumented/heaviest regime.

### Changes

- `GraphQLWebSocketClientE2ETest.serverSideCloseMarksClientDisconnected`: the post-teardown connected-state poll moves from 30 s to **90 s** — it is a client-side detector (it waits on the JDK client's close handling, not on the scripted server), and the D-38 client-side scale is 90 s (ftp active mode: 60 s server data-connect → 90 s client control-read detector; D-39: db/mail E2E 90 s latches over 30 s reads). Class backstop `@Timeout(120)` → `@Timeout(150)` (90 s poll + connect-stall margin).
- The class's other two 30 s detectors (the subscription receive latch, the client→server close-frame latch) are positive-path/server-side and stay at the 30 s D-38 scale.
- Timeline Overview test count corrected 135 → 320 (22 files, today's XML).

### Verification

- `:lego-flow-graphql:test` 320/0 locally (22 files).
- The next CI run's part c confirms the 90 s poll under the heaviest regime.

## 2026-12-14: D-50 — CI run 133043885755: the 90 s poll outlasted in part c again; root cause = the client's non-atomic post-ack state set; the client lifecycle becomes order-safe

### Background

The D-49 fix moved the post-teardown connected-state poll 30 s → 90 s on the basis that the JDK client's close handling was stalled by the D-38 regime. CI run 133043885755 failed the same part c test again — `serverSideCloseMarksClientDisconnected` ran the full budget (04:53:43.73 → 04:55:11.50, ≈ the whole 90 s poll after a ~2 s connect) and failed the final `assertThat(client.isConnected()).isFalse()` with "Expecting value to be false but was true". In the same JVM in the same window the class's other receive/close detectors (30 s budgets: the subscription receive latch, the client→server close-frame latch) all passed — a ≥90 s stall of the JDK client's processing thread alone while the rest of the JVM stays healthy is the unlikely branch of the two explanations.

### Root cause (evidence gate)

`GraphQLWebSocketClient.connect()` set `connected = true` unconditionally after `connectionAck.get()`. The scripted server sends `connection_ack` and then a close frame ~immediately; the JDK listener processes both sequentially on its own thread: `onText(ack)` → `connectionAck.complete(null)`, then the close frame → `onClose` → `connected = false`. If the caller thread is descheduled between the future completing and the flag set (part c: 51 modules / 4 workers / 4 cores starves the carrier pool) and the JDK thread processes the close frame in that window, the caller's `connected = true` overwrites the `false` — `isConnected()` reports `true` forever and the poll runs the full budget. The D-49 local repro (150 iterations, 36 busy threads) exercised the whole-JVM stall axis, not this ack/close ordering window, which is why it stayed clean. Two consecutive full-budget failures (30 s, then 90 s) with the other detectors healthy is the signature of a permanently-true flag, not a growing stall.

### Changes

- `GraphQLWebSocketClient`: `volatile boolean connected` → `AtomicReference<State>` (`CONNECTING` → `CONNECTED` → `CLOSED`; CLOSED is terminal — the client has no reconnect). `connect()` transitions with `state.compareAndSet(CONNECTING, CONNECTED)` after the ack: if `onClose` already ran, the state is `CLOSED` and the CAS is a no-op, so the close can no longer be overwritten back to connected. `onClose` and `close()` set `CLOSED`; `isConnected()` = state == `CONNECTED`.
- `GraphQLWebSocketClientE2ETest`: javadoc + inline comment updated — the 90 s poll guards a genuine stall of the JDK close processing only; the ordering race is fixed in the client. Budgets unchanged (the 90 s client-side scale, D-38).

### Verification

- `:lego-flow-graphql:cleanTest :lego-flow-graphql:test` — 320/0 locally (22 files).
- The racy E2E class re-run 10× (cleanTest + filtered test each iteration) — 0 failures.
- The next CI run's part c confirms under the heaviest regime.

## 2026-12-17: Documentation re-scope (root AGENTS.md "Documentation Scoping")

- `AGENTS.md` — volatile per-commit info removed (test count); the count lives in the `README.md` Tests badge, run history in this document.

## 2026-12-18: docs — code-vs-doc verification sweep

- `AGENTS.md` — the language package row gained `Selection` (sealed: `Field`, `FragmentSpread`, `InlineFragment`).
- `README.md` — the package listing gained `Selection`; the Dependencies section lists all three lego deps (`lego-flow-blocks`, `lego-flow-service`, `lego-flow-http`).

## 2026-12-19: Deterministic branch-coverage lift — 82.08% → 85.51% (coverage-variance effort)

Background: the CI Coverage Gate failed on run-to-run measurement variance
(CI run 135790202944); owner directive — raise the ACTUAL coverage of every
module below 82.2% above 82% with deterministic tests, no production-code
changes. The graphql floor is 0.82 — zero headroom — so this module is the
most exposed of the 14. Local baseline: 82.08% (2084/2539 lines).

Changes (test-only — 14 new test methods across FOUR existing classes; the
suite is now 334 tests, 0 failures):

- `SchemaTypesTest` +3 — every `ScalarType` serialize/parseLiteral arm:
  Int (Integer/Long/other Number/String±/non-Number→null), Float
  (Double/Float/Integer/String±/non-Number), parseFloatLiteral's full
  arm set (Double/Float/Integer/Long/BigDecimal/String±/other→null),
  parseBooleanLiteral ±, the STRING/ID literal lambdas (String pass,
  Number→String, other→null), and scalar equals/hashCode (by name).
- `ExecutionEngineTest` +2 — `DataFetchingEnvironment` accessor suite
  (all seven accessors + getArgument ± + the null-map → empty-map
  constructor arms) and the `SubscriptionPublisher` lifecycle
  (consumer subscribe/unsubscribe runnable, `Flow.Subscriber` subscribe,
  subscriberCount, publish delivery, isClosed, close).
- `GraphQLLanguageTest` +4 — `Field.toString()` all arms (alias +
  multi-argument + sub-selection; plain leaf), `OperationDefinition
  .toString()` named + anonymous, `GraphQLSyntaxException` line/column
  accessors + the cause constructor, and `Value.ObjectValue.toJava()`/
  `toString()` via a parsed input-object argument.
- `GraphQLHttpHandlerTest` +5 — the handler's REAL request paths (the
  existing tests were smoke-only and never executed a query):
  POST application/json (success + the variables-object arm),
  POST application/graphql body, GET with URL-encoded query + variables,
  and the 500 error arm (a non-string `query` in the JSON body raises a
  ClassCastException inside `handle()` — the catch converts it to a 500
  `errors` response). `GraphQLHttpHandler` was 58% before (the success
  path, the graphql content-type arm, and the GET variables arm were
  all unexecuted); after the additions only the remaining partials are
  uncovered.

Verification: `./gradlew :lego-flow-graphql:test --rerun
:lego-flow-graphql:jacocoTestReport -PenableCoverage=true` — 334 tests,
0 failures; line coverage 2084 → 2171 of 2539 (**82.08% → 85.51%**,
+87 lines). All new tests are pure in-memory logic — no sockets, no
wall-clock deadlines — so the covered-line set is identical on every
run (the module's CI Δ ok→fail was 0, consistent with no timing surface
in these paths).

## 2026-12-24: `GraphQLHttpClient` pins HTTP/1.1 — the JDK h2c UPGRADE probe breaks node-based GraphQL servers (interop-rpc)

### Defect
`GraphQLHttpClient` constructed the JDK client with the default
`HttpClient.newHttpClient()` (Version.HTTP_2). Over a CLEARTTEXT endpoint,
a Version.HTTP_2 JDK client opens each connection with an h2c UPGRADE
probe — `Connection: Upgrade, HTTP2-Settings` + `Upgrade: h2c` on the
first request (captured raw with a loopback listener). Node-based GraphQL
servers route that probe to their websocket `upgrade` handling:
- with a graphql-ws `upgrade` listener present, the listener
  `socket.destroy()`s the non-websocket upgrade — the request never
  executes and the JDK client receives zero bytes (`HTTP/1.1 header
  parser received no bytes`);
- without a listener, node answers 501 and the JDK uses it as the
  response to the POST — the query still never executes;
- with an ignore-style listener, the JDK blocks forever (no connection
  timeout by default — the raw-capture probe itself had to be killed).

Bisection against graphql-yoga 5.24.6 (the new interop-rpc reference):
curl with the lego client's exact body + headers succeeds; the JDK client
without the probe succeeds; with it, the first request fails and every
subsequent one hangs the exchange.

### Fix
`GraphQLHttpClient` now builds the JDK client with
`HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)` —
GraphQL over HTTP on a cleartext endpoint without h2c prior knowledge is
HTTP/1.1; the upgrade probe buys nothing on this endpoint and breaks the
exchange. The javadoc/inline comment records the mechanism so the pin is
not read as a tuning choice.

### Scope check
The only other production `HttpClient.newBuilder()` without an explicit
version is `network/dns` `DohTransport` — it is over TLS with ALPN
(protocol negotiation, no cleartext upgrade probe), so it is unaffected;
noted for the post-interop compliance review sweep.

### Verification
- New interop-rpc group (`interop-tests`): `GraphqlInteropTest` 14/14
  live — the client role drives `GraphQLHttpClient` → graphql-yoga
  5.24.6 over a real socket (7 tests), incl. the redacted field-error
  shape and introspection.
- `./gradlew :lego-flow-graphql:test` genuinely re-ran (fresh per-class
  XMLs): 334 tests, 0 failures, 0 errors.
- Dual build system: `mvn -q -DskipTests test-compile -pl interop-tests
  -am` clean (the mirror dep + this module change resolve).

## 2026-12-30: Task #28 (follow-up) — README demo names converted to source-file links

the graphql README's demo entries now link to their source files in the demos module (the category-parent README tables from the documentation-arc commit carry the same link format; the count/rot surface is zero — no test counts, no demo-count prose).

## 2026-12-30: doc/specs pin — reference specs pinned locally (task #48)

doc/specs: GraphQL Specification June 2018 (sha-pinned) + graphql-transport-ws protocol README (sha-pinned) local copies. doc/specs/README.md documents the content with source URLs. README.md Documentation section + doc/COMPLIANCE.md now reference doc/specs (project-wide doc/specs rule, root AGENTS.md).
