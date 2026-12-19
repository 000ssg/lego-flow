package ssg.legoflow.rpc.graphql.language;

import org.junit.jupiter.api.Test;
import java.util.Map;
import static org.assertj.core.api.Assertions.*;

class GraphQLLanguageTest {

    @Test void testLexerSimpleKeywords() {
        var lexer = new GraphQLLexer("query type enum");
        assertThat(lexer.tokenize()).isNotEmpty();
    }

    @Test void testParserSimpleQuery() {
        var doc = GraphQLParser.parse("query { hello }");
        assertThat(doc.operations()).hasSize(1);
    }

    @Test void testParserQueryWithArguments() {
        var doc = GraphQLParser.parse("query { user(id: \"1\") { name } }");
        assertThat(doc.operations()).hasSize(1);
    }

    @Test void testParserMutation() {
        var doc = GraphQLParser.parse("mutation { createUser(name: \"Alice\") { id } }");
        assertThat(doc.operations()).hasSize(1);
    }

    @Test void testParserWithVariables() {
        var doc = GraphQLParser.parse("query GetUser($id: ID!) { user(id: $id) { name } }");
        assertThat(doc.operations()).hasSize(1);
        assertThat(doc.getOperation(null).variableDefinitions()).isNotEmpty();
    }

    @Test void testParserFragment() {
        var doc = GraphQLParser.parse("query { user { ...UserFields } } fragment UserFields on User { name email }");
        assertThat(doc.fragments()).hasSize(1);
    }

    @Test void testParserWithAlias() {
        var doc = GraphQLParser.parse("{ me: viewer { name } }");
        assertThat(doc.operations()).hasSize(1);
    }

    @Test void testParserInvalidSyntax() {
        assertThatThrownBy(() -> GraphQLParser.parse("{ invalid syntax here @@ }"))
                .isInstanceOf(GraphQLSyntaxException.class);
    }

    @Test void testTokenTypes() {
        var lexer = new GraphQLLexer("query { hello: \"world\" 42 true false null }");
        assertThat(lexer.tokenize()).hasSizeGreaterThanOrEqualTo(5);
    }

    @Test void testDocumentOperationsAndFragments() {
        String sdl = "query GetUser($id: ID!) { user(id: $id) { name email } }";
        var parsed = GraphQLParser.parse(sdl);
        assertThat(parsed.operations()).hasSize(1);
        assertThat(parsed.fragments()).isEmpty();
    }

    @Test void testTokenStringValue() {
        var lexer = new GraphQLLexer("\"hello world\"");
        var tokens = lexer.tokenize();
        assertThat(tokens).hasSize(2); // value + EOF
        assertThat(tokens.get(0).value()).isEqualTo("hello world");
    }

    @Test void testTokenIntValue() {
        var lexer = new GraphQLLexer("12345");
        assertThat(lexer.tokenize()).hasSize(2); // value + EOF
    }

    @Test void testTokenFloatValue() {
        var lexer = new GraphQLLexer("3.14");
        assertThat(lexer.tokenize()).hasSize(2); // value + EOF
    }

    @Test void testParserInlineFragment() {
        var doc = GraphQLParser.parse("{ ... on User { name } }");
        assertThat(doc.operations()).hasSize(1);
    }

    @Test void testIntrospectionQuery() {
        String sdl = "{ __schema { types { name kind } } }";
        var parsed = GraphQLParser.parse(sdl);
        assertThat(parsed.operations()).hasSize(1);
    }

    @Test void testGetOperationByName() {
        String sdl = "query GetUser($id: ID!) { user(id: $id) { name } } query GetPost { post { title } }";
        var parsed = GraphQLParser.parse(sdl);
        assertThat(parsed.operations()).hasSize(2);
        var op = parsed.getOperation("GetUser");
        assertThat(op.name()).isEqualTo("GetUser");
    }

    @Test void testFragmentMap() {
        String sdl = "fragment F1 on User { name } fragment F2 on Post { title }";
        var doc = GraphQLParser.parse(sdl);
        assertThat(doc.fragmentMap()).hasSize(2);
    }

    @Test void testFieldToStringArms() {
        // Alias + multiple arguments + sub-selection
        var doc = GraphQLParser.parse("query { a: user(id: 1, active: true) { name } }");
        var field = doc.operations().get(0).selectionSet().fields().get(0);
        assertThat(field.alias()).isEqualTo("a");
        assertThat(field.responseName()).isEqualTo("a");
        var s = field.toString();
        assertThat(s).startsWith("a: user(");
        assertThat(s).contains("id:");
        assertThat(s).contains(", ");
        assertThat(s).endsWith(" { ... }");

        // Plain leaf field (no alias, no arguments, no sub-selection)
        var plain = GraphQLParser.parse("query { hello }").operations()
                .get(0).selectionSet().fields().get(0);
        assertThat(plain.responseName()).isEqualTo("hello");
        assertThat(plain.toString()).isEqualTo("hello");
    }

    @Test void testOperationDefinitionToStringArms() {
        var named = GraphQLParser.parse("query Foo { a }").operations().get(0);
        assertThat(named.name()).isEqualTo("Foo");
        assertThat(named.toString()).isEqualTo("query Foo { ... }");

        var anon = GraphQLParser.parse("{ a }").operations().get(0);
        assertThat(anon.name()).isNull();
        assertThat(anon.toString()).isEqualTo("query { ... }");
    }

    @Test void testSyntaxExceptionAccessorsAndCause() {
        var ex = catchThrowableOfType(() -> GraphQLParser.parse("{ @@ }"),
                GraphQLSyntaxException.class);
        assertThat(ex).isNotNull();
        assertThat(ex.line()).isGreaterThanOrEqualTo(1);
        assertThat(ex.column()).isGreaterThanOrEqualTo(0);
        assertThat(ex.getMessage()).contains("at line");

        var withCause = new GraphQLSyntaxException("wrapped", 3, 7,
                new IllegalArgumentException("inner"));
        assertThat(withCause.getCause()).isInstanceOf(IllegalArgumentException.class);
        assertThat(withCause.line()).isEqualTo(3);
        assertThat(withCause.column()).isEqualTo(7);
    }

    @Test void testObjectValueToJavaAndToString() {
        var doc = GraphQLParser.parse("query { f(x: { a: 1, b: \"s\" }) }");
        var field = doc.operations().get(0).selectionSet().fields().get(0);
        var value = field.arguments().get("x");
        assertThat(value).isInstanceOf(Value.ObjectValue.class);
        var obj = (Value.ObjectValue) value;
        assertThat(obj.toJava()).isEqualTo(Map.of("a", 1, "b", "s"));
        assertThat(obj.toString()).contains("a");
    }
}
