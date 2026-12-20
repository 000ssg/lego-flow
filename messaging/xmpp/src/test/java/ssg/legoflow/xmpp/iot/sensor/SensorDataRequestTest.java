package ssg.legoflow.xmpp.iot.sensor;

import ssg.legoflow.xmpp.core.JID;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import static org.assertj.core.api.Assertions.*;

/**
 * Tests for {@link SensorDataRequest} — XEP-0323 sensor data request serialization.
 */
class SensorDataRequestTest {

    private final JID from = JID.parse("alice@example.com");

    @Test
    void testToXml_allFields() {
        var fromTime = Instant.parse("2026-01-01T00:00:00Z");
        var toTime = Instant.parse("2026-01-02T00:00:00Z");
        var request = new SensorDataRequest(from, "temp-sensor",
                List.of("temperature", "humidity"), fromTime, toTime, true);
        var xml = request.toXml();

        assertThat(xml).contains("nodeId=\"temp-sensor\"");
        assertThat(xml).contains("historical=\"true\"");
        assertThat(xml).contains("from=\"" + fromTime + "\"");
        assertThat(xml).contains("to=\"" + toTime + "\"");
        assertThat(xml).contains("<field name=\"temperature\"/>");
        assertThat(xml).contains("<field name=\"humidity\"/>");
        assertThat(xml).endsWith("</req>");
    }

    @Test
    void testToXml_noFieldsNoTimes() {
        var request = new SensorDataRequest(from, "temp-sensor", List.of(), null, null, false);
        var xml = request.toXml();

        assertThat(xml).isEqualTo(
                "<req xmlns=\"urn:xmpp:iot:sensordata\" nodeId=\"temp-sensor\"/>");
    }

    @Test
    void testFieldNamesNullAndCopySemantics() {
        // null field names default to an empty list
        var noFields = new SensorDataRequest(from, "n", null, null, null, false);
        assertThat(noFields.fieldNames()).isEmpty();

        // a provided list is defensively copied
        var input = new ArrayList<>(List.of("a"));
        var withFields = new SensorDataRequest(from, "n", input, null, null, false);
        input.add("b");
        assertThat(withFields.fieldNames()).containsExactly("a");
    }

    @Test
    void testValidation() {
        assertThatThrownBy(() -> new SensorDataRequest(null, "n", null, null, null, false))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("from");
        assertThatThrownBy(() -> new SensorDataRequest(from, null, null, null, null, false))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("nodeId");
    }
}
