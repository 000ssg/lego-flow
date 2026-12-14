package ssg.legoflow.network.terminals.tn3270.demo;

import ssg.legoflow.network.terminals.base.config.TerminalConfig;
import ssg.legoflow.network.terminals.tn3270.TN3270KeyboardMap;
import ssg.legoflow.network.terminals.tn3270.TN3270Terminal;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests for {@link TN3270Demo}: raw text mode, the field-structured data
 * stream (keyboard area + field record), and the virtual key map.
 *
 * @since 0.2.0
 */
class TN3270DemoTest {

    private static TerminalConfig config() {
        return TerminalConfig.builder().rows(24).cols(80).build();
    }

    @Test
    void testRawTextMode() {
        var terminal = TN3270Terminal.create(config());
        terminal.feed("Hello 3270");
        assertThat(terminal.render().get(0)).contains("Hello 3270");
    }

    @Test
    void testDataStreamFieldRecord() {
        var terminal = TN3270Terminal.create(config());
        terminal.setUseDataStream(true);
        terminal.feed(TN3270Demo.demoDataStream());
        assertThat(terminal.render().get(0)).contains("ABCD");
    }

    @Test
    void testKeyboardMap() {
        var map = TN3270KeyboardMap.getInstance();
        assertThat(map.keyName(TN3270KeyboardMap.PF1)).isEqualTo("PF1");
        assertThat(TN3270KeyboardMap.isFunctionKey(TN3270KeyboardMap.PF1)).isTrue();
        assertThat(TN3270KeyboardMap.isPrintableKey((byte) 'A')).isTrue();
    }
}
