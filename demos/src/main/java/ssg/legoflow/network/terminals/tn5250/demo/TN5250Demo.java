package ssg.legoflow.network.terminals.tn5250.demo;

import ssg.legoflow.network.terminals.base.config.TerminalConfig;
import ssg.legoflow.network.terminals.tn5250.TN5250FieldAttr;
import ssg.legoflow.network.terminals.tn5250.TN5250Screen;
import ssg.legoflow.network.terminals.tn5250.TN5250Terminal;
import java.util.List;

/**
 * Demonstrates IBM 5250 terminal emulation: text mode with cursor motion
 * (CR/LF) and the 5250 field attributes (emphasis / auto-skip / blank)
 * written onto the field-structured screen model.
 *
 * @since 0.2.0
 */
public final class TN5250Demo {

    private TN5250Demo() {}

    public static void demonstrate() {
        var terminal = TN5250Terminal.create(TerminalConfig.builder()
                .rows(24).cols(80).build());

        terminal.feed("5250 Terminal Demo\r\nLine two");
        List<String> lines = terminal.render();
        System.out.println("Type: " + terminal.type());
        System.out.println("Line 1: " + lines.get(0).trim());
        System.out.println("Line 2: " + lines.get(1).trim());
        System.out.println("Cursor: " + terminal.cursor().row() + "," + terminal.cursor().col());

        // Field attributes on the 5250 screen model
        var screen = new TN5250Screen(TerminalConfig.builder().rows(24).cols(80).build());
        screen.writeChars("HI".toCharArray(), TN5250FieldAttr.EMPHASIS);
        screen.cursorPosition(2, 1);
        screen.writeChars("locked".toCharArray(), TN5250FieldAttr.FULL);
        System.out.println("attr (1,1) emphasized: " + screen.attrAt(1, 1).isEmphasized());
        System.out.println("attr (2,1) blank/full: " + screen.attrAt(2, 1).isBlank());
    }

    public static void main(String[] args) {
        demonstrate();
    }
}
