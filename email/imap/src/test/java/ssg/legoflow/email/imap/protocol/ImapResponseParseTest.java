package ssg.legoflow.email.imap.protocol;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.*;

/**
 * Coverage for {@link ImapResponse}: every factory, the {@code parse}
 * branches (continuation, single-token, non-status, response-code-present
 * and code-at-end), the status predicates, and the value-object contract.
 *
 * @since 0.1.0
 */
class ImapResponseParseTest {

    @Test void taggedFactories() {
        var plain = ImapResponse.tagged("A001", ImapStatus.OK, "LOGIN completed");
        assertThat(plain.tag()).isEqualTo("A001");
        assertThat(plain.status()).isEqualTo(ImapStatus.OK);
        assertThat(plain.responseCode()).isNull();
        assertThat(plain.text()).isEqualTo("LOGIN completed");
        assertThat(plain.isTagged()).isTrue();
        assertThat(plain.isOk()).isTrue();
        assertThat(plain.rawLine()).isEqualTo("A001 OK LOGIN completed");

        var coded = ImapResponse.tagged("A002", ImapStatus.OK, "READ-WRITE", "SELECT completed");
        assertThat(coded.responseCode()).isEqualTo("READ-WRITE");
        assertThat(coded.rawLine()).isEqualTo("A002 OK [READ-WRITE] SELECT completed");
    }

    @Test void untaggedFactories() {
        var plain = ImapResponse.untagged("5 EXISTS");
        assertThat(plain.isUntagged()).isTrue();
        assertThat(plain.tag()).isEqualTo(ImapTag.UNTAGGED);
        assertThat(plain.text()).isEqualTo("5 EXISTS");
        assertThat(plain.rawLine()).isEqualTo("* 5 EXISTS");

        var withStatus = ImapResponse.untagged(ImapStatus.OK, "UIDVALIDITY 1");
        assertThat(withStatus.status()).isEqualTo(ImapStatus.OK);
        assertThat(withStatus.rawLine()).isEqualTo("* OK UIDVALIDITY 1");

        var coded = ImapResponse.untagged(ImapStatus.OK, "UIDNEXT 10", "next uid");
        assertThat(coded.responseCode()).isEqualTo("UIDNEXT 10");
        assertThat(coded.rawLine()).isEqualTo("* OK [UIDNEXT 10] next uid");
    }

    @Test void continuationFactory() {
        var cont = ImapResponse.continuation("more data");
        assertThat(cont.isContinuation()).isTrue();
        assertThat(cont.tag()).isEqualTo(ImapTag.CONTINUATION);
        assertThat(cont.rawLine()).isEqualTo("+ more data");
    }

    @Test void parseContinuationLines() {
        assertThat(ImapResponse.parse("+ more")).isEqualTo(ImapResponse.continuation("more"));
        assertThat(ImapResponse.parse("+\r")).isEqualTo(ImapResponse.continuation(""));
        assertThat(ImapResponse.parse("+")).isEqualTo(ImapResponse.continuation(""));
    }

    @Test void parseSingleTokenLine() {
        var resp = ImapResponse.parse("A001");
        assertThat(resp.tag()).isEqualTo("A001");
        assertThat(resp.status()).isNull();
        assertThat(resp.text()).isEmpty();
        assertThat(resp.rawLine()).isEqualTo("A001");
    }

    @Test void parseTaggedStatusLines() {
        var noText = ImapResponse.parse("A001 OK");
        assertThat(noText.status()).isEqualTo(ImapStatus.OK);
        assertThat(noText.text()).isEmpty();

        var full = ImapResponse.parse("A001 OK LOGIN completed");
        assertThat(full.isOk()).isTrue();
        assertThat(full.text()).isEqualTo("LOGIN completed");

        var no = ImapResponse.parse("A001 NO [AUTHENTICATIONFAILED] Invalid credentials");
        assertThat(no.isNo()).isTrue();
        assertThat(no.responseCode()).isEqualTo("AUTHENTICATIONFAILED");
        assertThat(no.text()).isEqualTo("Invalid credentials");

        // Code at the very end of the line.
        var codeAtEnd = ImapResponse.parse("A001 NO [NONEXISTENT]");
        assertThat(codeAtEnd.isNo()).isTrue();
        assertThat(codeAtEnd.responseCode()).isEqualTo("NONEXISTENT");
        assertThat(codeAtEnd.text()).isEmpty();
    }

    @Test void parseNonStatusLineTreatsRestAsText() {
        var resp = ImapResponse.parse("* 5 EXISTS");
        assertThat(resp.status()).isNull();
        assertThat(resp.text()).isEqualTo("5 EXISTS");
        assertThat(resp.rawLine()).isEqualTo("* 5 EXISTS");
    }

    @Test void statusPredicates() {
        assertThat(ImapResponse.tagged("A", ImapStatus.NO, "x").isBad()).isFalse();
        assertThat(ImapResponse.tagged("A", ImapStatus.BAD, "x").isBad()).isTrue();
        assertThat(ImapResponse.tagged("A", ImapStatus.OK, "x").isNo()).isFalse();
    }

    @Test void wireAndValueContract() {
        var resp = ImapResponse.tagged("A001", ImapStatus.OK, "done");
        assertThat(resp.toWire()).isEqualTo("A001 OK done\r\n");
        assertThat(resp.toString()).isEqualTo("A001 OK done");
        assertThat(resp).isEqualTo(ImapResponse.parse("A001 OK done"));
        assertThat(resp.hashCode()).isEqualTo(ImapResponse.parse("A001 OK done").hashCode());
        assertThat(resp).isNotEqualTo(ImapResponse.tagged("A002", ImapStatus.OK, "done"));
    }
}
