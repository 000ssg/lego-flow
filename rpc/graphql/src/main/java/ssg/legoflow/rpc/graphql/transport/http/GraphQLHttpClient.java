package ssg.legoflow.rpc.graphql.transport.http;

import ssg.legoflow.rpc.graphql.execution.ExecutionResult;
import ssg.legoflow.rpc.graphql.transport.GraphQLTransport;
import ssg.legoflow.rpc.graphql.transport.JsonCodec;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.*;
/**
 * HTTP client for executing GraphQL queries against a remote server.
 *
 * <p>Sends queries as POST requests with application/json content type.
 *
 * @since 0.1.0
 */
public final class GraphQLHttpClient implements GraphQLTransport, AutoCloseable {

    private final String endpoint;
    private final HttpClient httpClient;
    private final Map<String, String> headers;

    /**
     * Creates a new GraphQL HTTP client.
     *
     * @param endpoint the GraphQL endpoint URL
     */
    public GraphQLHttpClient(String endpoint) {
        this(endpoint, Map.of());
    }

    /**
     * Creates a new GraphQL HTTP client with custom headers.
     *
     * @param endpoint the GraphQL endpoint URL
     * @param headers  additional HTTP headers
     */
    public GraphQLHttpClient(String endpoint, Map<String, String> headers) {
        this.endpoint = endpoint;
        // Pin HTTP/1.1: the default client (Version.HTTP_2) opens each
        // cleartext connection with a h2c UPGRADE probe (`Connection:
        // Upgrade` + `Upgrade: h2c`). Node-based GraphQL servers route
        // that probe to their websocket `upgrade` handler — which
        // destroys the socket and the request never executes (verified
        // live against graphql-yoga: the JDK client receives zero
        // bytes). GraphQL over HTTP on a cleartext endpoint without
        // h2c prior knowledge is HTTP/1.1 — the probe buys nothing
        // here and breaks the exchange.
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .build();
        this.headers = Map.copyOf(headers);
    }

    @Override
    public ExecutionResult execute(String query, String operationName, Map<String, Object> variables) {
        var body = new LinkedHashMap<String, Object>();
        body.put("query", query);
        if (operationName != null) body.put("operationName", operationName);
        if (variables != null && !variables.isEmpty()) body.put("variables", variables);

        var jsonBody = JsonCodec.encode(body);

        var requestBuilder = HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .header("Content-Type", "application/json")
                .header("Accept", "application/graphql+json, application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody));

        for (var entry : headers.entrySet()) {
            requestBuilder.header(entry.getKey(), entry.getValue());
        }

        try {
            var response = httpClient.send(requestBuilder.build(),
                    HttpResponse.BodyHandlers.ofString());
            var responseBody = JsonCodec.decodeObject(response.body());
            if (responseBody == null) {
                return ExecutionResult.ofErrors(List.of(
                        ExecutionResult.GraphQLError.of("Invalid JSON response")));
            }

            var data = responseBody.get("data");
            @SuppressWarnings("unchecked")
            var errors = (List<Map<String, Object>>) responseBody.get("errors");

            var graphqlErrors = new ArrayList<ExecutionResult.GraphQLError>();
            if (errors != null) {
                for (var err : errors) {
                    graphqlErrors.add(ExecutionResult.GraphQLError.of(
                            (String) err.get("message")));
                }
            }

            return new ExecutionResult(data, graphqlErrors);

        } catch (IOException | InterruptedException e) {
            return ExecutionResult.ofErrors(List.of(
                    ExecutionResult.GraphQLError.of("HTTP request failed: " + e.getMessage())));
        }
    }

    @Override
    public String name() {
        return "http";
    }

    @Override
    public void close() {
        // HttpClient resources are cleaned up by GC
    }
}
