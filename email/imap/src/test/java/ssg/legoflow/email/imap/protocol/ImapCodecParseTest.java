package ssg.legoflow.email.imap.protocol;

import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.io.StringWriter;
import java.util.List;

import static org.assertj.core.api.Assertions.*;

/**
 * Wire-format codec coverage for {@link ImapCodec}: command-line parsing,
 * quoted-string quoting/unquoting (incl. the literal branch), paren lists,
 * sequence sets, flags parsing, and literal reading (incl. the short-read
 * loop and the EOF failure).
 *
 * @since 0.1.0
 */
class ImapCodecParseTest {

    // --- encodeCommand ---

    @Test void encodeCommandWithArgs() {
        assertThat(ImapCodec.encodeCommand("A001", ImapCommand.LOGIN, "user", "pass"))
                .isEqualTo("A001 LOGIN user pass\r\n");
        assertThat(ImapCodec.encodeCommand("A001", ImapCommand.NOOP))
                .isEqualTo("A001 NOOP\r\n");
    }

    @Test void encodeCommandSingleArgOverload() {
        assertThat(ImapCodec.encodeCommand("A001", "LOGIN", "user pass")).isEqualTo("A001 LOGIN user pass\r\n");
        assertThat(ImapCodec.encodeCommand("A001", "NOOP", null)).isEqualTo("A001 NOOP\r\n");
        assertThat(ImapCodec.encodeCommand("A001", "NOOP", "")).isEqualTo("A001 NOOP\r\n");
    }

    // --- parseCommandLine ---

    @Test void parseCommandLineNullAndEmpty() {
        assertThat(ImapCodec.parseCommandLine(null)).isNull();
        assertThat(ImapCodec.parseCommandLine("")).isNull();
    }

    @Test void parseCommandLineShapes() {
        assertThat(ImapCodec.parseCommandLine("A001")).containsExactly("A001");
        assertThat(ImapCodec.parseCommandLine("A001 NOOP")).containsExactly("A001", "NOOP");
        assertThat(ImapCodec.parseCommandLine("A001 LOGIN user pass")).containsExactly("A001", "LOGIN", "user pass");
    }

    // --- readLine / readLiteral ---

    @Test void readLineReturnsLineAndNullAtEof() throws IOException {
        var reader = new BufferedReader(new StringReader("hello\r\n"));
        assertThat(ImapCodec.readLine(reader)).isEqualTo("hello");
        assertThat(ImapCodec.readLine(reader)).isNull();
    }

    @Test void readLiteralReadsExactSizeAcrossShortReads() throws IOException {
        // A reader that serves one char per call forces the short-read loop.
        Reader shortReader = new Reader() {
            private final StringReader source = new StringReader("0123456789");
            private boolean closed = false;
            @Override
            public int read(char[] cbuf, int off, int len) throws java.io.IOException {
                if (closed) return -1;
                return source.read(cbuf, off, 1);
            }
            @Override
            public void close() { closed = true; }
        };
        assertThat(ImapCodec.readLiteral(shortReader, 10)).isEqualTo("0123456789");
    }

    @Test void readLiteralFailsOnEof() {
        var reader = new StringReader("ab");
        assertThatThrownBy(() -> ImapCodec.readLiteral(reader, 5))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("Unexpected EOF");
    }

    // --- quoteString / unquoteString ---

    @Test void quoteStringAtomsAndNulls() {
        assertThat(ImapCodec.quoteString(null)).isEqualTo("NIL");
        assertThat(ImapCodec.quoteString("")).isEqualTo("\"\"");
        assertThat(ImapCodec.quoteString("INBOX")).isEqualTo("INBOX");
    }

    @Test void quoteStringSpecialsUseQuotedForm() {
        assertThat(ImapCodec.quoteString("a b")).isEqualTo("\"a b\"");
        assertThat(ImapCodec.quoteString("a(b")).isEqualTo("\"a(b\"");
        assertThat(ImapCodec.quoteString("a{b")).isEqualTo("\"a{b\"");
        assertThat(ImapCodec.quoteString("a\\b")).isEqualTo("\"a\\\\b\"");
        assertThat(ImapCodec.quoteString("a%b")).isEqualTo("\"a%b\"");
        assertThat(ImapCodec.quoteString("a*b")).isEqualTo("\"a*b\"");
    }

    @Test void quoteStringEscapeQuoting() {
        assertThat(ImapCodec.quoteString("a\"b")).isEqualTo("\"a\\\"b\"");
    }

    @Test void quoteStringNonAsciiUsesLiteral() {
        // "héllo" is 6 UTF-8 bytes.
        assertThat(ImapCodec.quoteString("héllo")).isEqualTo("{6}\r\nhéllo");
        // Embedded CRLF also forces the literal form.
        assertThat(ImapCodec.quoteString("line\r\nbreak")).startsWith("{11}\r\n");
    }

    @Test void unquoteStringForms() {
        assertThat(ImapCodec.unquoteString(null)).isNull();
        assertThat(ImapCodec.unquoteString("NIL")).isNull();
        assertThat(ImapCodec.unquoteString("plain")).isEqualTo("plain");
        assertThat(ImapCodec.unquoteString("\"abc\"")).isEqualTo("abc");
        assertThat(ImapCodec.unquoteString("\"a\\\"b\"")).isEqualTo("a\"b");
        assertThat(ImapCodec.unquoteString("\"a\\\\b\"")).isEqualTo("a\\b");
    }

    // --- parseParenList ---

    @Test void parseParenListEmptyForms() {
        assertThat(ImapCodec.parseParenList(null)).isEmpty();
        assertThat(ImapCodec.parseParenList("")).isEmpty();
        assertThat(ImapCodec.parseParenList("()")).isEmpty();
        assertThat(ImapCodec.parseParenList("(   )")).isEmpty();
    }

    @Test void parseParenListAtomsAndNestedAndQuoted() {
        assertThat(ImapCodec.parseParenList("(A B)")).containsExactly("A", "B");
        // Without enclosing parens the elements are parsed the same way.
        assertThat(ImapCodec.parseParenList("A B")).containsExactly("A", "B");
        assertThat(ImapCodec.parseParenList("(1 (2 3) 4)")).containsExactly("1", "(2 3)", "4");
        assertThat(ImapCodec.parseParenList("(\"a b\" c)")).containsExactly("\"a b\"", "c");
        // Escaped quote inside a quoted element.
        assertThat(ImapCodec.parseParenList("(\"a\\\"b\" c)")).containsExactly("\"a\\\"b\"", "c");
    }

    // --- parseSequenceSet ---

    @Test void parseSequenceSetForms() {
        assertThat(ImapCodec.parseSequenceSet("1", 5)).containsExactly(1L);
        assertThat(ImapCodec.parseSequenceSet("1,2,3", 5)).containsExactly(1L, 2L, 3L);
        assertThat(ImapCodec.parseSequenceSet("1:3", 5)).containsExactly(1L, 2L, 3L);
        // Reversed range is normalized.
        assertThat(ImapCodec.parseSequenceSet("3:1", 5)).containsExactly(1L, 2L, 3L);
        assertThat(ImapCodec.parseSequenceSet("1:*", 5)).containsExactly(1L, 2L, 3L, 4L, 5L);
        // "*:2" resolves to 5:2 and is normalized to the ascending range 2:5
        // (RFC 9051 permits reversed ranges).
        assertThat(ImapCodec.parseSequenceSet("*:2", 5)).containsExactly(2L, 3L, 4L, 5L);
        assertThat(ImapCodec.parseSequenceSet("*", 5)).containsExactly(5L);
        assertThat(ImapCodec.parseSequenceSet("2,4:6", 10)).containsExactly(2L, 4L, 5L, 6L);
    }

    // --- flags ---

    @Test void formatFlags() {
        assertThat(ImapCodec.formatFlags(null)).isEqualTo("()");
        assertThat(ImapCodec.formatFlags(List.of())).isEqualTo("()");
        assertThat(ImapCodec.formatFlags(List.of("\\Seen", "\\Flagged"))).isEqualTo("(\\Seen \\Flagged)");
    }

    @Test void parseFlags() {
        assertThat(ImapCodec.parseFlags(null)).isEmpty();
        assertThat(ImapCodec.parseFlags("")).isEmpty();
        assertThat(ImapCodec.parseFlags("()")).isEmpty();
        assertThat(ImapCodec.parseFlags("(\\Seen \\Flagged)")).containsExactly("\\Seen", "\\Flagged");
        // Without enclosing parens.
        assertThat(ImapCodec.parseFlags("\\Seen \\Flagged")).containsExactly("\\Seen", "\\Flagged");
    }
}
