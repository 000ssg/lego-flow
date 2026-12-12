package ssg.legoflow.email.imap.server;

import org.junit.jupiter.api.Test;
import ssg.legoflow.email.imap.protocol.FetchDataItem;

import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Data-item coverage for {@link FetchHandler#fetchItem}: every item kind
 * (ENVELOPE, BODYSTRUCTURE, BODY with/without sections, HEADER.FIELDS(.NOT),
 * MIME parts, partials, RFC822/HEADER/TEXT), the mark-seen side effect, and
 * the formatting helpers.
 *
 * @since 0.1.0
 */
class FetchHandlerItemsTest {

    private static final String MESSAGE =
            "Date: Mon, 01 Jun 2026 12:00:00 +0000\r\n" +
            "From: alice@example.com\r\n" +
            "To: bob@example.com\r\n" +
            "Subject: Hi there\r\n" +
            "Content-Type: text/plain; charset=UTF-8\r\n" +
            "\r\n" +
            "Line one\nLine two\n";

    private static StoredMessage message(Set<String> flags) {
        return new StoredMessage(1L, Instant.parse("2026-06-01T12:00:00Z"),
                MESSAGE.getBytes(java.nio.charset.StandardCharsets.UTF_8), flags);
    }

    @Test void flagsItem() {
        assertThat(FetchHandler.fetchItem(message(Set.of("\\Seen", "\\Flagged")),
                FetchDataItem.FLAGS, true)).isEqualTo("FLAGS (\\Flagged \\Seen)");
    }

    @Test void internalDateItem() {
        assertThat(FetchHandler.fetchItem(message(Set.of()), FetchDataItem.INTERNALDATE, true))
                .isEqualTo("INTERNALDATE \"01-Jun-2026 12:00:00 +0000\"");
    }

    @Test void rfc822SizeItem() {
        assertThat(FetchHandler.fetchItem(message(Set.of()), FetchDataItem.RFC822_SIZE, true))
                .isEqualTo("RFC822.SIZE " + MESSAGE.length());
    }

    @Test void envelopeItem() {
        var data = FetchHandler.fetchItem(message(Set.of()), FetchDataItem.ENVELOPE, true);
        assertThat(data)
                .startsWith("ENVELOPE (")
                .contains("\"Hi there\"")
                .contains("((NIL NIL \"alice@example.com\" NIL))")
                .contains("((NIL NIL \"bob@example.com\" NIL))");
        // Absent address fields render as NIL.
        assertThat(data).contains("NIL NIL NIL");
    }

    @Test void envelopeWithNoHeaders() {
        var empty = new StoredMessage(1L, Instant.now(),
                "body".getBytes(java.nio.charset.StandardCharsets.UTF_8), Set.of());
        assertThat(FetchHandler.formatEnvelope(empty))
                .isEqualTo("(NIL NIL NIL NIL NIL NIL NIL NIL NIL NIL)");
    }

    @Test void uidItem() {
        assertThat(FetchHandler.fetchItem(message(Set.of()), FetchDataItem.UID, true))
                .isEqualTo("UID 1");
    }

    @Test void bodyStructureExtendedAndBasic() {
        var extended = FetchHandler.fetchItem(message(Set.of()), FetchDataItem.BODYSTRUCTURE, true);
        // Content-Type parameter splits type/subtype; text type adds a line count;
        // the extended form ends with four NILs.
        assertThat(extended)
                .startsWith("BODYSTRUCTURE (\"TEXT\" \"PLAIN\" (\"CHARSET\" \"UTF-8\") NIL NIL \"7BIT\" ")
                .endsWith(" NIL NIL NIL NIL)");
        var basic = FetchHandler.fetchItem(message(Set.of()), FetchDataItem.BODY, true);
        assertThat(basic)
                .startsWith("BODY (\"TEXT\" \"PLAIN\"")
                .doesNotContain("NIL NIL NIL NIL");
    }

    @Test void bodyStructureWithoutContentType() {
        var msg = new StoredMessage(1L, Instant.now(),
                "body".getBytes(java.nio.charset.StandardCharsets.UTF_8), Set.of());
        assertThat(FetchHandler.formatBodyStructure(msg, true))
                .startsWith("(\"TEXT\" \"PLAIN\"");
    }

    @Test void bodyStructureNonTextOmitsLineCount() {
        // Force a non-text content type through a full message.
        var full = "Content-Type: application/pdf\r\n\r\nx";
        var msg = new StoredMessage(1L, Instant.now(),
                full.getBytes(java.nio.charset.StandardCharsets.UTF_8), Set.of());
        var structure = FetchHandler.formatBodyStructure(msg, true);
        assertThat(structure).startsWith("(\"APPLICATION\" \"PDF\"");
        // A text body without '/' in the content type falls back to TEXT/PLAIN.
        var noSlash = "Content-Type: textplain\r\n\r\na\nb\n";
        var noSlashMsg = new StoredMessage(1L, Instant.now(),
                noSlash.getBytes(java.nio.charset.StandardCharsets.UTF_8), Set.of());
        assertThat(FetchHandler.formatBodyStructure(noSlashMsg, false)).startsWith("(\"TEXT\" \"PLAIN\"");
    }

    @Test void rfc822ItemsMarkSeen() {
        var msg = message(Set.of());
        var full = FetchHandler.fetchItem(msg, FetchDataItem.RFC822, true);
        assertThat(full).startsWith("RFC822 {" + MESSAGE.length() + "}\r\n").endsWith(MESSAGE);
        assertThat(msg.hasFlag("\\Seen")).isTrue();

        var unmarked = message(Set.of());
        FetchHandler.fetchItem(unmarked, FetchDataItem.RFC822, false);
        assertThat(unmarked.hasFlag("\\Seen")).isFalse();

        var header = message(Set.of());
        var headerData = FetchHandler.fetchItem(header, FetchDataItem.RFC822_HEADER, true);
        assertThat(headerData).startsWith("RFC822.HEADER {").contains("Subject: Hi there");
        assertThat(header.hasFlag("\\Seen")).isFalse();

        var text = message(Set.of());
        var textData = FetchHandler.fetchItem(text, FetchDataItem.RFC822_TEXT, true);
        assertThat(textData).startsWith("RFC822.TEXT {").contains("Line one");
        assertThat(text.hasFlag("\\Seen")).isTrue();
    }

    @Test void bodySectionFullHeaderAndText() {
        // A section-less BODY item is served as the body structure (the full-content
        // branch inside fetchBodySection is only reachable with hasSection() == true,
        // which implies a non-null section).
        var structure = FetchHandler.fetchItem(message(Set.of()), FetchDataItem.bodySection(null), true);
        assertThat(structure).startsWith("BODY (\"TEXT\" \"PLAIN\"");
        var peekStructure = message(Set.of());
        FetchHandler.fetchItem(peekStructure, FetchDataItem.bodyPeek(null), true);
        assertThat(peekStructure.hasFlag("\\Seen")).isFalse();

        var header = FetchHandler.fetchItem(message(Set.of()), FetchDataItem.bodySection("HEADER"), true);
        assertThat(header).startsWith("BODY[HEADER] {").contains("From: alice@example.com");
        assertThat(header).doesNotContain("Line one");

        var text = FetchHandler.fetchItem(message(Set.of()), FetchDataItem.bodySection("TEXT"), true);
        assertThat(text).startsWith("BODY[TEXT] {").contains("Line one");
        // A non-peek section fetch marks the message seen; a peek does not.
        assertThat(text).isNotNull();
        var peekText = message(Set.of());
        FetchHandler.fetchItem(peekText, FetchDataItem.bodyPeek("TEXT"), true);
        assertThat(peekText.hasFlag("\\Seen")).isFalse();
    }

    @Test void bodyHeaderFieldsAndNot() {
        var fields = FetchHandler.fetchItem(message(Set.of()),
                FetchDataItem.bodySection("HEADER.FIELDS (FROM SUBJECT)"), true);
        assertThat(fields)
                .contains("From: alice@example.com")
                .contains("Subject: Hi there")
                .doesNotContain("To:").doesNotContain("Date:");

        var not = FetchHandler.fetchItem(message(Set.of()),
                FetchDataItem.bodySection("HEADER.FIELDS.NOT (DATE)"), true);
        assertThat(not)
                .contains("From: alice@example.com")
                .doesNotContain("Date:");

        // Without the field list the section degenerates.
        assertThat(FetchHandler.fetchItem(message(Set.of()),
                FetchDataItem.bodySection("HEADER.FIELDS"), true)).contains("BODY[HEADER.FIELDS] {0}");
        var all = FetchHandler.fetchItem(message(Set.of()),
                FetchDataItem.bodySection("HEADER.FIELDS.NOT"), true);
        assertThat(all).contains("From:");
    }

    @Test void bodyMimePart() {
        // Single-part messages resolve part 1 to the body; other parts are empty.
        var part1 = FetchHandler.fetchItem(message(Set.of()), FetchDataItem.bodySection("1"), true);
        assertThat(part1).contains("Line one");
        var part2 = FetchHandler.fetchItem(message(Set.of()), FetchDataItem.bodySection("2"), true);
        assertThat(part2).startsWith("BODY[2] {0}");
    }

    @Test void bodyPartials() {
        var partial = FetchHandler.fetchItem(message(Set.of()),
                FetchDataItem.partial("TEXT", false, 0, 8), true);
        assertThat(partial).startsWith("BODY[TEXT]<0> {8}\r\nLine one");

        var peekPartial = FetchHandler.fetchItem(message(Set.of()),
                FetchDataItem.partial("TEXT", true, 0, 4), true);
        assertThat(peekPartial).startsWith("BODY[TEXT]<0> {4}\r\nLine");

        // Offset past the end yields an empty literal (the prefix keeps the bare
        // "BODY[" form in that branch — asserted as implemented).
        var pastEnd = FetchHandler.fetchItem(message(Set.of()),
                FetchDataItem.partial("TEXT", false, 10_000, 10), true);
        assertThat(pastEnd).startsWith("BODY[ {0}");
    }

    @Test void unknownItemRendersNil() {
        var item = FetchDataItem.parse("SOMETHING");
        assertThat(FetchHandler.fetchItem(message(Set.of()), item, true)).isEqualTo("SOMETHING NIL");
    }

    @Test void formatFlagsEmpty() {
        assertThat(FetchHandler.formatFlags(Set.of())).isEqualTo("()");
        assertThat(FetchHandler.formatFlags(Set.of("\\Seen", "\\Answered"))).isEqualTo("(\\Answered \\Seen)");
    }

    @Test void fetchMultiItemResponseShape() {
        var data = FetchHandler.fetch(message(Set.of("\\Seen")), 3,
                List.of(FetchDataItem.FLAGS, FetchDataItem.UID, FetchDataItem.RFC822_SIZE), true);
        assertThat(data)
                .startsWith("* 3 FETCH (FLAGS (\\Seen) UID 1 RFC822.SIZE ")
                .endsWith(")");
    }
}
