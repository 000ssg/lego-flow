// GraphQL reference server for the interop-rpc group.
//
// ONE canonical executable schema (makeExecutableSchema), served on ONE
// port through the two de-facto reference stacks of their protocols:
//   - GraphQL over HTTP  -> graphql-yoga 5.24.6 (the maintained
//     reference implementation of the spec; POST /graphql)
//   - subscriptions      -> graphql-ws 5.16.2 (the spec authors'
//     reference implementation of the graphql-transport-ws protocol)
//     over the `ws` package, on the same node:http server.
//
// Evidence (verified live before pinning): graphql-yoga 5.x carries NO
// websocket transport at all — the whole 5.24.6 dependency tree has no
// graphql-transport-ws implementation and an upgrade request is answered
// as a plain HTTP request. yoga 4.0.5 and 3.9.2 were checked the same
// way (same result), which is why the subscription leg rides graphql-ws,
// the protocol's own reference library. The yoga version's createYoga
// returns a bare request handler (`genericRequestHandler` — verified
// from the installed 5.24.6), so the node:http server is owned here.
import { readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { createYoga } from 'graphql-yoga';
import { makeExecutableSchema } from '@graphql-tools/schema';
import { WebSocketServer } from 'ws';
import { makeServer, handleProtocols } from 'graphql-ws';
import { useServer } from 'graphql-ws/lib/use/ws';

const TYPE_DEFS = readFileSync(new URL('./schema.graphql', import.meta.url), 'utf8');

const USERS = [
  { id: '1', name: 'ada', email: 'ada@example.com', friends: [2, 3] },
  { id: '2', name: 'grant', email: 'grant@example.com', friends: [1] },
  { id: '3', name: 'linus', email: null, friends: [1, 2] },
];

let nextUserId = 4;

const delay = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

// The fixed three-tick subscription: each event yields { tick: n }, the
// iterator returns after the third event (-> the server sends `complete`).
async function* tickEvents() {
  for (const value of [1, 2, 3]) {
    await delay(250);
    yield { tick: value };
  }
}

// One schema, both legs — the resolvers are plain (parent, args, context,
// info) functions, which makeExecutableSchema / yoga / graphql-ws all
// accept.
const schema = makeExecutableSchema({
  typeDefs: TYPE_DEFS,
  resolvers: {
    Query: {
      user: (_parent, { id }) => USERS.find((u) => u.id === String(id)) ?? null,
      users: () => USERS,
      // throws on purpose — the field-error shape the tests assert
      boom: () => {
        throw new Error('boom field exploded');
      },
    },
    Mutation: {
      createUser: (_parent, { name, email }) => {
        const user = {
          id: String(nextUserId++),
          name,
          email: email ?? null,
          friends: [],
        };
        USERS.push(user);
        return user;
      },
      // throws on purpose — the mutation error shape the tests assert
      fail: () => {
        throw new Error('mutation always fails');
      },
    },
    Subscription: {
      tick: {
        subscribe: tickEvents,
      },
    },
    User: {
      friends: (user) => user.friends.map((fid) => USERS.find((u) => u.id === String(fid))),
    },
  },
});

// HTTP leg: yoga as a bare request handler on the node:http server.
const yoga = createYoga({
  schema,
  graphqlEndpoint: '/graphql',
  // the container is reached from the host through the published port —
  // CORS is irrelevant (no browser), kept explicit for clarity
  cors: { origin: false },
});

const httpServer = createServer(yoga);

// WS leg: graphql-ws on the same server. The noServer WebSocketServer +
// the manual upgrade is the documented wiring — the subprotocol is
// chosen with handleProtocols (returns 'graphql-transport-ws' when the
// client offered it; anything else is refused), exactly per the
// protocol spec's server obligations.
const wsServer = new WebSocketServer({ noServer: true });
useServer(
  { schema, connectionInitWaitTimeout: 5000 },
  wsServer,
);
httpServer.on('upgrade', (req, socket, head) => {
  if (req.headers.upgrade === 'websocket' && handleProtocols(req.headers['sec-websocket-protocol'])) {
    wsServer.handleUpgrade(req, socket, head, (ws) => wsServer.emit('connection', ws, req));
  } else {
    socket.destroy();
  }
});

httpServer.listen(4000, () => {
  console.log('graphql reference server listening on 0.0.0.0:4000 (HTTP: /graphql, WS: graphql-transport-ws)');
});
