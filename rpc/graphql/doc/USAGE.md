# rpc/graphql — Usage

> Tier model: [root doc/USAGE.md](../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../AGENTS.md)

**Branch status**: service-only — a self-contained GraphQL engine
(lexer → parser → validator/executor); the transport is the web/http
request path, so a GraphQL endpoint is one handler.

## Entry Points

| Class | Role |
|-------|------|
| `GraphQLLexer` / `GraphQLParser` | Tokenize + parse query strings into the `Document` AST (operations + fragments) |
| `GraphQLSchema` / `Builder` | Schema container: query/mutation/subscription roots, type map, directives |
| `GraphQLType` | Sealed: `ScalarType`, `ObjectType`, `InterfaceType`, `UnionType`, `EnumType`, `InputObjectType`, `ListType`, `NonNullType` |
| `ExecutionEngine` | Validates + executes against the schema — serial for mutations, selection-set execution for queries |

## Scenarios

### Define a schema and answer queries

```java
var schema = GraphQLSchema.newSchema()
    .query(queryType)      // fields resolved against your data
    .mutation(mutationType)
    .build();
var engine = new ExecutionEngine(schema);
var result = engine.execute(query, null, variables, context);
```

### Subscriptions

Register a subscription root field; the engine emits events on the
transport path (the websocket demo exercises the event fan-out).

## Demos

In the `demos` module (`ssg.legoflow.graphql.demo`): `TodoSchema`,
`StarWarsSchema` (interfaces/unions), `ChatSchema` (subscriptions),
`DemoGraphqlAll`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
