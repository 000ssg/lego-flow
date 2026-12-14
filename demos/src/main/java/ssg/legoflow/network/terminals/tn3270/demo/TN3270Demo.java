package ssg.legoflow.network.terminals.tn3270.demo;

import ssg.legoflow.network.terminals.base.config.TerminalConfig;
import ssg.legoflow.network.terminals.tn3270.TN3270KeyboardMap;
import ssg.legoflow.network.terminals.tn3270.TN3270Terminal;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Demonstrates IBM 3270 terminal emulation (RFC 1576): raw text mode and
 * the field-structured 3270 data stream (32-byte keyboard area + field
 * records with length/attribute encoding), plus the virtual key map.
 *
 * @since 0.2.0
 */
public final class TN3270Demo {

    private TN3270Demo() {}

    /**
     * A minimal 3270 data stream: 32 keyboard bytes (PF1 in the first slot)
     * + one field record (length 6 = 2 attribute bytes + 4 data bytes).
     *
     * @return the stream bytes
     */
    public static byte[] demoDataStream() {
        var stream = new byte[32 + 1 + 2 + 4];
        stream[0] = TN3270KeyboardMap.PF1;
        stream[32] = 6; // field length = 2 attribute bytes + 4 data bytes
        stream[33] = 0x00; // primary attribute
        stream[34] = 0x00; // secondary attribute
        System.arraycopy("ABCD".getBytes(StandardCharsets.UTF_8), 0, stream, 35, 4);
        return stream;
    }

    public static void demonstrate() {
        var terminal = TN3270Terminal.create(TerminalConfig.builder()
                .rows(24).cols(80).build());

        terminal.feed("3270 Terminal Demo");
        List<String> lines = terminal.render();
        System.out.println("Type: " + terminal.type());
        System.out.println("Line 1: " + lines.get(0).trim());

        // Field-structured data stream: keyboard area + one field record
        var streamTerminal = TN3270Terminal.create(TerminalConfig.builder()
                .rows(24).cols(80).build());
        streamTerminal.setUseDataStream(true);
        streamTerminal.feed(demoDataStream());
        System.out.println("Stream line 1: " + streamTerminal.render().get(0).trim());

        // Virtual key map
        var map = TN3270KeyboardMap.getInstance();
        System.out.println("PF1 code: 0x" + Integer.toHexString(TN3270KeyboardMap.PF1 & 0xFF));
        System.out.println("key 0xF3: " + map.keyName(TN3270KeyboardMap.PF3));
        System.out.println("function key check: " + TN3270KeyboardMap.isFunctionKey(TN3270KeyboardMap.PF1));
    }

    public static void main(String[] args) {
        demonstrate();
    }
}
