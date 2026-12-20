package ssg.legoflow.rpc.graphql.schema;

import org.junit.jupiter.api.Test;
import java.util.List;
import static org.assertj.core.api.Assertions.*;

class SchemaTypesTest {

    @Test void testScalarType() {
        assertThat(ScalarType.INT.name()).isEqualTo("Int");
        assertThat(ScalarType.STRING.name()).isEqualTo("String");
    }

    @Test void testObjectType() {
        var user = ObjectType.of("User", List.of(
                FieldDefinition.of("id", ScalarType.ID),
                FieldDefinition.of("name", NonNullType.of(ScalarType.STRING))));
        assertThat(user.name()).isEqualTo("User");
        assertThat(user.fields()).hasSize(2);
    }

    @Test void testInterfaceType() {
        var iface = InterfaceType.of("Node", List.of(
                FieldDefinition.of("id", NonNullType.of(ScalarType.ID))));
        assertThat(iface.name()).isEqualTo("Node");
    }

    @Test void testUnionType() {
        var user = ObjectType.of("User", List.of(FieldDefinition.of("name", ScalarType.STRING)));
        var post = ObjectType.of("Post", List.of(FieldDefinition.of("title", ScalarType.STRING)));
        var union = UnionType.of("SearchResult", List.of(user, post));
        assertThat(union.name()).isEqualTo("SearchResult");
    }

    @Test void testEnumType() {
        var status = EnumType.of("Status", "ACTIVE", "INACTIVE", "PENDING");
        assertThat(status.name()).isEqualTo("Status");
        assertThat(status.values()).hasSize(3);
    }

    @Test void testListType() {
        var list = ListType.of(ScalarType.STRING);
        assertThat(list.elementType()).isSameAs(ScalarType.STRING);
    }

    @Test void testNonNullType() {
        var nn = NonNullType.of(ScalarType.INT);
        assertThat(nn.wrappedType()).isSameAs(ScalarType.INT);
    }

    @Test void testFieldDefinitionWithArguments() {
        var arg = ArgumentDefinition.of("id", ScalarType.ID, null);
        var field = FieldDefinition.of("user", ScalarType.STRING, List.of(arg));
        assertThat(field.arguments()).hasSize(1);
    }

    @Test void testDirective() {
        assertThat(Directive.SKIP.name()).isEqualTo("skip");
        assertThat(Directive.INCLUDE.name()).isEqualTo("include");
    }

    @Test void testGraphQLSchemaBuilder() {
        var query = ObjectType.of("Query", List.of(
                FieldDefinition.of("hello", ScalarType.STRING)));
        var schema = GraphQLSchema.newSchema().query(query).build();
        assertThat(schema.queryType()).isSameAs(query);
    }

    @Test void testGraphQLSchemaWithMutation() {
        var query = ObjectType.of("Query", List.of(
                FieldDefinition.of("hello", ScalarType.STRING)));
        var mutation = ObjectType.of("Mutation", List.of(
                FieldDefinition.of("doThing", ScalarType.BOOLEAN)));
        var schema = GraphQLSchema.newSchema().query(query).mutation(mutation).build();
        assertThat(schema.mutationType()).isSameAs(mutation);
    }

    @Test void testGraphQLSchemaDirectives() {
        var query = ObjectType.of("Query", List.of(
                FieldDefinition.of("hello", ScalarType.STRING)));
        var schema = GraphQLSchema.newSchema().query(query).build();
        assertThat(schema.directives()).containsKeys("skip", "include", "deprecated");
    }

    @Test void testGraphQLSchemaTypes() {
        var query = ObjectType.of("Query", List.of(
                FieldDefinition.of("hello", ScalarType.STRING)));
        var schema = GraphQLSchema.newSchema().query(query).build();
        assertThat(schema.typeMap()).containsKey("Query");
    }

    @Test void testGraphQLSchemaGetType() {
        var query = ObjectType.of("Query", List.of(
                FieldDefinition.of("hello", ScalarType.STRING)));
        var schema = GraphQLSchema.newSchema().query(query).build();
        assertThat(schema.getType("String")).isSameAs(ScalarType.STRING);
    }

    @Test void testGraphQLSchemaNullQueryThrows() {
        assertThatThrownBy(() -> GraphQLSchema.newSchema().build())
                .isInstanceOf(NullPointerException.class);
    }

    @Test void testInterfaceAddImplementation() {
        var iface = InterfaceType.of("Node", List.of(
                FieldDefinition.of("id", NonNullType.of(ScalarType.ID))));
        var user = ObjectType.of("User", List.of(
                FieldDefinition.of("id", NonNullType.of(ScalarType.ID))
        ), List.of(iface));
        iface.addImplementation(user);
        assertThat(iface.implementations()).contains(user);
    }

    @Test void testScalarCoercionArms() {
        // Int serialize: Integer / Long / other Number / String ± / non-Number
        assertThat(ScalarType.INT.serialize(7)).isEqualTo(7);
        assertThat(ScalarType.INT.serialize(8L)).isEqualTo(8);
        assertThat(ScalarType.INT.serialize(9.7)).isEqualTo(9);
        assertThat(ScalarType.INT.serialize("42")).isEqualTo(42);
        assertThat(ScalarType.INT.serialize("abc")).isNull();
        assertThat(ScalarType.INT.serialize(true)).isNull();

        // Float serialize: Double / Float / String ± / non-Number
        assertThat(ScalarType.FLOAT.serialize(1.5)).isEqualTo(1.5);
        assertThat(ScalarType.FLOAT.serialize(1.5f)).isEqualTo(1.5);
        assertThat(ScalarType.FLOAT.serialize(3)).isEqualTo(3.0);
        assertThat(ScalarType.FLOAT.serialize("2.25")).isEqualTo(2.25);
        assertThat(ScalarType.FLOAT.serialize("zz")).isNull();
        assertThat(ScalarType.FLOAT.serialize(true)).isNull();
    }

    @Test void testScalarParseLiteralArms() {
        // Int literal: Integer / Long in-range / Long out-of-range / String ± / other
        assertThat(ScalarType.INT.parseLiteral(1)).isEqualTo(1);
        assertThat(ScalarType.INT.parseLiteral(2L)).isEqualTo(2);
        assertThat(ScalarType.INT.parseLiteral(5_000_000_000L)).isNull();
        assertThat(ScalarType.INT.parseLiteral("3")).isEqualTo(3);
        assertThat(ScalarType.INT.parseLiteral("x")).isNull();
        assertThat(ScalarType.INT.parseLiteral(1.5)).isNull();

        // Float literal: every arm
        assertThat(ScalarType.FLOAT.parseLiteral(1.25)).isEqualTo(1.25);
        assertThat(ScalarType.FLOAT.parseLiteral(1.5f)).isEqualTo(1.5);
        assertThat(ScalarType.FLOAT.parseLiteral(2)).isEqualTo(2.0);
        assertThat(ScalarType.FLOAT.parseLiteral(3L)).isEqualTo(3.0);
        assertThat(ScalarType.FLOAT.parseLiteral(java.math.BigDecimal.valueOf(4.5))).isEqualTo(4.5);
        assertThat(ScalarType.FLOAT.parseLiteral("5.5")).isEqualTo(5.5);
        assertThat(ScalarType.FLOAT.parseLiteral("nope")).isNull();
        assertThat(ScalarType.FLOAT.parseLiteral(true)).isNull();

        // Boolean literal: Boolean / non-Boolean
        assertThat(ScalarType.BOOLEAN.parseLiteral(true)).isEqualTo(true);
        assertThat(ScalarType.BOOLEAN.parseLiteral("true")).isNull();

        // String / ID literal lambdas
        assertThat(ScalarType.STRING.parseLiteral("s")).isEqualTo("s");
        assertThat(ScalarType.STRING.parseLiteral(1)).isNull();
        assertThat(ScalarType.ID.parseLiteral("id")).isEqualTo("id");
        assertThat(ScalarType.ID.parseLiteral(5L)).isEqualTo("5");
        assertThat(ScalarType.ID.parseLiteral(true)).isNull();
    }

    @Test void testScalarEqualsHashCode() {
        var other = new ScalarType("Int", "custom", v -> v, v -> v);
        assertThat(other).isEqualTo(ScalarType.INT);
        assertThat(other.hashCode()).isEqualTo(ScalarType.INT.hashCode());
        assertThat(other).isNotEqualTo(ScalarType.STRING);
    }
}
