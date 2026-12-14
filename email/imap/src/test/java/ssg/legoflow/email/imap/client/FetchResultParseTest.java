package ssg.legoflow.email.imap.client;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.*;

/**
 * Coverage for {@link FetchResult#parse}: every value kind (parenthesized,
 * quoted, literal, NIL, atom), BODY[section] keys incl. partials, the
 * non-FETCH / malformed-sequence rejection branches, and the value accessors.
 *
 * @since 0.1.0
 */
class FetchResultParseTest {

    @Test void parseBasicItems() {
        var result = FetchResult.parse("* 1 FETCH (FLAGS (\\Seen) UID 42 RFC822.SIZE 100)");
        assertThat(result).isNotNull();
        assertThat(result.sequenceNumber()).isEqualTo(1);
        assertThat(result.flags()).isEqualTo("(\\Seen)");
        assertThat(result.uid()).isEqualTo(42);
        assertThat(result.size()).isEqualTo(100);
        assertThat(result.itemNames()).containsExactlyInAnyOrder("FLAGS", "UID", "RFC822.SIZE");
    }

    @Test void parseRejectsNonFetchLines() {
        // The client only ever feeds untagged lines to parse(), so the shapes
        // covered here are the untagged ones.
        assertThat(FetchResult.parse("* 1 EXISTS")).isNull();
        // Non-numeric sequence number.
        assertThat(FetchResult.parse("* x FETCH (UID 1)")).isNull();
        // A FETCH line without parenthesized data: an empty result, not null.
        // ("* 1 FETCH" without a trailing space fails the " FETCH " gate first.)
        var empty = FetchResult.parse("* 1 FETCH FLAGS");
        assertThat(empty).isNotNull();
        assertThat(empty.itemNames()).isEmpty();
    }

    @Test void parseQuotedValue() {
        var result = FetchResult.parse("* 1 FETCH (INTERNALDATE \"01-Jan-2026 00:00:00 +0000\")");
        assertThat(result.internalDate()).isEqualTo("\"01-Jan-2026 00:00:00 +0000\"");
    }

    @Test void parseNilValue() {
        var result = FetchResult.parse("* 1 FETCH (ENVELOPE NIL)");
        assertThat(result.envelope()).isEqualTo("NIL");
    }

    @Test void parseLiteralValue() {
        var result = FetchResult.parse("* 1 FETCH (RFC822 {5}\r\nhello)");
        assertThat(result.bodyContent()).isEqualTo("hello");
    }

    @Test void parseBodySectionKeys() {
        var headers = FetchResult.parse("* 1 FETCH (BODY[HEADER] {4}\r\nabcd)");
        assertThat(headers.get("BODY[HEADER]")).isEqualTo("abcd");
        assertThat(headers.bodyContent()).isEqualTo("abcd");

        // Partial fetch key: BODY[TEXT]<0:5>.
        var partial = FetchResult.parse("* 1 FETCH (BODY[TEXT]<0:5> {2}\r\nab)");
        assertThat(partial.get("BODY[TEXT]<0:5>")).isEqualTo("ab");
    }

    @Test void parseKeyWithNoValue() {
        var result = FetchResult.parse("* 1 FETCH (FLAGS)");
        // The trailing ')' is stripped as data; FLAGS ends up value-less.
        assertThat(result.get("FLAGS")).isEmpty();
    }

    @Test void accessorsDefaultToAbsent() {
        var result = new FetchResult(7);
        assertThat(result.sequenceNumber()).isEqualTo(7);
        assertThat(result.uid()).isEqualTo(-1);
        assertThat(result.size()).isEqualTo(-1);
        assertThat(result.flags()).isNull();
        assertThat(result.envelope()).isNull();
        assertThat(result.bodyStructure()).isNull();
        assertThat(result.internalDate()).isNull();
        assertThat(result.bodyContent()).isNull();
    }

    @Test void putGetIsCaseInsensitive() {
        var result = new FetchResult(1);
        result.put("uid", "9");
        assertThat(result.get("UID")).isEqualTo("9");
        assertThat(result.uid()).isEqualTo(9);
    }
}
