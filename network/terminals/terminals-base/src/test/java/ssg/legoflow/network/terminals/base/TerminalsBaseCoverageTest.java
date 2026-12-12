package ssg.legoflow.network.terminals.base;

import ssg.legoflow.network.terminals.base.display.Character;
import ssg.legoflow.network.terminals.base.display.Cursor;
import ssg.legoflow.network.terminals.base.display.TermAttr;
import ssg.legoflow.network.terminals.base.io.KeyTranslator;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Coverage tests for the value-object surface of the terminal base
 * classes (equals/hashCode/toString/clone), the KeyTranslator keypad +
 * control-key tables, and the small accessor branches the per-class
 * suites do not reach.
 *
 * @since 0.2.0
 */
class TerminalsBaseCoverageTest {

    // --- TermAttr: identity + object contract ---

    @Test
    void testTermAttrIsDefaultAndOverline() {
        assertThat(TermAttr.DEFAULT.isDefault()).isTrue();
        assertThat(TermAttr.DEFAULT.overline()).isFalse();
        var withOverline = TermAttr.DEFAULT.toBuilder().overline(true).build();
        assertThat(withOverline.isDefault()).isFalse();
        assertThat(withOverline.overline()).isTrue();
    }

    @Test
    void testTermAttrEqualsHashCode() {
        var a = TermAttr.builder().bold(true).foreground(TermAttr.RED).build();
        var b = TermAttr.builder().bold(true).foreground(TermAttr.RED).build();
        var c = TermAttr.builder().bold(true).foreground(TermAttr.BLUE).build();
        assertThat(a).isEqualTo(b);
        assertThat(a.hashCode()).isEqualTo(b.hashCode());
        assertThat(a).isNotEqualTo(c);
        assertThat(a).isNotEqualTo(null);
        assertThat(a).isNotEqualTo("string");
    }

    @Test
    void testTermAttrToStringVariants() {
        // default → "TermAttr[default]"
        assertThat(TermAttr.DEFAULT.toString()).isEqualTo("TermAttr[default]");
        // single flag (first-position, no separator)
        assertThat(TermAttr.builder().bold(true).build().toString()).contains("bold");
        // multiple flags (separator path)
        var multi = TermAttr.builder().bold(true).dim(true).underline(TermAttr.UNDERLINE_DOUBLE).build();
        assertThat(multi.toString()).contains("bold,dim,ul=2");
        // 256-color modes (set AFTER the base colors — foreground(int)
        // resets the mode)
        var colors = TermAttr.builder()
                .foreground(TermAttr.GREEN)
                .background(TermAttr.BLUE)
                .foreground256(196)
                .background256(21)
                .build();
        assertThat(colors.toString()).contains("fg=1:196");
        assertThat(colors.toString()).contains("bg=1:21");
    }

    // --- Character: object contract ---

    @Test
    void testCharacterEqualsHashCode() {
        var a = new Character('A', TermAttr.DEFAULT);
        var b = new Character('A', TermAttr.DEFAULT);
        var c = new Character('B', TermAttr.DEFAULT);
        assertThat(a).isEqualTo(b);
        assertThat(a.hashCode()).isEqualTo(b.hashCode());
        assertThat(a).isNotEqualTo(c);
        assertThat(a).isNotEqualTo(null);
    }

    @Test
    void testCharacterToString() {
        assertThat(new Character('A', TermAttr.DEFAULT).toString()).contains("A");
    }

    // --- Cursor: state operations + object contract ---

    @Test
    void testCursorToggle() {
        var cursor = new Cursor(5, 5);
        assertThat(cursor.visible()).isTrue();
        cursor.toggle();
        assertThat(cursor.visible()).isFalse();
        cursor.toggle();
        assertThat(cursor.visible()).isTrue();
    }

    @Test
    void testCursorClone() {
        var cursor = new Cursor(3, 7);
        cursor.hide();
        var copy = cursor.clone();
        assertThat(copy.row()).isEqualTo(3);
        assertThat(copy.col()).isEqualTo(7);
        assertThat(copy.visible()).isFalse();
        // Mutating the clone does not affect the original.
        copy.show();
        assertThat(cursor.visible()).isFalse();
    }

    @Test
    void testCursorEqualsHashCode() {
        var a = new Cursor(1, 1);
        var b = new Cursor(1, 1);
        var c = new Cursor(2, 1);
        a.hide();
        var aHidden = new Cursor(1, 1);
        aHidden.hide();
        assertThat(a).isEqualTo(aHidden);
        assertThat(a.hashCode()).isEqualTo(aHidden.hashCode());
        assertThat(a).isNotEqualTo(c);
        assertThat(a).isNotEqualTo(b); // visibility differs
        assertThat(a).isNotEqualTo(null);
        assertThat(a).isNotEqualTo("string");
    }

    // --- KeyTranslator: known keys, application keypad, control keys ---

    @Test
    void testTranslateKnownKeys() {
        var translator = new KeyTranslator();
        assertThat(translator.translate("up")).isNotNull();
        assertThat(translator.translate("UP")).isNotNull(); // case-insensitive
        assertThat(translator.translate("tab")).isEqualTo("	".getBytes());
        assertThat(translator.translate("enter")).isEqualTo("\r".getBytes());
        assertThat(translator.translate("escape")).isEqualTo("\u001b".getBytes());
        assertThat(translator.translate("no-such-key")).isNull();
    }

    @Test
    void testTranslateApplicationKeypad() {
        var translator = new KeyTranslator(true);
        String[] kpadKeys = {"kpad_enter", "kpad_plus", "kpad_minus", "kpad_multiply",
                "kpad_divide", "kpad_decimal", "kpad_0", "kpad_1", "kpad_2",
                "kpad_3", "kpad_4", "kpad_5", "kpad_6", "kpad_7", "kpad_8", "kpad_9"};
        for (String key : kpadKeys) {
            assertThat(translator.translate(key))
                    .as(key)
                    .isNotNull()
                    .startsWith("\u001bO".getBytes());
        }
        assertThat(translator.translate("kpad_unknown")).isNull();
        // Numeric mode does NOT resolve application keypad keys.
        assertThat(new KeyTranslator().translate("kpad_enter")).isNull();
    }

    @Test
    void testTranslateControl() {
        assertThat(KeyTranslator.translateControl('A')).isEqualTo((byte) 1);
        assertThat(KeyTranslator.translateControl('Z')).isEqualTo((byte) 26);
        assertThat(KeyTranslator.translateControl('a')).isEqualTo((byte) 1);
        assertThat(KeyTranslator.translateControl('@')).isEqualTo((byte) 0);
        assertThat(KeyTranslator.translateControl('[')).isEqualTo((byte) -1); // ESC
        assertThat(KeyTranslator.translateControl('\\')).isEqualTo((byte) -2); // CAN
        assertThat(KeyTranslator.translateControl(']')).isEqualTo((byte) -3); // EM
        assertThat(KeyTranslator.translateControl('^')).isEqualTo((byte) -4); // SUB
        assertThat(KeyTranslator.translateControl('?')).isEqualTo((byte) 127); // DEL
        assertThat(KeyTranslator.translateControl('0')).isEqualTo((byte) 0); // unknown
    }
}
