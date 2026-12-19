package ssg.legoflow.rpc.graphql.transport.http;

import ssg.legoflow.http.core.*;
import ssg.legoflow.rpc.graphql.schema.GraphQLSchema;
import ssg.legoflow.rpc.graphql.schema.ObjectType;
import ssg.legoflow.rpc.graphql.schema.FieldDefinition;
import ssg.legoflow.rpc.graphql.schema.ScalarType;
import org.junit.jupiter.api.*;
import java.util.List;
import static org.assertj.core.api.Assertions.*;
class GraphQLHttpHandlerTest {

    private GraphQLSchema schema;
    private GraphQLHttpHandler handler;

    @BeforeEach
    void setup() {
        var query = ObjectType.of("Query", List.of(
                FieldDefinition.of("hello", ScalarType.STRING),
                FieldDefinition.of("id", ScalarType.ID)));
        schema = GraphQLSchema.newSchema().query(query).build();
        handler = new GraphQLHttpHandler(schema);
    }

    @Test void testConstructorWithSchema() {
        assertThat(handler).isNotNull();
    }

    @Test void testConstructorWithContext() {
        GraphQLHttpHandler h = new GraphQLHttpHandler(schema, new Object());
        assertThat(h).isNotNull();
    }

    @Test void testHandlePostRequest() throws Exception {
        HttpRequest request = HttpRequest.of(HttpMethod.POST, "/graphql");
        HttpResponse response = handler.handle(null, request);
        assertThat(response).isNotNull();
    }

    @Test void testHandleGetRequest() throws Exception {
        HttpRequest request = HttpRequest.of(HttpMethod.GET, "/");
        HttpResponse response = handler.handle(null, request);
        assertThat(response).isNotNull();
    }

    @Test void testHandleOptionsRequest() throws Exception {
        HttpRequest request = HttpRequest.of(HttpMethod.OPTIONS, "/");
        HttpResponse response = handler.handle(null, request);
        assertThat(response).isNotNull();
    }

    @Test void testHandleWithNullHttpContextDoesNotThrow() throws Exception {
        HttpRequest request = HttpRequest.of(HttpMethod.POST, "/graphql");
        handler.handle(null, request);
    }

    @Test void testHandlePostJsonQuery() throws Exception {
        var request = HttpRequest.of(HttpMethod.POST, "/graphql");
        request.getHeaders().set(HttpHeaders.CONTENT_TYPE, "application/json");
        request.setBody(java.nio.ByteBuffer.wrap(
                "{\"query\": \"{ hello }\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8)));

        var response = handler.handle(null, request);

        assertThat(response.getStatus()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBodyAsString()).isNotBlank();
    }

    @Test void testHandlePostJsonQueryWithVariables() throws Exception {
        var request = HttpRequest.of(HttpMethod.POST, "/graphql");
        request.setBody(java.nio.ByteBuffer.wrap(
                "{\"query\": \"{ hello }\", \"variables\": {\"v\": 1}}".getBytes(java.nio.charset.StandardCharsets.UTF_8)));

        var response = handler.handle(null, request);

        assertThat(response.getStatus()).isEqualTo(HttpStatus.OK);
    }

    @Test void testHandlePostGraphqlContentType() throws Exception {
        var request = HttpRequest.of(HttpMethod.POST, "/graphql");
        request.getHeaders().set(HttpHeaders.CONTENT_TYPE, "application/graphql");
        request.setBody(java.nio.ByteBuffer.wrap(
                "{ hello }".getBytes(java.nio.charset.StandardCharsets.UTF_8)));

        var response = handler.handle(null, request);

        assertThat(response.getStatus()).isEqualTo(HttpStatus.OK);
    }

    @Test void testHandleGetQueryWithVariables() throws Exception {
        var query = java.net.URLEncoder.encode("{ hello }", java.nio.charset.StandardCharsets.UTF_8);
        var vars = java.net.URLEncoder.encode("{\"v\": 1}", java.nio.charset.StandardCharsets.UTF_8);
        var request = HttpRequest.of(HttpMethod.GET,
                "/graphql?query=" + query + "&variables=" + vars);

        var response = handler.handle(null, request);

        assertThat(response.getStatus()).isEqualTo(HttpStatus.OK);
    }

    @Test void testHandleServerErrorReturns500() throws Exception {
        // A non-string query in the JSON body raises a ClassCastException
        // inside handle() — the handler must convert it to a 500 error response
        var request = HttpRequest.of(HttpMethod.POST, "/graphql");
        request.setBody(java.nio.ByteBuffer.wrap(
                "{\"query\": 42}".getBytes(java.nio.charset.StandardCharsets.UTF_8)));

        var response = handler.handle(null, request);

        assertThat(response.getStatus()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(response.getBodyAsString()).contains("\"errors\"");
    }
}
