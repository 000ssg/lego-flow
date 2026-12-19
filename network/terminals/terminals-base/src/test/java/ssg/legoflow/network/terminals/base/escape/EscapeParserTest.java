package ssg.legoflow.network.terminals.base.escape;

import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;
import static org.assertj.core.api.Assertions.*;

class EscapeParserTest {

    @Test
    void testPlainTextPassthrough() {
        boolean[] captured = {false};
        EscapeParser parser = new EscapeParser(params -> captured[0] = true);
        parser.feed("Hello World");
        assertThat(captured[0]).isFalse();
    }

    @Test
    void testSimpleCsiSequence() {
        CSIParams[] result = {null};
        EscapeParser parser = new EscapeParser(params -> result[0] = params);
        parser.feed("\u001B[2;10H");
        assertThat(result[0]).isNotNull();
        assertThat(result[0].finalByte()).isEqualTo('H');
        assertThat(result[0].get(0)).isEqualTo(2);
        assertThat(result[0].get(1)).isEqualTo(10);
    }

    @Test
    void testCsiNoParams() {
        CSIParams[] result = {null};
        EscapeParser parser = new EscapeParser(params -> result[0] = params);
        parser.feed("\u001B[J");
        assertThat(result[0]).isNotNull();
        assertThat(result[0].finalByte()).isEqualTo('J');
        assertThat(result[0].get(0, 0)).isZero();
    }

    @Test
    void testCsiSingleParam() {
        CSIParams[] result = {null};
        EscapeParser parser = new EscapeParser(params -> result[0] = params);
        parser.feed("\u001B[32m");
        assertThat(result[0]).isNotNull();
        assertThat(result[0].finalByte()).isEqualTo('m');
        assertThat(result[0].get(0)).isEqualTo(32);
    }

    @Test
    void testCsiMultipleParams() {
        CSIParams[] result = {null};
        EscapeParser parser = new EscapeParser(params -> result[0] = params);
        parser.feed("\u001B[38;5;196m");
        assertThat(result[0]).isNotNull();
        assertThat(result[0].get(0)).isEqualTo(38);
        assertThat(result[0].get(1)).isEqualTo(5);
        assertThat(result[0].get(2)).isEqualTo(196);
    }

    @Test
    void testOscSequence() {
        String[] result = {null};
        EscapeParser parser = new EscapeParser(new EscapeParser.SequenceHandler() {
            @Override public void handleCSI(CSIParams p) {}
            @Override public void handleOSC(String data) { result[0] = data; }
        });
        parser.feed("\u001B]0;My Title\u0007");
        assertThat(result[0]).isEqualTo("0;My Title");
    }

    @Test
    void testOscWithStTerminator() {
        String[] result = {null};
        EscapeParser parser = new EscapeParser(new EscapeParser.SequenceHandler() {
            @Override public void handleCSI(CSIParams p) {}
            @Override public void handleOSC(String data) { result[0] = data; }
        });
        parser.feed("\u001B]2;Title\u001B\\");
        assertThat(result[0]).isEqualTo("2;Title");
    }

    @Test
    void testIncompleteSequenceDiscardedOnReset() {
        EscapeParser parser = new EscapeParser(p -> {});
        parser.feed('\u001B');
        parser.feed('[');
        parser.reset();
        assertThat(parser.currentState()).isEqualTo(EscapeParser.State.GROUND);
    }

    @Test
    void testMidSequenceDetection() {
        EscapeParser parser = new EscapeParser(p -> {});
        parser.feed('\u001B');
        assertThat(parser.currentState()).isEqualTo(EscapeParser.State.ESC);
        assertThat(parser.isMidSequence()).isTrue();
        parser.feed('[');
        assertThat(parser.currentState()).isEqualTo(EscapeParser.State.CSI);
    }

    @Test
    void testEscapeByteInGroundState() {
        EscapeParser parser = new EscapeParser(p -> {});
        parser.feed('\u001B');
        assertThat(parser.currentState()).isEqualTo(EscapeParser.State.ESC);
    }

    @Test
    void testBytesAfterEscNonCsi() {
        boolean[] captured = {false};
        EscapeParser parser = new EscapeParser(p -> captured[0] = true);
        parser.feed('\u001B');
        parser.feed('M'); // RS — not CSI
        assertThat(captured[0]).isFalse();
        assertThat(parser.currentState()).isEqualTo(EscapeParser.State.GROUND);
    }

    @Test
    void testFeedBytesArray() {
        CSIParams[] result = {null};
        EscapeParser parser = new EscapeParser(params -> result[0] = params);
        byte[] data = new byte[]{0x1B, '[', 'J'};
        parser.feed(data);
        assertThat(result[0]).isNotNull();
        assertThat(result[0].finalByte()).isEqualTo('J');
    }

    @Test
    void testDcsApcPmStrings() {
        String[] dcs = {null};
        String[] apc = {null};
        String[] pm = {null};
        EscapeParser parser = new EscapeParser(new EscapeParser.SequenceHandler() {
            @Override public void handleCSI(CSIParams p) {}
            @Override public void handleDCS(String data) { dcs[0] = data; }
            @Override public void handleAPC(String data) { apc[0] = data; }
            @Override public void handlePM(String data) { pm[0] = data; }
        });
        parser.feed("\u001BP$dcs data\u0007");
        parser.feed("\u001B_apc data\u0007");
        parser.feed("\u001B^pm data\u0007");
        assertThat(dcs[0]).isEqualTo("$dcs data");
        assertThat(apc[0]).isEqualTo("apc data");
        assertThat(pm[0]).isEqualTo("pm data");
    }

    @Test
    void testEscHashAndCharset() {
        char[] escHash = {0};
        boolean[] g0 = {false};
        char[] selector = {0};
        EscapeParser parser = new EscapeParser(new EscapeParser.SequenceHandler() {
            @Override public void handleCSI(CSIParams p) {}
            @Override public void handleEscHash(char digit) { escHash[0] = digit; }
            @Override public void handleEscCharset(boolean isG0, char sel) { g0[0] = isG0; selector[0] = sel; }
        });
        parser.feed("\u001B#8");
        assertThat(escHash[0]).isEqualTo('8');
        parser.feed("\u001B(B");
        assertThat(g0[0]).isTrue();
        assertThat(selector[0]).isEqualTo('B');
        parser.feed("\u001B)K");
        assertThat(g0[0]).isFalse();
        assertThat(selector[0]).isEqualTo('K');
    }

    @Test
    void testCsiParameterEdges() {
        List<CSIParams> result = new ArrayList<>();
        EscapeParser parser = new EscapeParser(result::add);
        // leading separator: the first parameter resolves to its 0 default
        parser.feed("\u001B[;5H");
        // intermediate byte is carried to the final byte
        parser.feed("\u001B[2$p");
        // ESC inside CSI: the pending digit-only sequence is emitted, the
        // following ESC [ starts a new CSI
        parser.feed("\u001B[7\u001B[A");
        // unknown byte inside CSI: the digit-only sequence is emitted, then discarded
        parser.feed("\u001B[1\n");
        // the parser is back in GROUND and still functional
        parser.feed("\u001B[J");

        assertThat(result).hasSize(6);
        assertThat(result.get(0).finalByte()).isEqualTo('H');
        assertThat(result.get(0).get(0, 0)).isZero();
        assertThat(result.get(0).get(1, 0)).isEqualTo(5);
        assertThat(result.get(1).finalByte()).isEqualTo('p');
        assertThat(result.get(1).get(0)).isEqualTo(2);
        assertThat(result.get(2).finalByte()).isEqualTo('7');
        assertThat(result.get(3).finalByte()).isEqualTo('A');
        assertThat(result.get(4).finalByte()).isEqualTo('1');
        assertThat(result.get(5).finalByte()).isEqualTo('J');
        assertThat(parser.currentState()).isEqualTo(EscapeParser.State.GROUND);
    }

    @Test
    void testStringStateEdges() {
        List<String> osc = new ArrayList<>();
        EscapeParser parser = new EscapeParser(new EscapeParser.SequenceHandler() {
            @Override public void handleCSI(CSIParams p) {}
            @Override public void handleOSC(String data) { osc.add(data); }
        });
        // a control byte (other than BEL/ESC) inside a string discards the pending data
        parser.feed("\u001B]title\u0008x");
        assertThat(parser.currentState()).isEqualTo(EscapeParser.State.GROUND);
        assertThat(osc).isEmpty();
        // a bare ST (ESC \) in GROUND state with no pending string is a no-op
        parser.feed("\u001B\\");
        assertThat(osc).isEmpty();
        // ESC inside a string followed by a non-terminator byte abandons the
        // ST and restarts escape parsing from that byte (ESC ( B -> charset) —
        // the pending string data stays buffered until an actual termination
        parser.feed("\u001B]more\u001B(B");
        assertThat(parser.currentState()).isEqualTo(EscapeParser.State.GROUND);
        assertThat(osc).isEmpty();
        // a later ST flushes the still-pending string
        parser.feed("\u001B\\");
        assertThat(osc).containsExactly("more");
    }
}
