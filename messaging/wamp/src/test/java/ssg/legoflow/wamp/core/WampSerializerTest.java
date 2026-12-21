package ssg.legoflow.wamp.core;

import org.junit.jupiter.api.Test;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;
class WampSerializerTest {

    private final WampSerializer serializer = new WampSerializer();

    @Test
    void testSerializeDeserializeHello() {
        var hello = new WampMessage.Hello("realm1", Map.of(), Map.of("roles", Map.of()));
        var json = serializer.serialize(hello);
        var deserialized = serializer.deserialize(json);

        assertThat(deserialized).isInstanceOf(WampMessage.Hello.class);
        var result = (WampMessage.Hello) deserialized;
        assertThat(result.realm()).isEqualTo("realm1");
        assertThat(result.roles()).containsKey("roles");
    }

    @Test
    void testSerializeDeserializeCall() {
        var call = new WampMessage.Call(7L, Map.of(), "com.example.add", List.of(3, 5));
        var json = serializer.serialize(call);
        var deserialized = serializer.deserialize(json);

        assertThat(deserialized).isInstanceOf(WampMessage.Call.class);
        var result = (WampMessage.Call) deserialized;
        assertThat(result.requestId()).isEqualTo(7L);
        assertThat(result.procedure()).isEqualTo("com.example.add");
        assertThat(result.args()).hasSize(2);
    }

    @Test
    void testSerializeDeserializeResult() {
        var resultMsg = new WampMessage.Result(7L, Map.of(), List.of(8));
        var json = serializer.serialize(resultMsg);
        var deserialized = serializer.deserialize(json);

        assertThat(deserialized).isInstanceOf(WampMessage.Result.class);
        var result = (WampMessage.Result) deserialized;
        assertThat(result.requestId()).isEqualTo(7L);
        assertThat(result.args()).hasSize(1);
        assertThat(((Number) result.args().getFirst()).intValue()).isEqualTo(8);
    }

    @Test
    void testSerializeDeserializeSubscribe() {
        var subscribe = new WampMessage.Subscribe(3L, Map.of(), "topic.events");
        var json = serializer.serialize(subscribe);
        var deserialized = serializer.deserialize(json);

        assertThat(deserialized).isInstanceOf(WampMessage.Subscribe.class);
        var result = (WampMessage.Subscribe) deserialized;
        assertThat(result.requestId()).isEqualTo(3L);
        assertThat(result.topic()).isEqualTo("topic.events");
    }

    @Test
    void testSerializeDeserializePublish() {
        var publish = new WampMessage.Publish(5L, Map.of(), "topic.test", List.of("hello", 42));
        var json = serializer.serialize(publish);
        var deserialized = serializer.deserialize(json);

        assertThat(deserialized).isInstanceOf(WampMessage.Publish.class);
        var result = (WampMessage.Publish) deserialized;
        assertThat(result.requestId()).isEqualTo(5L);
        assertThat(result.topic()).isEqualTo("topic.test");
        assertThat(result.args()).hasSize(2);
        assertThat(result.args().getFirst()).isEqualTo("hello");
    }

    @Test
    void testSerializeDeserialize_remainingMessageArms() {
        var error = new WampMessage.Error(8, 7L, Map.of("k", "v"), "wamp.error.noSuch");
        var errBack = (WampMessage.Error) serializer.deserialize(serializer.serialize(error));
        assertThat(errBack.requestType()).isEqualTo(8);
        assertThat(errBack.requestId()).isEqualTo(7L);
        assertThat(errBack.error()).isEqualTo("wamp.error.noSuch");

        var unsub = new WampMessage.Unsubscribe(3L, 42L);
        var unsubBack = (WampMessage.Unsubscribe) serializer.deserialize(serializer.serialize(unsub));
        assertThat(unsubBack.requestId()).isEqualTo(3L);
        assertThat(unsubBack.subscriptionId()).isEqualTo(42L);

        var unsubDone = new WampMessage.Unsubscribed(3L);
        var unsubDoneBack = (WampMessage.Unsubscribed) serializer.deserialize(serializer.serialize(unsubDone));
        assertThat(unsubDoneBack.requestId()).isEqualTo(3L);

        var unreg = new WampMessage.Unregister(5L, 99L);
        var unregBack = (WampMessage.Unregister) serializer.deserialize(serializer.serialize(unreg));
        assertThat(unregBack.requestId()).isEqualTo(5L);
        assertThat(unregBack.registrationId()).isEqualTo(99L);

        var unregDone = new WampMessage.Unregistered(5L);
        var unregDoneBack = (WampMessage.Unregistered) serializer.deserialize(serializer.serialize(unregDone));
        assertThat(unregDoneBack.requestId()).isEqualTo(5L);
    }

    @Test
    void testJsonParser_valueArms() {
        // Hand-crafted JSON exercises every escape arm of parseString
        // (n/t/r/quote/backslash/slash + the unknown-escape default) and the
        // number/boolean/null arms of parseValue/parseNumber
        var raw = "[1, \"a\\nb\\tc\\rd\\\"q\\\"\\\\s\\/t\\z\", "
                + "{\"f\":1.5,\"e\":1.0E10,\"neg\":1.0E-5,\"t\":true,\"fl\":false,\"nil\":null}]";
        var msg = serializer.deserialize(raw);

        assertThat(msg).isInstanceOf(WampMessage.Hello.class);
        var hello = (WampMessage.Hello) msg;
        assertThat(hello.realm()).isEqualTo("a\nb\tc\rd\"q\"\\s/tz");
        assertThat(hello.details().get("f")).isEqualTo(1.5);
        assertThat(hello.details().get("e")).isEqualTo(1.0E10);
        assertThat(hello.details().get("neg")).isEqualTo(1.0E-5);
        assertThat(hello.details().get("t")).isEqualTo(true);
        assertThat(hello.details().get("fl")).isEqualTo(false);
        assertThat(hello.details().get("nil")).isNull();

        // Round-trip through the serializer: the same value arms must survive
        var details = new HashMap<String, Object>();
        details.put("b", true);
        details.put("nil", null);
        details.put("big", 1.0E10);
        details.put("small", 1.0E-5);
        details.put("pi", 1.5);
        details.put("neg", -2.25);
        var out = serializer.serialize(new WampMessage.Hello("realm", details, Map.of()));
        var back = (WampMessage.Hello) serializer.deserialize(out);
        assertThat(back.details().get("b")).isEqualTo(true);
        assertThat(back.details().get("big")).isEqualTo(1.0E10);
        assertThat(back.details().get("small")).isEqualTo(1.0E-5);
        assertThat(back.details().get("pi")).isEqualTo(1.5);
        assertThat(back.details().get("neg")).isEqualTo(-2.25);
        assertThat(back.details().get("nil")).isNull();
    }
}
