package ssg.legoflow.network.terminals.xterm;

import ssg.legoflow.network.terminals.base.config.TerminalConfig;
import ssg.legoflow.network.terminals.base.display.TermAttr;
import ssg.legoflow.network.terminals.base.io.Terminal;
import ssg.legoflow.network.terminals.base.io.TerminalFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Coverage tests for the XTERMTerminal branches the base suite does not
 * reach: the TerminalFactory registration lambdas, the no-op DEC private
 * arms, the full SGR text-state surface, extended-color error paths, and
 * the DECRQSS mode queries.
 *
 * <p>Known dead branch: the DECRQSS cursor-shape arm
 * ({@code params.equals("$q")}) can never match — the query data arrives
 * with the "$ q" spacing of DCS &lt;Ps&gt; ; $ q, and the parameter part is
 * the prefix BEFORE the "$q" marker, so it can never equal "$q" itself.
 * Left uncovered rather than testing an unreachable path.
 *
 * @since 0.2.0
 */
class XTERMTerminalCoverageTest {

    private static final TerminalConfig CONFIG =
            TerminalConfig.builder().rows(24).cols(80).build();

    private XTERMTerminal terminal;

    @BeforeEach
    void setUp() {
        terminal = (XTERMTerminal) XTERMTerminal.create(CONFIG);
    }

    // --- TerminalFactory registration (static-init lambdas) ---

    @Test
    void testFactoryRegistrationXterm() {
        Terminal t = TerminalFactory.create("xterm", CONFIG);
        assertThat(t).isInstanceOf(XTERMTerminal.class);
        assertThat(t.type()).isEqualTo("xterm");
    }

    @Test
    void testFactoryRegistrationXterm256color() {
        Terminal t = TerminalFactory.create("xterm-256color", CONFIG);
        assertThat(t).isInstanceOf(XTERMTerminal.class);
    }

    // --- DEC private: no-op arms + unknown final byte ---

    @Test
    void testDecPrivateNoOpModes() {
        // 1 (DECCM), 5 (DECSCNM), 7 (DECAWM), 40 (DECCOLM), 1001, 1005,
        // 1016 — stateful arms only for 1016 (SGR mouse); the rest are
        // recognized no-ops. Must not throw.
        terminal.feed("\u001b[?1;5;7;40;1001;1005;1016h");
        assertThat(terminal.isSgrMouse()).isTrue();
        terminal.feed("\u001b[?1;5;7;40;1005;1016l");
        assertThat(terminal.isSgrMouse()).isFalse();
    }

    @Test
    void testDecPrivateUnknownFinalByteDelegates() {
        // Final byte other than h/l — delegated to the VT100 handler.
        terminal.feed("\u001b[?25n");
        // Must not throw; state intact.
        assertThat(terminal.mouseMode()).isEqualTo(XTERMTerminal.MouseMode.OFF);
    }

    // --- SGR text states ---

    @Test
    void testSgrTextStatesOn() {
        terminal.feed("\u001b[2m");
        assertThat(terminal.currentAttr().dim()).isTrue();
        terminal.feed("\u001b[3m");
        assertThat(terminal.currentAttr().italic()).isTrue();
        terminal.feed("\u001b[5m");
        assertThat(terminal.currentAttr().blink()).isTrue();
        terminal.feed("\u001b[7m");
        assertThat(terminal.currentAttr().reverse()).isTrue();
        terminal.feed("\u001b[8m");
        assertThat(terminal.currentAttr().hidden()).isTrue();
        terminal.feed("\u001b[9m");
        assertThat(terminal.currentAttr().strikethrough()).isTrue();
    }

    @Test
    void testSgrTextStatesOff() {
        terminal.feed("\u001b[1;2;3;5;7;8;9m");
        terminal.feed("\u001b[22m");
        assertThat(terminal.currentAttr().bold()).isFalse();
        assertThat(terminal.currentAttr().dim()).isFalse();
        terminal.feed("\u001b[23m");
        assertThat(terminal.currentAttr().italic()).isFalse();
        terminal.feed("\u001b[25m");
        assertThat(terminal.currentAttr().blink()).isFalse();
        terminal.feed("\u001b[27m");
        assertThat(terminal.currentAttr().reverse()).isFalse();
        terminal.feed("\u001b[28m");
        assertThat(terminal.currentAttr().hidden()).isFalse();
        terminal.feed("\u001b[29m");
        assertThat(terminal.currentAttr().strikethrough()).isFalse();
    }

    @Test
    void testSgrDefaultColorResets() {
        terminal.feed("\u001b[31;44m");
        terminal.feed("\u001b[39m");
        assertThat(terminal.currentAttr().foreground()).isEqualTo(TermAttr.WHITE);
        terminal.feed("\u001b[49m");
        assertThat(terminal.currentAttr().background()).isEqualTo(TermAttr.BLACK);
    }

    @Test
    void testSgrBrightColors() {
        terminal.feed("\u001b[90m");
        int brightFg = terminal.currentAttr().foreground();
        terminal.feed("\u001b[0m");
        assertThat(brightFg).isNotEqualTo(TermAttr.WHITE);

        terminal.feed("\u001b[100m");
        int brightBg = terminal.currentAttr().background();
        terminal.feed("\u001b[0m");
        assertThat(brightBg).isNotEqualTo(TermAttr.BLACK);
    }

    @Test
    void testSgrUnderlineWithoutSubparam() {
        // Bare 4 → single underline; 4;9 (out of 0-5) → single underline.
        terminal.feed("\u001b[4m");
        assertThat(terminal.currentAttr().underline()).isEqualTo(TermAttr.UNDERLINE_SINGLE);
        terminal.feed("\u001b[4;9m");
        assertThat(terminal.currentAttr().underline()).isEqualTo(TermAttr.UNDERLINE_SINGLE);
        terminal.feed("\u001b[24m");
        assertThat(terminal.currentAttr().underline()).isEqualTo(TermAttr.UNDERLINE_NONE);
    }

    @Test
    void testExtendedColorErrorPaths() {
        // 38 with no sub-params, 38;5 with no index, 38;7 (unknown mode),
        // 48 bare, 48;2 with incomplete RGB — the extension handler
        // consumes nothing and the remaining params fall through as
        // ordinary SGR codes (38;5 → blink, 38;7;1 → reverse+bold). Must
        // not throw, and a subsequent reset must restore the default.
        terminal.feed("\u001b[38m");
        terminal.feed("\u001b[38;5m");
        terminal.feed("\u001b[38;7;1m");
        terminal.feed("\u001b[48m");
        terminal.feed("\u001b[48;2;1;2m");
        assertThat(terminal.currentAttr().reverse()).isTrue();
        terminal.feed("\u001b[0m");
        assertThat(terminal.currentAttr()).isEqualTo(TermAttr.DEFAULT);
    }

    // --- DECRQSS mode queries (DCS ? Ps $ q ST) ---

    @Test
    void testDecrqssSetModeReportsStateOne() {
        terminal.feed("\u001b[?1006h"); // SGR mouse on
        terminal.feed("\u001bP?1006$q\u001b\\");
        String out = terminal.readOutput();
        assertThat(out).contains("1006").contains(";1");
    }

    @Test
    void testDecrqssClearedModeReportsStateTwo() {
        terminal.feed("\u001bP?1006$q\u001b\\"); // SGR mouse off
        String out = terminal.readOutput();
        assertThat(out).contains("1006").contains(";2");
    }

    @Test
    void testDecrqssInheritedVt100Modes() {
        // DECCM / DECSCNM / DECORM / DECAWM / DECCOLM states come from
        // the VT100 base — the query arms must all answer.
        terminal.feed("\u001b[?1h\u001b[?5h");
        for (int mode : new int[]{1, 5, 6, 7, 40}) {
            terminal.feed("\u001bP?" + mode + "$q\u001b\\");
            String out = terminal.readOutput();
            assertThat(out).as("mode " + mode).contains(String.valueOf(mode));
        }
    }

    @Test
    void testDecrqssXtermModeArms() {
        // One arm per switch branch: 1000-1003 (mouse), 1004 (focus),
        // 1015 (URXVT), 2004 (bracketed paste), 2026 (sync).
        terminal.feed("\u001b[?1004h\u001b[?2004h\u001b[?2026h");
        for (int mode : new int[]{1000, 1002, 1003, 1004, 1015, 2004, 2026}) {
            terminal.feed("\u001bP?" + mode + "$q\u001b\\");
            String out = terminal.readOutput();
            assertThat(out).as("mode " + mode).contains(String.valueOf(mode));
        }
    }

    @Test
    void testDecrqssUnknownModeReportsTwo() {
        terminal.feed("\u001bP?9999$q\u001b\\");
        String out = terminal.readOutput();
        assertThat(out).contains("9999").contains(";2");
    }

    @Test
    void testDecrqssInvalidModeNumberNoResponse() {
        terminal.feed("\u001bP?abc$q\u001b\\");
        // readOutput returns null when the output buffer is empty.
        assertThat(terminal.readOutput()).isNull();
    }
}
