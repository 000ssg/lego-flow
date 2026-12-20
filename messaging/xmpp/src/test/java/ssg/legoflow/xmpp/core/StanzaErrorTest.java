package ssg.legoflow.xmpp.core;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

/**
 * Tests for {@link StanzaError} — RFC 6120 error stanza serialization.
 */
class StanzaErrorTest {

    @Test
    void testToXml_withText() {
        var error = new StanzaError(StanzaError.ErrorType.CANCEL,
                StanzaError.ErrorCondition.ITEM_NOT_FOUND, "no such item");
        var xml = error.toXml();

        assertThat(xml).isEqualTo(
                "<error type=\"cancel\"><item-not-found xmlns=\"urn:ietf:params:xml:ns:xmpp-stanzas\"/>"
                        + "<text xmlns=\"urn:ietf:params:xml:ns:xmpp-stanzas\">no such item</text></error>");
    }

    @Test
    void testToXml_withoutText() {
        var error = new StanzaError(StanzaError.ErrorType.MODIFY,
                StanzaError.ErrorCondition.FORBIDDEN, null);
        var xml = error.toXml();

        assertThat(xml).isEqualTo(
                "<error type=\"modify\"><forbidden xmlns=\"urn:ietf:params:xml:ns:xmpp-stanzas\"/></error>");
    }

    @Test
    void testAllErrorTypesAndConditions() {
        // Every enum constant must execute (the condition element name is the
        // lowercased constant with '_' mapped to '-')
        for (var type : StanzaError.ErrorType.values()) {
            for (var condition : StanzaError.ErrorCondition.values()) {
                var xml = new StanzaError(type, condition, null).toXml();
                assertThat(xml)
                        .startsWith("<error type=\"" + type.name().toLowerCase() + "\">");
                assertThat(xml)
                        .contains("<" + condition.name().toLowerCase().replace('_', '-') + " ");
            }
        }
    }

    @Test
    void testValidation() {
        assertThatThrownBy(() -> new StanzaError(null, StanzaError.ErrorCondition.CONFLICT, null))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("type");
        assertThatThrownBy(() -> new StanzaError(StanzaError.ErrorType.CANCEL, null, null))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("condition");
    }
}
