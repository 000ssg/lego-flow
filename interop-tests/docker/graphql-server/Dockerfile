# GraphQL reference stacks, pinned — one container serves both legs:
#   - graphql-yoga 5.24.6 — the maintained reference implementation of
#     the GraphQL spec over HTTP (POST /graphql). v5's createYoga
#     returns a bare request handler (verified live from the installed
#     source — a `genericRequestHandler` function); the node:http
#     server is owned by server.mjs.
#   - graphql-ws 5.16.2 + ws 8.23.4 — the spec authors' reference
#     implementation of the graphql-transport-ws subscription protocol.
#     Required because graphql-yoga 5.x carries NO websocket transport
#     at all (verified live: the whole 5.24.6 dependency tree has no
#     transport-ws implementation and an upgrade request is answered as
#     a plain HTTP request; yoga 4.0.5 / 3.9.2 checked the same way).
FROM node:22-slim
WORKDIR /app
COPY package.json ./
RUN npm install --no-cache
COPY schema.graphql server.mjs ./
EXPOSE 4000
ENTRYPOINT ["node", "server.mjs"]
