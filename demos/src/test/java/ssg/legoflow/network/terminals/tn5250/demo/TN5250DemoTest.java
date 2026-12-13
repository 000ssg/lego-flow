package ssg.legoflow.network.terminals.tn5250.demo;

import ssg.legoflow.network.terminals.base.config.TerminalConfig;
import ssg.legoflow.network.terminals.tn5250.TN5250FieldAttr;
import ssg.legoflow.network.terminals.tn5250.TN5250Screen;
import ssg.legoflow.network.terminals.tn5250.TN5250Terminal;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests for {@link TN5250Demo}: text mode with cursor motion and the 5250
 * field attributes on the screen model.
 *
 * @since 0.2.0
 */
class TN5250DemoTest {

    private static TerminalConfig config() {
        return TerminalConfig.builder().rows(24).cols(80).build();
    }

    @Test
    void testTextAndCursorMotion() {
        var terminal = TN5250Terminal.create(config());
        terminal.feed("5250 Demo\r\nLine two");

        assertThat(terminal.render().get(0)).contains("5250 Demo");
        assertThat(terminal.render().get(1)).contains("Line two");
        assertThat(terminal.cursor().row()).isEqualTo(2);
        assertThat(terminal.cursor().col()).isEqualTo(9);
    }

    @Test
    void testFieldAttributes() {
        var screen = new TN5250Screen(config());
        screen.writeChars("HI".toCharArray(), TN5250FieldAttr.EMPHASIS);
        screen.cursorPosition(2, 1);
        screen.writeChars("locked".toCharArray(), TN5250FieldAttr.FULL);

        assertThat(screen.attrAt(1, 1).isEmphasized()).isTrue();
        assertThat(screen.attrAt(2, 1).isBlank()).isTrue();
        assertThat(screen.attrAt(2, 1).isEditable()).isFalse();
    }
}
