package ssg.legoflow.demos.bridge;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs {@link MqttCoapBridgeDemo} and verifies both bridge directions:
 * an MQTT publish surfacing as a CoAP resource read, and a CoAP PUT
 * surfacing as an MQTT command publish.
 *
 * @since 0.2.0
 */
@Timeout(120)
class MqttCoapBridgeDemoTest {

    @Test
    void testAllFeatures() throws Exception {
        // Given: an in-house MQTT broker, an in-house CoAP server, and the
        // bridge wiring between them
        var results = MqttCoapBridgeDemo.runAll();

        // Then: read direction — the sensor's MQTT publish is served by the
        // CoAP resource
        assertThat(results.coapReadValue())
                .as("the CoAP GET must return the value published on sensors/temp")
                .isEqualTo("23.5");
        assertThat(results.readDirectionOk()).isTrue();

        // Then: write direction — the CoAP PUT is published on the command topic
        assertThat(results.mqttCommandValue())
                .as("the actuator must receive the value PUT to /temperature")
                .isEqualTo("24.1");
        assertThat(results.writeDirectionOk()).isTrue();
    }
}
